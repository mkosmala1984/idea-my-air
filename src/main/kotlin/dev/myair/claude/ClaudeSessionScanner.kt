package dev.myair.claude

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.TypeAdapter
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import dev.myair.store.OnProblem
import dev.myair.store.Profile
import dev.myair.store.failOnProblem
import dev.myair.store.isDefault
import dev.myair.store.writeAtomically
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.io.StringReader
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readText

/**
 * Reads `<projectsDir>/<encoded-cwd>/<sessionId>.jsonl`. Subagent transcripts live one level deeper and are not listed.
 * The directory name encodes the cwd lossily, so the cwd comes from the transcript itself.
 * Transcripts are append-only, so a rescan reads only the lines added since the previous one; with [saved], so does the
 * first scan after a restart. One that cannot be read does not stop the others: [onProblem] is told, and a damaged line is
 * left out alone, so its session stays current.
 */
class ClaudeSessionScanner(
    private val projectsDir: Path,
    private val saved: Saved? = null,
    private val onProblem: OnProblem = ::failOnProblem,
) {
    /** Loaded by the first scan, off the thread that builds the scanner: the file holds megabytes. */
    private val cache by lazy {
        try {
            saved?.load()
        } catch (e: Exception) {
            // Nothing is lost with it: all it holds is in the transcripts.
            onProblem("Cannot read ${saved?.file}, so every transcript is read again", e)
            null
        } ?: HashMap()
    }
    private var unsaved = false
    private var savedAt = 0L

    /** The transcripts the last [scan] could not read, with why: their sessions are as an earlier scan read them, else not listed. */
    @Volatile
    var broken: Map<Path, String> = emptyMap()
        private set

    /** [desktopProjects]: the folder Claude Desktop started each of its sessions in, by session id ([DesktopSessionReader]). */
    @Synchronized
    fun scan(desktopProjects: Map<String, Path> = emptyMap()): List<ClaudeSession> {
        val files = projectsDir.listDirectoryEntries().filter { it.isDirectory() }
            .flatMap { dir -> dir.listDirectoryEntries().filter { it.extension == "jsonl" } }
        if (cache.keys.retainAll(files.toSet())) unsaved = true
        val unread = LinkedHashMap<Path, String>()
        fun failed(file: Path, e: Exception) {
            unread[file] = e.message ?: e.javaClass.simpleName
            onProblem("Cannot read transcript $file", e)
        }
        val merged = files.mapNotNull { file ->
            val transcript = try {
                readOn(file)
            } catch (_: NoSuchFileException) {
                return@mapNotNull null // deleted since it was listed
            } catch (e: IOException) {
                failed(file, e)
                cache[file] ?: return@mapNotNull null
            }
            try {
                transcript.toSession(file, desktopProjects[file.nameWithoutExtension])?.let { it to transcript.offset }
            } catch (e: Exception) {
                failed(file, e)
                null
            }
        }
            // `claude --resume` from another folder, as after EnterWorktree, copies the transcript into that folder's
            // project directory and writes on in one of the copies: the one with the latest message, else the longest, is the session.
            .groupBy { it.first.id }.values.map { copies -> copies.maxWith(compareBy({ it.first.lastMessage }, { it.second })).first }
        val ids = merged.mapTo(HashSet()) { it.id }
        // `/bg` continues a session under a new id: the old transcript is the new session's past.
        val sessions = merged.filter { it.continuedIn !in ids }.sortedByDescending { it.lastMessage }
        // Live sessions append every second; after a crash, a minute of lines is cheap to read again.
        if (saved != null && System.currentTimeMillis() - savedAt >= SAVE_INTERVAL_MS) save()
        broken = unread
        return sessions
    }

    /** What [file] says now, read on from where the last scan stopped. */
    private fun readOn(file: Path): Transcript {
        val size = Files.size(file)
        val known = cache[file]
        if (known != null && known.offset == size) return known
        val transcript = read(file, known?.takeIf { size > it.offset && endsLine(file, it.offset) } ?: Transcript.EMPTY) { e ->
            onProblem("Transcript $file has a line that cannot be read, which is left out", e)
        }
        if (transcript != known) unsaved = true
        cache[file] = transcript
        return transcript
    }

    /** Writes what was read to [Saved.file], if anything changed since the last write. */
    @Synchronized
    fun save() {
        val saved = checkNotNull(saved) { "scanner of $projectsDir has no file to save to" }
        savedAt = System.currentTimeMillis()
        if (!unsaved) return
        saved.write(cache)
        unsaved = false
    }

    /**
     * The scanner's state kept across restarts in [file], valid only for the [build] of the plugin that wrote it: another
     * build may read transcripts differently, so it starts over.
     */
    class Saved(val file: Path, private val build: String) {
        fun load(): HashMap<Path, Transcript> {
            if (!file.exists()) return HashMap()
            val root = JsonParser.parseString(file.readText()).asJsonObject
            if (root["build"].asString != build) return HashMap()
            return root.getAsJsonObject("transcripts").entrySet().associateTo(HashMap()) { (path, t) -> Path.of(path) to gson.fromJson(t, Transcript::class.java) }
        }

        fun write(transcripts: Map<Path, Transcript>) {
            file.parent.createDirectories()
            writeAtomically(file, gson.toJson(mapOf("build" to build, "transcripts" to transcripts.mapKeys { it.key.toString() })))
        }

        companion object {
            /**
             * The cache of the plugin in [jar], in [dir]. Each jar (the installed plugin, a sandbox's) gets a file of its
             * own, so IDEs running different builds do not discard each other's; its build is a hash of the classes of
             * this package, which read the transcripts, so a rebuild that leaves them as they were keeps the cache. A
             * [profile] other than `default` gets a file of its own, named also by a hash of its directory.
             */
            fun forJar(dir: Path, jar: Path, profile: Profile): Saved {
                val classes = ZipFile(jar.toFile()).use { zip ->
                    zip.entries().asSequence().filter { it.name.startsWith(CLASSES) && it.name.endsWith(".class") }
                        .sortedBy { it.name }.map { it.name to zip.getInputStream(it).readBytes() }.toList()
                }
                check(classes.isNotEmpty()) { "no $CLASSES classes in $jar" }
                val build = MessageDigest.getInstance("SHA-256")
                classes.forEach { (name, bytes) -> build.update(name.toByteArray()); build.update(bytes) }
                val jarHash = hex(sha256(jar.toAbsolutePath().toString().toByteArray())).take(8)
                val suffix = if (profile.isDefault) "" else "-" + hex(sha256(profile.dir.toString().toByteArray())).take(8)
                return Saved(dir.resolve("scan-cache-$jarHash$suffix.json"), hex(build.digest()))
            }

            private const val CLASSES = "dev/myair/claude/"

            private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

            private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

            private fun <T> asString(parse: (String) -> T): TypeAdapter<T> = object : TypeAdapter<T>() {
                override fun write(out: JsonWriter, value: T) {
                    out.value(value.toString())
                }

                override fun read(reader: JsonReader): T = parse(reader.nextString())
            }.nullSafe()

            private val gson: Gson = GsonBuilder()
                .registerTypeAdapter(Instant::class.java, asString(Instant::parse))
                .registerTypeHierarchyAdapter(Path::class.java, asString(Path::of))
                .create()
        }
    }

    /**
     * What a transcript says up to [offset], the byte after its last complete line, one part per concern; each part
     * takes every line and returns itself for a line that says nothing to it.
     */
    data class Transcript(
        val offset: Long, val conversation: Conversation, val messages: Messages, val environment: Environment,
        val artifacts: Map<String, Artifact>, val calls: Map<String, Call>, val background: Map<String, BackgroundTask>, val brief: Brief?,
        val shownFrames: List<ShownFrame>, val usage: UsageState = UsageState.EMPTY,
    ) {
        internal fun next(line: Line): Transcript {
            val (pending, answers) = answered(calls.recorded(line), line)
            return copy(
                conversation = conversation.next(line), messages = messages.next(line), environment = environment.next(line),
                artifacts = artifacts.published(line), calls = pending, background = background.launched(answers).notified(line),
                brief = answers.fold(brief) { brief, (call, item) ->
                    if (call == null || !BRIEF_TOOL.matches(call.tool) || item["is_error"]?.asBoolean == true) brief
                    else Brief.next(brief, call.tool, call.input) { resultText(item, line) }
                },
                shownFrames = shownFrames + answers.mapNotNull { (call, item, line) ->
                    if (call == null || !CANVAS_SHOW_TOOL.matches(call.tool) || item["is_error"]?.asBoolean == true) null else shownFrame(resultText(item, line))
                },
                usage = usage.next(line, messages.last),
            )
        }

        /** Null for a transcript with neither a title nor a human prompt: there is nothing to resume. */
        fun toSession(file: Path, desktopProject: Path? = null): ClaudeSession? {
            val c = conversation
            val title = c.customTitle ?: brief?.title ?: c.aiTitle ?: c.prompts.firstOrNull()?.lineSequence()?.first()?.take(80) ?: return null
            val cwd = Path.of(checkNotNull(c.cwd) { "titled session without cwd: $file" })
            val lastMessage = checkNotNull(messages.last) { "titled session without a message: $file" }
            val env = environment
            val toolCounts = mcpToolCounts(env.mcpTools)
            return ClaudeSession(
                file.nameWithoutExtension, cwd, title, lastMessage, c.changedFiles.map(Path::of), c.prompts, brief, desktopProject ?: cwd,
                desktop = desktopProject != null, addedDirs = env.addedDirs.map(Path::of).filter { it != cwd }, model = messages.model,
                effort = messages.effort, artifacts = artifacts.values.toList(), background = background.values.toList(), skills = env.skills,
                mcpServers = toolCounts.keys.toList(),
                // A transcript without an environment snapshot comes from a `claude` that wrote none: it works where it started.
                workDir = env.workDir?.let(Path::of) ?: cwd, startBranch = c.startBranch, continuedIn = c.continuedIn,
                lastBranch = messages.branch, asks = messages.asks, transcript = file, shownFrames = shownFrames,
                usage = usage.toSessionUsage(), mcpToolCounts = toolCounts,
            )
        }

        companion object {
            val EMPTY = Transcript(
                0, Conversation(null, null, null, null, emptyList(), emptyList(), null), Messages(null, null, null, null, false),
                Environment(null, emptyList(), emptyList(), emptyList()), emptyMap(), emptyMap(), emptyMap(), null, emptyList(), UsageState.EMPTY,
            )
        }
    }

    /**
     * The titles, the folder the session started in and the branch checked out there, its first [PROMPTS] human
     * prompts, the files it wrote, first touch first, and the session `/bg` continued it in under a new id.
     */
    data class Conversation(
        val customTitle: String?, val aiTitle: String?, val cwd: String?, val startBranch: String?, val prompts: List<String>,
        val changedFiles: List<String>, val continuedIn: String?,
    ) {
        internal fun next(line: Line): Conversation = when {
            line.text.startsWith(CUSTOM_TITLE) -> copy(customTitle = line.json["customTitle"].asString)
            line.text.startsWith(AI_TITLE) -> copy(aiTitle = line.json["aiTitle"].asString)
            line.text.startsWith(CONTINUED_IN) -> copy(continuedIn = line.json["continuedInSessionId"].asString)
            ASSISTANT in line && EDIT_TOOL_USE.containsMatchIn(line.text) -> copy(changedFiles = (changedFiles + editedFiles(line.json)).distinct())
            (cwd == null || prompts.size < PROMPTS) && CWD in line && line.main -> {
                val o = line.json
                val prompt = if (prompts.size < PROMPTS && o["type"]?.asString == "user" && o["isMeta"]?.asBoolean != true) promptText(o) else null
                val prompts = prompts + listOfNotNull(prompt)
                // `HEAD` when no branch is checked out, or outside a repository.
                if (cwd == null) copy(cwd = o["cwd"]?.asString, startBranch = o["gitBranch"]?.asString?.takeIf { it != "HEAD" }, prompts = prompts)
                else copy(prompts = prompts)
            }
            else -> this
        }
    }

    /**
     * The time of the latest message of the main conversation, the [model] and [effort] of the latest reply of the model,
     * the [branch] checked out at the latest message, and whether the model's latest text [asks] a question no human
     * prompt has answered yet.
     */
    data class Messages(val last: Instant?, val model: String?, val effort: String?, val branch: String?, val asks: Boolean) {
        internal fun next(line: Line): Messages {
            // A question taken back with the message before it waits for nobody.
            if (rewind(line) != null) return copy(asks = false)
            if (MESSAGE_HINTS.none { it in line }) return this
            val message = message(line.text) ?: return this
            val asks = when {
                message.reply != null -> message.reply.trimEnd().endsWith('?')
                message.prompt -> false
                else -> asks
            }
            return Messages(message.time, message.model ?: model, message.effort ?: effort, message.branch, asks)
        }
    }

    /**
     * What `claude` offers the main conversation, as its attachments say: the directory it works in (following `cd` and
     * `EnterWorktree`), the directories added to it, the skills listed and the MCP tools.
     */
    data class Environment(val workDir: String?, val addedDirs: List<String>, val skills: List<String>, val mcpTools: List<String>) {
        internal fun next(line: Line): Environment = when {
            ENVIRONMENT in line && line.main -> {
                val snapshot = line.json.getAsJsonObject("attachment").getAsJsonObject("snapshot")
                copy(
                    addedDirs = line.check(snapshot.getAsJsonArray("additionalWorkingDirectories"), "environment without additionalWorkingDirectories")
                        .map { it.asString },
                    workDir = line.check(snapshot["workingDirectory"]?.asString, "environment without workingDirectory"),
                )
            }
            SKILL_LISTING in line && line.main -> {
                val listing = line.json.getAsJsonObject("attachment")
                val names = line.check(listing.getAsJsonArray("names"), "skill listing without names").map { it.asString }
                val initial = line.check(listing["isInitial"], "skill listing without isInitial").asBoolean
                copy(skills = if (initial) names else (skills + names).distinct())
            }
            DEFERRED_TOOLS in line && line.main -> {
                val delta = line.json.getAsJsonObject("attachment")
                fun names(key: String) = line.check(delta.getAsJsonArray(key), "deferred tools delta without $key")
                    .map { it.asString }.filter { it.startsWith(MCP_TOOL) }
                copy(mcpTools = (mcpTools - names("removedNames").toSet() + names("addedNames")).distinct())
            }
            else -> this
        }
    }

    /** Snapshot of one assistant message's usage, kept in [UsageState.recent] to deduplicate streaming chunks by `message.id`. */
    data class MessageUsage(
        val id: String,
        val input: Long,
        val cache5m: Long,
        val cache1h: Long,
        val cacheRead: Long,
        val output: Long,
    )

    /** A request to the model, as `claude` notes it when it sends one; the reply names its [id]. */
    data class Request(val id: String, val time: Instant)

    /** What the context held when a message came, [line] its uuid: a rewind to before it brings that back. */
    data class Point(val line: String, val contextTokens: Long, val compacted: Boolean)

    /**
     * Incremental main-conversation usage state: cumulative token totals, latest context-window size, compaction count,
     * a bounded window of recent `message.id` snapshots for last-write-wins deduplication across streaming chunks, the
     * prompt [cache], the last [request], the model set since the last reply and the [points] a rewind may go back to.
     */
    data class UsageState(
        val inputTokens: Long = 0L,
        val cacheCreation5mTokens: Long = 0L,
        val cacheCreation1hTokens: Long = 0L,
        val cacheReadTokens: Long = 0L,
        val outputTokens: Long = 0L,
        val apiCalls: Int = 0,
        val contextTokens: Long = 0L,
        val compactions: Int = 0,
        val lastCompactionPreTokens: Long? = null,
        val compactedSinceLastReply: Boolean = false,
        val recent: List<MessageUsage> = emptyList(),
        val cache: PromptCache? = null,
        val request: Request? = null,
        val modelSet: String? = null,
        val points: List<Point> = emptyList(),
    ) {
        /** [lastMessage]: the time of the message before [line]. */
        internal fun next(line: Line, lastMessage: Instant?): UsageState {
            if (line.text.startsWith(API_REQUEST)) return copy(request = request(line.text))
            rewind(line)?.let { cut ->
                val at = points.indexOfFirst { it.line == cut }
                val point = line.check(points.getOrNull(at), "rewound to before an unknown message")
                // The cache stays: every later request read what is left of the conversation again.
                return copy(contextTokens = point.contextTokens, compactedSinceLastReply = point.compacted, points = points.take(at))
            }
            if (MODEL_SET in line) modelSet(line)?.let { return copy(modelSet = it) }
            point(line)?.let { return copy(points = points + Point(it, contextTokens, compactedSinceLastReply)) }
            if (ASSISTANT !in line && COMPACT_BOUNDARY !in line) return this
            return when (val event = parseUsageEvent(line.text)) {
                null -> this
                is UsageEvent.Compaction -> copy(
                    compactions = compactions + 1,
                    lastCompactionPreTokens = event.preTokens ?: lastCompactionPreTokens,
                    compactedSinceLastReply = true,
                )
                is UsageEvent.Reply -> applyReply(event, lastMessage)
            }
        }

        private fun applyReply(reply: UsageEvent.Reply, lastMessage: Instant?): UsageState {
            val id = reply.messageId
            val existing = if (id != null) recent.firstOrNull { it.id == id } else null
            val nextInput = inputTokens - (existing?.input ?: 0L) + reply.input
            val nextCache5m = cacheCreation5mTokens - (existing?.cache5m ?: 0L) + reply.cache5m
            val nextCache1h = cacheCreation1hTokens - (existing?.cache1h ?: 0L) + reply.cache1h
            val nextCacheRead = cacheReadTokens - (existing?.cacheRead ?: 0L) + reply.cacheRead
            val nextOutput = outputTokens - (existing?.output ?: 0L) + reply.output
            val nextCalls = if (existing == null) apiCalls + 1 else apiCalls
            val nextRecent = if (id == null) recent else {
                val entry = MessageUsage(id, reply.input, reply.cache5m, reply.cache1h, reply.cacheRead, reply.output)
                (recent.filterNot { it.id == id } + entry).takeLast(MAX_RECENT_MESSAGES)
            }
            val promptSize = reply.input + reply.cache5m + reply.cache1h + reply.cacheRead
            val nextContext = if (promptSize > 0L) promptSize else contextTokens
            val nextCompacted = if (promptSize > 0L) false else compactedSinceLastReply
            return UsageState(
                inputTokens = nextInput,
                cacheCreation5mTokens = nextCache5m,
                cacheCreation1hTokens = nextCache1h,
                cacheReadTokens = nextCacheRead,
                outputTokens = nextOutput,
                apiCalls = nextCalls,
                contextTokens = nextContext,
                compactions = compactions,
                lastCompactionPreTokens = lastCompactionPreTokens,
                compactedSinceLastReply = nextCompacted,
                recent = nextRecent,
                cache = nextCache(reply, known = existing != null, lastMessage),
                request = request,
                points = points,
            )
        }

        /** The lifetime runs from the start of a request, not from the end of its reply. [known]: an earlier line told of this reply. */
        private fun nextCache(reply: UsageEvent.Reply, known: Boolean, lastMessage: Instant?): PromptCache? {
            val lifetime = when {
                reply.cache5m > 0L -> 5L
                reply.cache1h > 0L -> 60L
                reply.cacheRead > 0L -> cache?.lifetimeMinutes
                else -> null
            } ?: return cache
            // A `claude` before 2.1.304 noted no requests: what it answers was there when the request started, so its time is no later.
            val started = request?.takeIf { it.id == reply.requestId }?.time ?: cache?.renewed?.takeIf { known } ?: lastMessage ?: reply.time
            return PromptCache(minOf(started, reply.time), lifetime)
        }

        fun toSessionUsage(): SessionUsage? = if (apiCalls == 0 && compactions == 0) null else SessionUsage(
            inputTokens = inputTokens,
            cacheCreation5mTokens = cacheCreation5mTokens,
            cacheCreation1hTokens = cacheCreation1hTokens,
            cacheReadTokens = cacheReadTokens,
            outputTokens = outputTokens,
            apiCalls = apiCalls,
            contextTokens = contextTokens,
            compactions = compactions,
            lastCompactionPreTokens = lastCompactionPreTokens,
            compactedSinceLastReply = compactedSinceLastReply,
            cache = cache,
            modelSet = modelSet,
        )

        companion object {
            val EMPTY = UsageState()
            private const val MAX_RECENT_MESSAGES = 16
        }
    }

    /**
     * A call of the main conversation whose result is not read yet: a brief or plan call counts only if the tool accepted
     * it, a shell or monitor call names its background task only in its input. Calls made in one message are all written
     * before their results, so the transcript keeps them by id.
     */
    data class Call(val tool: String, val input: JsonObject)

    /** A `tool_result` [item] of [line], with the [call] it answers when that was kept. */
    internal data class Answer(val call: Call?, val item: JsonObject, val line: Line)

    /** A line of a transcript, parsed once, by the first part that needs more than its text. */
    internal class Line(val text: String) {
        val json: JsonObject by lazy(LazyThreadSafetyMode.NONE) { JsonParser.parseString(text).asJsonObject }

        /** Not a subagent's: sidechain lines belong to the agents the main conversation started. */
        val main: Boolean get() = json["isSidechain"]?.asBoolean != true

        operator fun contains(hint: String) = hint in text

        fun <T : Any> check(value: T?, problem: String): T = checkNotNull(value) { "$problem: ${text.take(200)}" }
    }

    companion object {
        private const val CUSTOM_TITLE = "{\"type\":\"custom-title\""
        private const val AI_TITLE = "{\"type\":\"ai-title\""
        private const val CONTINUED_IN = "{\"type\":\"continued-in\""
        private const val CWD = "\"cwd\":"

        /** Human prompts kept per session: enough for an agent to judge what the session was about. */
        const val PROMPTS = 3
        private const val SAVE_INTERVAL_MS = 60_000L
        private const val ASSISTANT = "\"type\":\"assistant\""
        private const val COMPACT_BOUNDARY = "\"subtype\":\"compact_boundary\""
        private const val SYNTHETIC = "<synthetic>"
        private const val USER = "\"type\":\"user\""
        private const val QUEUED_COMMAND = "\"type\":\"queued_command\""
        private const val LAST_PROMPT = "{\"type\":\"last-prompt\""
        private const val REWOUND = "\"rewound\":true"
        private const val API_REQUEST = "{\"type\":\"api-request\","

        /** The output of `/model`, a `user` line or a `local_command` one. */
        private const val MODEL_SET_OUTPUT = "<local-command-stdout>Set model to "
        private const val MODEL_SET = "\"content\":\"$MODEL_SET_OUTPUT"

        /** Substrings of every line [messageTime] may accept; they only spare parsing the lines that cannot be messages. */
        private val MESSAGE_HINTS = listOf("\"type\":\"user\"", ASSISTANT, "\"subtype\":\"local_command\"")
        private const val NEWLINE = '\n'.code.toByte()

        /** The tools Air's PostToolUse hook watches for project changes. */
        private val EDIT_TOOLS = setOf("Write", "Edit", "MultiEdit", "NotebookEdit")
        private val EDIT_TOOL_USE = Regex("\"name\":\"(${EDIT_TOOLS.joinToString("|")})\",\"input\"")

        /** The MCP server's name comes from the user's config, so the brief tool is matched by its suffix. */
        private val BRIEF_TOOL = Regex("mcp__[^\"]*__${Brief.SET_BRIEF}|${Brief.UPDATE_PLAN}")
        private const val TOOL_RESULT = "\"type\":\"tool_result\""

        /** `my_air_canvas_show` (`dev.myair.mcp.CanvasMcpToolset`), matched by its suffix as [BRIEF_TOOL] is. */
        private val CANVAS_SHOW_TOOL = Regex("mcp__[^\"]*__my_air_canvas_show")

        private const val MONITOR = "Monitor"

        /** Calls that may run in the background and name it only in their input; agents and workflows name it in their result. */
        private val SHELL_TOOLS = setOf("Bash", "PowerShell", MONITOR)
        /** The calls kept until their result says what they did: [SHELL_TOOLS], [BRIEF_TOOL] and [CANVAS_SHOW_TOOL]. */
        private val KEPT_TOOL_USE = Regex("\"name\":\"(${SHELL_TOOLS.joinToString("|")}|${BRIEF_TOOL.pattern}|${CANVAS_SHOW_TOOL.pattern})\",\"input\"")
        private const val ASYNC_LAUNCHED = "\"status\":\"async_launched\""

        /** The line `claude` writes when a notification is queued for the conversation, before the model reads it. */
        private const val ENQUEUE = "{\"type\":\"queue-operation\",\"operation\":\"enqueue\""
        private const val TASK_NOTIFICATION = "<task-notification>"

        /** How a monitor's event says it timed out; no final notification follows. */
        private const val MONITOR_EXPIRED = "[Monitor expired"

        /** How a background shell's result names its output file. */
        private val SHELL_OUTPUT = Regex("Output is being written to: (.+?\\.output)")

        /** In the `toolUseResult` of an Artifact publish, which names the artifact's url, title and local file. */
        private const val ARTIFACT = "\"artifact_id\":"

        /**
         * The attachment `claude` writes with the session's environment: the directory it works in (following `cd` and
         * `EnterWorktree`), whether that is a worktree, the directories added to it.
         */
        private const val ENVIRONMENT = "\"attachment\":{\"type\":\"environment\",\"snapshot\":"

        /** The attachment listing the skills: all of them at the start (`isInitial`), the ones added later after it. */
        private const val SKILL_LISTING = "\"attachment\":{\"type\":\"skill_listing\""

        /** The attachment naming the deferred tools added and removed, MCP ones among them, as servers connect and go. */
        private const val DEFERRED_TOOLS = "\"attachment\":{\"type\":\"deferred_tools_delta\""
        private const val MCP_TOOL = "mcp__"

        fun parse(file: Path): ClaudeSession? = read(file, Transcript.EMPTY).toSession(file)

        /**
         * Continues [from] with the complete lines after its offset; a line still being written is left for the next read, one
         * that cannot be read is left out when [onBadLine] returns.
         */
        fun read(file: Path, from: Transcript, onBadLine: (Exception) -> Unit = { throw it }): Transcript {
            var transcript = from
            val offset = forEachCompleteLine(file, from.offset) { line ->
                transcript = try {
                    transcript.next(Line(line))
                } catch (e: Exception) {
                    onBadLine(e)
                    transcript
                }
            }
            return transcript.copy(offset = offset)
        }

        /** Whether a line of [file] ends at [offset]; where reading stopped after one, none does once the file was rewritten. */
        internal fun endsLine(file: Path, offset: Long): Boolean = offset == 0L || FileChannel.open(file).use { channel ->
            val last = ByteBuffer.allocate(1)
            channel.read(last, offset - 1) == 1 && last[0] == NEWLINE
        }

        /**
         * The frame a `my_air_canvas_show` result names: its JSON's `folder` (the folder id) and `frame`. A text that is no
         * such JSON is no frame: the tool's own output, so a My Air from before canvases or a tool of the same name elsewhere.
         */
        private fun shownFrame(text: String): ShownFrame? {
            val o = runCatching { JsonParser.parseString(text) }.getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            fun string(key: String) = o[key]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            return ShownFrame(string("folder") ?: return null, string("frame") ?: return null)
        }

        /** The text of a `tool_result` [item]: its `content` string, or the one text block an MCP tool's result holds. */
        private fun resultText(item: JsonObject, line: Line): String {
            val content = item["content"]
            if (content.isJsonPrimitive) return content.asString
            val block = line.check(content.asJsonArray.singleOrNull()?.asJsonObject?.takeIf { it["type"].asString == "text" }, "tool result without one text block")
            return block["text"].asString
        }

        /** [this] with the shell, monitor, brief and plan calls of [line], when it is an assistant message of the main conversation. */
        private fun Map<String, Call>.recorded(line: Line): Map<String, Call> {
            if (ASSISTANT !in line || !KEPT_TOOL_USE.containsMatchIn(line.text) || !line.main) return this
            return this + toolUses(line.json).filter { it["name"].asString.let { name -> name in SHELL_TOOLS || BRIEF_TOOL.matches(name) || CANVAS_SHOW_TOOL.matches(name) } }
                .map { it["id"].asString to Call(it["name"].asString, it.getAsJsonObject("input")) }
        }

        /** The calls still waiting after [line], and its `tool_result` items when one answers a kept call or launched an agent or workflow. */
        private fun answered(calls: Map<String, Call>, line: Line): Pair<Map<String, Call>, List<Answer>> {
            if (TOOL_RESULT !in line || (calls.keys.none { "\"$it\"" in line.text } && ASYNC_LAUNCHED !in line) || !line.main) return calls to emptyList()
            val items = line.json.getAsJsonObject("message").getAsJsonArray("content").map { it.asJsonObject }.filter { it["type"].asString == "tool_result" }
            return calls - items.map { it["tool_use_id"].asString }.toSet() to items.map { Answer(calls[it["tool_use_id"].asString], it, line) }
        }

        /** [this] with the tasks [answers] sent to the background: a shell or monitor call's, an agent or workflow launched. */
        private fun Map<String, BackgroundTask>.launched(answers: List<Answer>): Map<String, BackgroundTask> = this + answers.mapNotNull { (call, item, line) ->
            val result = line.json["toolUseResult"] as? JsonObject
            when {
                call != null && call.tool !in SHELL_TOOLS -> null
                result == null -> null
                call != null -> {
                    val kind = if (call.tool == MONITOR) BackgroundTask.Kind.MONITOR else BackgroundTask.Kind.SHELL
                    (result["backgroundTaskId"] ?: result["taskId"].takeIf { kind == BackgroundTask.Kind.MONITOR })?.let {
                        // A call the tool rejects may have no command, and never runs.
                        val command = line.check(call.input["command"]?.asString, "background task without a command")
                        // A shell call may come without a description; its command's first line names it then.
                        val description = call.input["description"]?.asString ?: command.lineSequence().first()
                        val output = item["content"].takeIf { c -> c.isJsonPrimitive }?.let { c -> SHELL_OUTPUT.find(c.asString) }
                        BackgroundTask(it.asString, kind, description, time(line.json), output?.let { m -> Path.of(m.groupValues[1]) }, command = command)
                    }
                }
                result["status"]?.asString != "async_launched" -> null
                result.has("agentId") -> BackgroundTask(
                    result["agentId"].asString, BackgroundTask.Kind.AGENT, result["description"].asString, time(line.json),
                    result["outputFile"]?.asString?.let(Path::of), model = result["resolvedModel"]?.asString,
                    command = line.check(result["prompt"]?.asString, "agent launched without a prompt"),
                )
                else -> BackgroundTask(
                    result["taskId"].asString, BackgroundTask.Kind.WORKFLOW, result["summary"].asString, time(line.json),
                    script = Path.of(line.check(result["scriptPath"]?.asString, "workflow launched without a scriptPath")),
                )
            }
        }.associateBy { it.id }

        /**
         * [this] after [line] when it queues a task notification. A monitor's events carry no status, but for the last ones
         * its stream ended with; the notification that ends a task does. An agent sent another message notifies again,
         * and its latest end counts.
         */
        private fun Map<String, BackgroundTask>.notified(line: Line): Map<String, BackgroundTask> {
            if (!line.text.startsWith(ENQUEUE) || TASK_NOTIFICATION !in line) return this
            val o = line.json
            val content = o["content"].asString
            val status = tag(content, "status")
            val id = tag(content, "task-id")
            if (status != null) line.check(id, "final notification without a task id")
            val task = id?.let(::get) ?: return this
            val event = tag(content, "event")
            val at = time(o)
            val counted = if (event == null) task else task.copy(
                events = task.events + 1,
                lastEvent = at,
                eventLog = (task.eventLog + BackgroundTask.MonitorEvent(at, event)).takeLast(MAX_MONITOR_EVENTS),
            )
            return this + (task.id to when {
                event != null && event.startsWith(MONITOR_EXPIRED) -> task.copy(end = BackgroundTask.End(at, BackgroundTask.Status.EXPIRED, event))
                status == null -> counted
                else -> counted.copy(
                    output = tag(content, "output-file")?.let(Path::of) ?: task.output,
                    end = BackgroundTask.End(
                        at,
                        BackgroundTask.Status.valueOf(status.uppercase()),
                        line.check(tag(content, "summary"), "final notification without a summary"),
                        result = resultTag(content),
                    ),
                    // After an agent's result, whose text may hold anything.
                    usage = content.lastIndexOf("<usage>").takeIf { it >= 0 }?.let { usage(content.substring(it)) } ?: task.usage,
                )
            })
        }

        /**
         * [this] with the artifact of [line] when it is an Artifact publish of the main conversation; a republished one keeps
         * its place. An `open` result (`opened`, no `path`) names an artifact without publishing it.
         */
        private fun Map<String, Artifact>.published(line: Line): Map<String, Artifact> {
            if (ARTIFACT !in line || !line.main) return this
            val r = line.json.getAsJsonObject("toolUseResult") ?: return this
            if (r["opened"]?.asBoolean == true) return this
            fun field(name: String) = line.check(r[name]?.asString, "artifact result without $name")
            return this + (field("artifact_id") to Artifact(field("artifact_id"), field("title"), field("url"), Path.of(field("path"))))
        }

        /** Event extracted from a single transcript line for [UsageState]. */
        private sealed interface UsageEvent {
            data class Compaction(val preTokens: Long?) : UsageEvent
            data class Reply(
                val messageId: String?,
                val input: Long,
                val cache5m: Long,
                val cache1h: Long,
                val cacheRead: Long,
                val output: Long,
                val time: Instant,
                val requestId: String?,
            ) : UsageEvent
        }

        /** The first line a rewind took out of the conversation, when [line] tells of one. */
        private fun rewind(line: Line): String? {
            if (REWOUND !in line || !line.text.startsWith(LAST_PROMPT) || line.json["rewound"]?.asBoolean != true) return null
            return line.check(line.json["cutUuid"]?.asString, "rewind without cutUuid")
        }

        /** The uuid of [line] when it is a message a rewind may go back to before. */
        private fun point(line: Line): String? {
            val user = USER in line && TOOL_RESULT !in line
            if (!user && QUEUED_COMMAND !in line || !line.main) return null
            return when (line.json["type"]?.asString) {
                "user" -> line.json["uuid"]?.asString
                "attachment" -> line.json["uuid"]?.asString?.takeIf { line.json.getAsJsonObject("attachment")["type"]?.asString == "queued_command" }
                else -> null
            }
        }

        /** Reads no further than the time: what was asked follows, and is long. */
        private fun request(line: String): Request = JsonReader(StringReader(line)).use { reader ->
            var id: String? = null
            var time: String? = null
            reader.beginObject()
            while (reader.hasNext() && (id == null || time == null)) when (reader.nextName()) {
                "id" -> id = reader.nextString()
                "timestamp" -> time = reader.nextString()
                else -> reader.skipValue()
            }
            Request(
                checkNotNull(id) { "request without id: ${line.take(200)}" },
                Instant.parse(checkNotNull(time) { "request without timestamp: ${line.take(200)}" }),
            )
        }

        /** What a `/model` of the main conversation says it set; null when [line] only quotes one. */
        private fun modelSet(line: Line): String? {
            if (!line.main) return null
            val content = when (line.json["type"]?.asString) {
                "user" -> line.json.getAsJsonObject("message")["content"]
                "system" -> line.json["content"]
                else -> null
            }
            return content?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.startsWith(MODEL_SET_OUTPUT) }
                ?.removePrefix(MODEL_SET_OUTPUT)?.substringBefore("</local-command-stdout>")
        }

        /**
         * Streaming parse of usage and compaction metadata from [line] without building a full JSON DOM.
         * Skips sidechain, meta, `<synthetic>`, and API error lines.
         */
        private fun parseUsageEvent(line: String): UsageEvent? {
            var type: String? = null
            var subtype: String? = null
            var aside = false
            var apiError = false
            var preTokens: Long? = null
            var model: String? = null
            var messageId: String? = null
            var timestamp: String? = null
            var requestId: String? = null
            var hasUsage = false
            var input = 0L
            var cacheCreateTotal: Long? = null
            var cache5mExplicit: Long? = null
            var cache1hExplicit: Long? = null
            var cacheRead = 0L
            var output = 0L

            JsonReader(StringReader(line)).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) when (reader.nextName()) {
                    "type" -> type = reader.nextString()
                    "subtype" -> subtype = if (reader.peek() == JsonToken.STRING) reader.nextString() else null.also { reader.skipValue() }
                    "isMeta", "isSidechain" -> aside = reader.nextBoolean() || aside
                    "timestamp" -> timestamp = reader.nextString()
                    "requestRef" -> requestId = if (reader.peek() == JsonToken.STRING) reader.nextString() else null.also { reader.skipValue() }
                    "isApiErrorMessage" -> apiError = reader.nextBoolean() || apiError
                    "compactMetadata", "compact_metadata" -> if (reader.peek() != JsonToken.BEGIN_OBJECT) reader.skipValue() else {
                        reader.beginObject()
                        while (reader.hasNext()) when (reader.nextName()) {
                            "preTokens", "pre_tokens" -> preTokens = if (reader.peek() == JsonToken.NUMBER) reader.nextLong() else null.also { reader.skipValue() }
                            else -> reader.skipValue()
                        }
                        reader.endObject()
                    }
                    "message" -> if (reader.peek() != JsonToken.BEGIN_OBJECT) reader.skipValue() else {
                        reader.beginObject()
                        while (reader.hasNext()) when (reader.nextName()) {
                            "id" -> messageId = if (reader.peek() == JsonToken.STRING) reader.nextString() else null.also { reader.skipValue() }
                            "model" -> model = if (reader.peek() == JsonToken.STRING) reader.nextString() else null.also { reader.skipValue() }
                            "usage" -> if (reader.peek() != JsonToken.BEGIN_OBJECT) reader.skipValue() else {
                                hasUsage = true
                                reader.beginObject()
                                while (reader.hasNext()) when (reader.nextName()) {
                                    "input_tokens" -> input = reader.nextLong()
                                    "output_tokens" -> output = reader.nextLong()
                                    "cache_read_input_tokens" -> cacheRead = reader.nextLong()
                                    "cache_creation_input_tokens" -> cacheCreateTotal = reader.nextLong()
                                    "cache_creation" -> if (reader.peek() != JsonToken.BEGIN_OBJECT) reader.skipValue() else {
                                        reader.beginObject()
                                        while (reader.hasNext()) when (reader.nextName()) {
                                            "ephemeral_5m_input_tokens" -> cache5mExplicit = reader.nextLong()
                                            "ephemeral_1h_input_tokens" -> cache1hExplicit = reader.nextLong()
                                            else -> reader.skipValue()
                                        }
                                        reader.endObject()
                                    }
                                    else -> reader.skipValue()
                                }
                                reader.endObject()
                            }
                            else -> reader.skipValue()
                        }
                        reader.endObject()
                    }
                    else -> reader.skipValue()
                }
            }
            if (aside || apiError) return null
            if (type == "system" && subtype == "compact_boundary") return UsageEvent.Compaction(preTokens)
            if (type == "assistant" && model != SYNTHETIC && hasUsage) {
                val totalCreate = cacheCreateTotal ?: ((cache5mExplicit ?: 0L) + (cache1hExplicit ?: 0L))
                val cache1h = cache1hExplicit ?: 0L
                val cache5m = cache5mExplicit ?: (totalCreate - cache1h).coerceAtLeast(0L)
                val time = Instant.parse(checkNotNull(timestamp) { "reply without timestamp: ${line.take(200)}" })
                return UsageEvent.Reply(messageId, input, cache5m, cache1h, cacheRead, output, time, requestId)
            }
            return null
        }

        /**
         * A message of the main conversation: its [time], the [branch] checked out then, for a reply of the model the
         * [model] and [effort] it ran with and its last text item ([reply]), and whether it is a human [prompt].
         */
        private class Message(val time: Instant, val model: String?, val effort: String?, val branch: String?, val reply: String?, val prompt: Boolean)

        /**
         * [line] as a message of the main conversation: a human or assistant one, or a slash command run; null for anything
         * else. Reads only top-level fields and the model inside the body, skipping the rest without building it.
         */
        private fun message(line: String): Message? {
            var type: String? = null
            var subtype: String? = null
            var timestamp: String? = null
            var aside = false
            var model: String? = null
            var effort: String? = null
            var branch: String? = null
            var text: String? = null
            JsonReader(StringReader(line)).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) when (reader.nextName()) {
                    "type" -> type = reader.nextString()
                    "subtype" -> subtype = reader.nextString()
                    "timestamp" -> timestamp = reader.nextString()
                    "isMeta", "isSidechain" -> aside = reader.nextBoolean() || aside
                    "effort" -> effort = reader.nextString()
                    "gitBranch" -> branch = reader.nextString()
                    "message" -> if (reader.peek() != JsonToken.BEGIN_OBJECT) reader.skipValue() else {
                        reader.beginObject()
                        while (reader.hasNext()) when (reader.nextName()) {
                            "model" -> model = reader.nextString()
                            "content" -> text = lastText(reader) ?: text
                            else -> reader.skipValue()
                        }
                        reader.endObject()
                    }
                    else -> reader.skipValue()
                }
            }
            val message = type == "user" || type == "assistant" || type == "system" && subtype == "local_command"
            if (!message || aside) return null
            val time = Instant.parse(checkNotNull(timestamp) { "message without timestamp: ${line.take(200)}" })
            val onBranch = branch?.takeIf { it != "HEAD" }
            // `claude` writes its own error replies as the model `<synthetic>`.
            return if (type == "assistant" && model != SYNTHETIC) Message(time, model, effort, onBranch, text, false)
            else Message(time, null, null, onBranch, null, type == "user" && text != null)
        }

        /** A message's content: the string itself, or the last `text` item of its array; null when it has no text. */
        private fun lastText(reader: JsonReader): String? {
            if (reader.peek() == JsonToken.STRING) return reader.nextString()
            if (reader.peek() != JsonToken.BEGIN_ARRAY) return null.also { reader.skipValue() }
            var last: String? = null
            reader.beginArray()
            while (reader.hasNext()) {
                var itemType: String? = null
                var itemText: String? = null
                reader.beginObject()
                while (reader.hasNext()) when (reader.nextName()) {
                    "type" -> itemType = reader.nextString()
                    "text" -> itemText = if (reader.peek() == JsonToken.STRING) reader.nextString() else null.also { reader.skipValue() }
                    else -> reader.skipValue()
                }
                reader.endObject()
                if (itemType == "text") last = checkNotNull(itemText) { "text item without text" }
            }
            reader.endArray()
            return last
        }

        /** Paths from the edit tool calls of one assistant message; a notebook edit names its file `notebook_path`. */
        private fun editedFiles(o: JsonObject): List<String> =
            toolUses(o).filter { it["name"].asString in EDIT_TOOLS }
                .map { val input = it.getAsJsonObject("input"); checkNotNull(input["file_path"] ?: input["notebook_path"]) { "edit without a path: $it" }.asString }

        private fun toolUses(o: JsonObject): List<JsonObject> =
            o.getAsJsonObject("message").getAsJsonArray("content").map { it.asJsonObject }.filter { it["type"].asString == "tool_use" }

        /** Returns the offset just past the last newline read. */
        internal fun forEachCompleteLine(file: Path, from: Long, action: (String) -> Unit): Long {
            FileChannel.open(file).use { channel ->
                val input = Channels.newInputStream(channel.position(from))
                val buffer = ByteArray(1 shl 16)
                val line = ByteArrayOutputStream()
                var position = from
                var end = from
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) return end
                    var start = 0
                    for (i in 0 until n) if (buffer[i] == NEWLINE) {
                        line.write(buffer, start, i - start)
                        action(line.toString(Charsets.UTF_8))
                        line.reset()
                        start = i + 1
                        end = position + i + 1
                    }
                    line.write(buffer, start, n - start)
                    position += n
                }
            }
        }

        private fun time(o: JsonObject): Instant = Instant.parse(checkNotNull(o["timestamp"]) { "line without timestamp: $o" }.asString)

        /** The text of the first `<name>` element of a notification. */
        private fun tag(content: String, name: String) = Regex("<$name>([\\s\\S]*?)</$name>").find(content)?.groupValues?.get(1)

        /** The `<result>` body of a final notification, matched outer-to-outer so nested tags survive. */
        private fun resultTag(content: String): String? {
            val start = content.indexOf("<result>")
            if (start < 0) return null
            val bodyStart = start + "<result>".length
            val end = content.lastIndexOf("</result>")
            if (end < bodyStart) return null
            return content.substring(bodyStart, end).trim().takeIf(String::isNotEmpty)
        }

        private const val MAX_MONITOR_EVENTS = 500

        /** The `<usage>` of an agent's or workflow's final notification; only a workflow's counts agents. */
        private fun usage(xml: String): BackgroundTask.Usage {
            fun number(name: String) = checkNotNull(tag(xml, name)) { "usage without $name: $xml" }.toLong()
            val agents = tag(xml, "agent_count")?.let { BackgroundTask.Agents(it.toInt(), number("agents_done").toInt(), number("agents_error").toInt()) }
            return BackgroundTask.Usage(number("subagent_tokens"), number("tool_uses").toInt(), agents)
        }

        /** How `claude` writes a skill the human ran; its expansion follows as a meta line. Built-in commands carry no message tag. */
        private const val SKILL_COMMAND = "<command-message>"
        private val COMMAND_NAME = Regex("<command-name>([^<]+)</command-name>")
        private val COMMAND_ARGS = Regex("<command-args>([\\s\\S]*?)</command-args>")

        /** Plain text the human typed, or a skill they ran as they typed it; tool results and harness-injected `<...>` blocks are not prompts. */
        internal fun promptText(o: JsonObject): String? {
            val content = o.getAsJsonObject("message")["content"]
            val text = if (content.isJsonPrimitive) content.asString
            else content.asJsonArray.map { it.asJsonObject }.firstOrNull { it["type"].asString == "text" }?.get("text")?.asString
            if (text != null && text.startsWith(SKILL_COMMAND)) {
                val name = checkNotNull(COMMAND_NAME.find(text)) { "skill command without a name: ${text.take(200)}" }.groupValues[1]
                return "$name ${COMMAND_ARGS.find(text)?.groupValues?.get(1).orEmpty()}".trim()
            }
            return text?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("<") }
        }
    }
}
