package dev.myair.sessionview

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.myair.actions.processBuilder
import dev.myair.actions.windowsArgument
import dev.myair.store.OnProblem
import dev.myair.store.Profile
import dev.myair.store.profileEnv
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * The environment changes for a stream-json `claude` of [profile]: every `CLAUDE*` variable the IDE has is removed, since those
 * of a Claude Code session the IDE was started from (`CLAUDE_CODE_CHILD_SESSION`) turn transcript saving off.
 */
fun streamEnv(profile: Profile, inherited: Set<String> = System.getenv().keys): Map<String, String?> =
    inherited.filter { it.startsWith("CLAUDE", ignoreCase = true) }.associateWith { null } + profileEnv(profile)

/** How a process ended. [requested]: [SessionProcess.close] was called. [stderr] is the end of what it printed there. */
data class ProcessEnd(val exitCode: Int, val requested: Boolean, val stderr: String)

open class ControlRequestFailed(message: String) : RuntimeException(message)

/** claude left the conversation as it was. */
class RewindRefused(message: String) : ControlRequestFailed(message)

/** The process ended before it answered, which [SessionProcess.Listener.ended] tells too. */
class ClaudeEnded(message: String) : ControlRequestFailed(message)

/**
 * One `claude -p` that speaks stream-json, started by [command] (the executable and [streamArgs]) in [dir]. It lives until
 * [close], or until its stdin ends, which the death of the IDE brings about too. The [listener] is called from one thread at a time;
 * [Listener.ended] comes last.
 */
class SessionProcess(command: List<String>, dir: Path, env: Map<String, String?>, private val listener: Listener, private val onProblem: OnProblem) {
    interface Listener {
        /** A line of stdout that is no control message. */
        fun event(line: JsonObject)

        /** Claude waits until [answer] or [deny] is called with it, or [requestWithdrawn]. */
        fun requested(request: PermissionRequest)

        /** The request [id] needs no answer any more: the turn was interrupted. */
        fun requestWithdrawn(id: String)

        /** Claude asked for something this build does not know, and was told so. */
        fun requestRefused(id: String, subtype: String)

        fun ended(end: ProcessEnd)
    }

    private val process: Process = processBuilder(command.map(::windowsArgument), dir, env).start()
    private val replies = ConcurrentHashMap<String, CompletableFuture<JsonObject>>()
    private val open = LinkedHashMap<String, PermissionRequest>().let { java.util.Collections.synchronizedMap(it) }

    /** What claude waits for, neither answered nor withdrawn, oldest first. */
    val requests: List<PermissionRequest> get() = synchronized(open) { open.values.toList() }
    private val closing = AtomicBoolean()
    private val stderr = ArrayDeque<String>()
    private val end = CompletableFuture<ProcessEnd>()

    // A write blocks for as long as claude does not read, so none happens on a caller's thread.
    private val stdin: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "claude ${process.pid()} stdin").apply { isDaemon = true } }

    val pid: Long get() = process.pid()

    /** Completes once the process is gone. */
    val ended: CompletableFuture<ProcessEnd> get() = end.copy()

    private val stderrReader = thread(isDaemon = true, name = "claude $pid stderr", start = false) {
        process.errorReader(Charsets.UTF_8).forEachLine { line ->
            synchronized(stderr) {
                stderr.addLast(line)
                if (stderr.size > STDERR_LINES) stderr.removeFirst()
            }
        }
    }
    private val stdoutReader = thread(isDaemon = true, name = "claude $pid stdout", start = false) { process.inputReader(Charsets.UTF_8).forEachLine(::received) }

    /** Begins to read what the process says and asks it for its commands and models. Once. */
    fun start(): CompletableFuture<SessionCapabilities> {
        stderrReader.start()
        stdoutReader.start()
        val capabilities = control(json("subtype" to "initialize")).thenApply(ControlProtocol::capabilities)
        thread(isDaemon = true, name = "claude $pid end", block = ::awaitEnd)
        return capabilities
    }

    fun send(uuid: String, text: String, images: List<ImageAttachment> = emptyList()) = write(ControlProtocol.userMessage(uuid, text, images))

    /** Ends the running turn; messages still queued are taken up after it. */
    fun interrupt(): CompletableFuture<Unit> = control(json("subtype" to "interrupt")).thenApply {}

    /** Ends the running turn and takes back the messages still queued; completes with the uuids of those it took back. */
    fun interruptAll(): CompletableFuture<List<String>> = control(json("subtype" to "interrupt", "cancel_queued" to true)).thenApply(ControlProtocol::cancelled)

    /**
     * Takes the conversation back to before the message [target], ending a running turn, and stops the background tasks.
     * [last] is the last message of the conversation: claude refuses when it has read another one since. Fails with [RewindRefused].
     */
    fun rewind(target: String, last: String): CompletableFuture<Unit> = control(ControlProtocol.rewind(target, last)).thenApply(ControlProtocol::rewound)

    /** Brings the files claude's tools changed since the message [target] back as they were; with [dryRun] only tells which. */
    fun rewindFiles(target: String, dryRun: Boolean): CompletableFuture<FilesBack> =
        control(json("subtype" to "rewind_files", "user_message_id" to target, "dry_run" to dryRun)).thenApply(ControlProtocol::filesBack)

    /** Completes with the model claude resolved [model] to. */
    fun setModel(model: String): CompletableFuture<String> = control(json("subtype" to "set_model", "model" to model)).thenApply { it.required("model") }

    /** Completes with the mode claude is in now. */
    fun setPermissionMode(mode: String): CompletableFuture<String> =
        control(json("subtype" to "set_permission_mode", "mode" to mode)).thenApply { it.required("mode") }

    /** The model and effort the next request to the model will use. */
    fun settings(): CompletableFuture<AppliedSettings> = control(json("subtype" to "get_settings")).thenApply(ControlProtocol::appliedSettings)

    /**
     * The account's limits and the session's usage, for [UsageLimits.ofUsage]. Free: claude asks its usage service, no model. Without
     * the scan of all transcripts, and `detached`, so that a message sent meanwhile does not wait for the answer.
     */
    fun usage(): CompletableFuture<JsonObject> = control(json("subtype" to "get_usage", "skip_behaviors" to true, "detached" to true))

    /** Changes the effort for this session only. Claude acknowledges a level it does not know too, so what it applied is read back. */
    fun setEffort(effort: String): CompletableFuture<Unit> =
        control(json("subtype" to "apply_flag_settings", "settings" to json("effortLevel" to effort))).thenCompose { settings() }.thenApply {
            if (it.effort != effort) throw ControlRequestFailed("claude kept the effort at ${it.effort} instead of $effort")
        }

    /** Lets the tool run, with [permissions] of its suggestions granted. False when the request was withdrawn meanwhile. */
    fun allow(request: PermissionRequest, permissions: List<JsonObject> = emptyList()): Boolean {
        require(request.questions.isEmpty()) { "${request.tool} needs answers" }
        require(request.suggestions.containsAll(permissions)) { "not suggested by claude: $permissions" }
        return reply(request, ControlProtocol.allow(request.input, permissions))
    }

    /** Answers every question of [request]; [answers] is keyed by the question's text. False when it was withdrawn meanwhile. */
    fun answer(request: PermissionRequest, answers: Map<String, String>): Boolean {
        require(request.questions.isNotEmpty() && answers.keys == request.questions.mapTo(HashSet()) { it.text }) { "answers to ${answers.keys} for ${request.questions}" }
        val input = request.input.deepCopy().apply { add("answers", json(*answers.toList().toTypedArray())) }
        return reply(request, ControlProtocol.allow(input, emptyList()))
    }

    /** Refuses the tool or the questions; claude reads [message]. False when the request was withdrawn meanwhile. */
    fun deny(request: PermissionRequest, message: String): Boolean = reply(request, ControlProtocol.deny(message))

    private fun reply(request: PermissionRequest, response: JsonObject): Boolean {
        open.remove(request.id) ?: return false
        write(ControlProtocol.answer(request.id, response))
        return true
    }

    /**
     * Ends the process by ending its stdin, and after [grace] kills it with what it started. By itself it would first finish
     * the running turn, so [interrupt] that one. The session may start elsewhere once this completes.
     */
    fun close(interrupt: Boolean = false, grace: Duration = Duration.ofSeconds(5)): CompletableFuture<ProcessEnd> {
        if (closing.compareAndSet(false, true)) {
            if (interrupt) writeBytes(ControlProtocol.request(UUID.randomUUID().toString(), json("subtype" to "interrupt")))
            // A process that ended meanwhile has closed the pipe itself.
            runOnStdin { runCatching { process.outputStream.close() } }
            stdin.shutdown()
            thread(isDaemon = true, name = "claude $pid close") {
                if (!process.waitFor(grace.toMillis(), TimeUnit.MILLISECONDS)) {
                    process.descendants().forEach { it.destroyForcibly() }
                    process.destroyForcibly()
                }
            }
        }
        return ended
    }

    private fun control(request: JsonObject): CompletableFuture<JsonObject> {
        val id = UUID.randomUUID().toString()
        val reply = CompletableFuture<JsonObject>()
        replies[id] = reply
        if (!writeBytes(ControlProtocol.request(id, request))) replies.remove(id)?.completeExceptionally(ClaudeEnded("claude has ended"))
        return reply
    }

    private fun write(message: JsonObject) {
        check(!closing.get()) { "claude $pid is closing" }
        check(writeBytes(message)) { "claude $pid has ended" }
    }

    /** False once the process ended. */
    private fun writeBytes(message: JsonObject): Boolean {
        val bytes = (message.toString() + "\n").toByteArray()
        return runOnStdin {
            try {
                process.outputStream.write(bytes)
                process.outputStream.flush()
            } catch (e: IOException) {
                // A process that ended has its own report.
                if (process.isAlive && !closing.get()) onProblem("cannot write to claude $pid", e)
            }
        }
    }

    private fun runOnStdin(task: () -> Unit): Boolean = try {
        stdin.execute(task)
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    private fun received(text: String) {
        if (text.isBlank()) return
        try {
            val line = JsonParser.parseString(text).asJsonObject
            when (line.string("type")) {
                "control_response" -> controlReply(checkNotNull(line.obj("response")) { "control_response without a response" })
                "control_request" -> controlRequest(line.required("request_id"), checkNotNull(line.obj("request")) { "control_request without a request" })
                "control_cancel_request" -> line.required("request_id").let { if (open.remove(it) != null) listener.requestWithdrawn(it) }
                else -> listener.event(line)
            }
        } catch (e: RuntimeException) {
            // One line claude or a hook printed wrong must not end the reading of the others.
            onProblem("cannot take a line of claude's output: ${text.take(300)}", e)
        }
    }

    private fun controlReply(response: JsonObject) {
        // Claude also echoes the answers it got, under the ids of its own requests.
        val reply = replies.remove(response.required("request_id")) ?: return
        if (response.string("subtype") == "success") reply.complete(response.obj("response") ?: JsonObject())
        else reply.completeExceptionally(ControlRequestFailed(response.string("error") ?: response.toString()))
    }

    private fun controlRequest(id: String, request: JsonObject) {
        val subtype = request.string("subtype")
        val permission = if (subtype != "can_use_tool") null else try {
            ControlProtocol.permissionRequest(id, request)
        } catch (e: RuntimeException) {
            onProblem("cannot read a permission request: ${request.toString().take(500)}", e)
            null
        }
        if (permission == null) {
            // Never an allow: claude goes on as with a request nobody could show to the user.
            writeBytes(ControlProtocol.refusal(id, "My Air does not support the control request $subtype"))
            return listener.requestRefused(id, subtype.toString())
        }
        open[id] = permission
        listener.requested(permission)
    }

    private fun awaitEnd() {
        val code = process.waitFor()
        // A process a tool left running may hold the pipes open past claude's end.
        stdoutReader.join(PIPE_GRACE_MS)
        stderrReader.join(PIPE_GRACE_MS)
        val result = ProcessEnd(code, closing.get(), synchronized(stderr) { stderr.joinToString("\n") })
        stdin.shutdown()
        requests.forEach { if (open.remove(it.id) != null) listener.requestWithdrawn(it.id) }
        try {
            listener.ended(result)
        } finally {
            end.complete(result)
            replies.keys.toList().forEach { replies.remove(it)?.completeExceptionally(ClaudeEnded("claude ended (exit $code) ${result.stderr}".trim())) }
        }
    }

    private companion object {
        const val STDERR_LINES = 100
        const val PIPE_GRACE_MS = 2_000L
    }
}
