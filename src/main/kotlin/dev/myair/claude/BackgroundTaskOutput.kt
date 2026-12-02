package dev.myair.claude

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime

/**
 * Resolves the readable output file for [task]. On Windows, Claude Code's temp `tasks/<agentId>.output` is often a
 * 0-byte placeholder while the real subagent transcript lives at `<transcriptDir>/<sessionId>/subagents/agent-<id>.jsonl`.
 */
fun resolveBackgroundTaskFile(session: ClaudeSession?, task: BackgroundTask): Path? {
    val subagent = if (task.kind == BackgroundTask.Kind.AGENT) {
        session?.transcript?.parent
            ?.resolve(session.id)
            ?.resolve("subagents")
            ?.resolve("agent-${task.id}.jsonl")
    } else null
    if (subagent != null && subagent.exists() && (runCatching { Files.size(subagent) }.getOrNull() ?: 0L) > 0L) {
        return subagent
    }
    val output = task.output
    if (output != null && output.exists() && (runCatching { Files.size(output) }.getOrNull() ?: 0L) > 0L) {
        return output
    }
    return subagent?.takeIf { it.exists() } ?: output?.takeIf { it.exists() } ?: output
}

/** One item in a background agent's transcript timeline. */
sealed interface AgentEntry {
    val timestamp: Instant?

    data class UserPrompt(override val timestamp: Instant?, val text: String) : AgentEntry
    data class AssistantText(override val timestamp: Instant?, val text: String) : AgentEntry
    data class Thinking(override val timestamp: Instant?, val text: String) : AgentEntry
    data class ToolCall(
        val id: String,
        override val timestamp: Instant?,
        val name: String,
        val summary: String,
        val inputJson: String,
        val result: String? = null,
        val isError: Boolean = false,
        val endedAt: Instant? = null,
    ) : AgentEntry
}

/**
 * Incremental reader for a background agent's `.jsonl` output file. Appended lines are parsed without re-reading the
 * prefix; if the file changes or shrinks, reading starts over.
 */
data class AgentTranscript(
    val file: Path?,
    val offset: Long,
    val entries: List<AgentEntry>,
    val touchedFiles: List<Path>,
    val tokens: Long,
    val toolUses: Int,
    val lastActivity: Instant?,
    val isJsonl: Boolean = true,
    val handbackReport: String? = null,
) {
    /** The most recent tool call, if any. */
    val lastTool: AgentEntry.ToolCall?
        get() = entries.asReversed().firstOrNull { it is AgentEntry.ToolCall } as? AgentEntry.ToolCall

    /** The most recent assistant text block, if any. */
    val lastReply: String?
        get() = (entries.asReversed().firstOrNull { it is AgentEntry.AssistantText } as? AgentEntry.AssistantText)?.text

    /** One-line summary of what the agent is currently doing or last did. */
    fun liveActivityLine(): String? {
        val last = entries.lastOrNull() ?: return null
        return when (last) {
            is AgentEntry.ToolCall -> {
                val state = when {
                    last.result == null -> "Running"
                    last.isError -> "Error in"
                    else -> "Ran"
                }
                val detail = last.summary.takeIf(String::isNotEmpty)?.let { ": $it" }.orEmpty()
                "$state ${last.name}$detail"
            }
            is AgentEntry.AssistantText -> firstLine(last.text)
            is AgentEntry.Thinking -> "Thinking: ${firstLine(last.text)}"
            is AgentEntry.UserPrompt -> "Prompt: ${firstLine(last.text)}"
        }
    }

    companion object {
        val EMPTY = AgentTranscript(null, 0L, emptyList(), emptyList(), 0L, 0, null, true)

        private val FILE_WRITE_TOOLS = setOf("Edit", "Write", "NotebookEdit")

        /** Reads [file] incrementally from [previous] when it is the same file and has not shrunk. */
        fun read(file: Path, previous: AgentTranscript = EMPTY): AgentTranscript {
            if (!file.exists()) return EMPTY
            val size = runCatching { Files.size(file) }.getOrNull() ?: return EMPTY
            if (previous.file == file && size == previous.offset) return previous
            val base = if (previous.file == file && size > previous.offset) previous else EMPTY

            val entries = base.entries.toMutableList()
            val toolIndex = HashMap<String, Int>()
            for (i in entries.indices) {
                val e = entries[i]
                if (e is AgentEntry.ToolCall) toolIndex[e.id] = i
            }
            val touched = LinkedHashSet(base.touchedFiles)
            var tokens = base.tokens
            var toolUses = base.toolUses
            var lastActivity = base.lastActivity
            var isJsonl = base.isJsonl
            var handbackReport = base.handbackReport
            var sawAnyLine = base.offset > 0

            val end = ClaudeSessionScanner.forEachCompleteLine(file, base.offset) { raw ->
                val line = raw.trim()
                if (line.isEmpty()) return@forEachCompleteLine
                val parsed = runCatching { JsonParser.parseString(line) }.getOrNull()
                if (parsed == null || !parsed.isJsonObject) {
                    if (!sawAnyLine) isJsonl = false
                    return@forEachCompleteLine
                }
                sawAnyLine = true
                val o = parsed.asJsonObject
                val ts = o["timestamp"]?.asString?.let { runCatching { Instant.parse(it) }.getOrNull() }
                if (ts != null) lastActivity = ts
                val isMeta = o["isMeta"]?.asBoolean == true

                when (o["type"]?.asString) {
                    "user" -> {
                        val message = o.getAsJsonObject("message") ?: return@forEachCompleteLine
                        val content = message["content"] ?: return@forEachCompleteLine
                        if (content.isJsonPrimitive) {
                            if (isMeta) return@forEachCompleteLine
                            val text = content.asString.trim()
                            if (text.isNotEmpty() && !text.startsWith("<")) {
                                entries.add(AgentEntry.UserPrompt(ts, text))
                            }
                        } else if (content.isJsonArray) {
                            for (el in content.asJsonArray) {
                                if (!el.isJsonObject) continue
                                val item = el.asJsonObject
                                when (item["type"]?.asString) {
                                    "tool_result" -> {
                                        val id = item["tool_use_id"]?.asString ?: continue
                                        val idx = toolIndex[id] ?: continue
                                        val call = entries[idx] as? AgentEntry.ToolCall ?: continue
                                        val resultText = extractToolResultText(item["content"])
                                        val isError = item["is_error"]?.asBoolean == true
                                        entries[idx] = call.copy(result = resultText, isError = isError, endedAt = ts)
                                    }
                                    "text" -> {
                                        if (isMeta) continue
                                        val text = item["text"]?.asString?.trim().orEmpty()
                                        if (text.isNotEmpty() && !text.startsWith("<")) {
                                            entries.add(AgentEntry.UserPrompt(ts, text))
                                        }
                                    }
                                }
                            }
                        }
                    }
                    "assistant" -> {
                        val message = o.getAsJsonObject("message") ?: return@forEachCompleteLine
                        if (message["model"]?.asString == "<synthetic>") return@forEachCompleteLine
                        message.getAsJsonObject("usage")?.let { u ->
                            tokens += (u["input_tokens"]?.asLong ?: 0L) +
                                (u["cache_read_input_tokens"]?.asLong ?: 0L) +
                                (u["cache_creation_input_tokens"]?.asLong ?: 0L) +
                                (u["output_tokens"]?.asLong ?: 0L)
                        }
                        val content = message["content"] ?: return@forEachCompleteLine
                        if (!content.isJsonArray) return@forEachCompleteLine
                        for (el in content.asJsonArray) {
                            if (!el.isJsonObject) continue
                            val item = el.asJsonObject
                            when (item["type"]?.asString) {
                                "thinking" -> {
                                    val text = item["thinking"]?.asString?.trim().orEmpty()
                                    if (text.isNotEmpty()) entries.add(AgentEntry.Thinking(ts, text))
                                }
                                "text" -> {
                                    val text = item["text"]?.asString?.trim().orEmpty()
                                    if (text.isNotEmpty()) entries.add(AgentEntry.AssistantText(ts, text))
                                }
                                "tool_use" -> {
                                    val id = item["id"]?.asString ?: continue
                                    val name = item["name"]?.asString ?: continue
                                    val input = item.getAsJsonObject("input") ?: JsonObject()
                                    if (name == "SubagentHandback") {
                                        input["message"]?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf(String::isNotEmpty)?.let {
                                            handbackReport = it
                                        }
                                    }
                                    if (name in FILE_WRITE_TOOLS) {
                                        val filePath = input["file_path"]?.asString ?: input["notebook_path"]?.asString
                                        if (filePath != null) runCatching { Path.of(filePath) }.getOrNull()?.let(touched::add)
                                    }
                                    val call = AgentEntry.ToolCall(
                                        id = id,
                                        timestamp = ts,
                                        name = name,
                                        summary = formatToolSummary(name, input),
                                        inputJson = input.toString(),
                                    )
                                    toolIndex[id] = entries.size
                                    entries.add(call)
                                    toolUses++
                                }
                            }
                        }
                    }
                }
            }
            return AgentTranscript(file, end, entries, touched.toList(), tokens, toolUses, lastActivity, isJsonl, handbackReport)
        }

        private fun extractToolResultText(content: JsonElement?): String {
            if (content == null || content.isJsonNull) return ""
            if (content.isJsonPrimitive) return content.asString
            if (content.isJsonArray) {
                return content.asJsonArray
                    .filter { it.isJsonObject && it.asJsonObject["type"]?.asString == "text" }
                    .mapNotNull { it.asJsonObject["text"]?.asString }
                    .joinToString("\n")
            }
            return content.toString()
        }

        /** Compact one-line summary of a tool call's main argument. */
        fun formatToolSummary(name: String, input: JsonObject): String {
            fun str(key: String) = input[key]?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf(String::isNotEmpty)
            return when (name) {
                "Read", "Edit", "Write" -> str("file_path").orEmpty()
                "NotebookEdit" -> str("notebook_path").orEmpty()
                "Bash" -> str("description") ?: str("command")?.let(::firstLine).orEmpty()
                "Grep" -> listOfNotNull(str("pattern")?.let { "/$it/" }, str("path")).joinToString(" in ")
                "Glob" -> listOfNotNull(str("pattern"), str("path")).joinToString(" in ")
                "Agent" -> str("description").orEmpty()
                "WebFetch" -> str("url").orEmpty()
                "WebSearch" -> str("query").orEmpty()
                else -> str("description") ?: str("path") ?: str("file_path") ?: str("query") ?: str("command")?.let(::firstLine)
                    ?: input.entrySet().firstOrNull { it.value.isJsonPrimitive }?.let { "${it.key}=${firstLine(it.value.asString)}" }.orEmpty()
            }.take(140)
        }

        private fun firstLine(text: String): String =
            text.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty)?.take(140).orEmpty()
    }
}

/**
 * Lightweight live telemetry for a background task's output file, read off the EDT for the Session Context card.
 */
data class BackgroundLiveTelemetry(
    val activity: String?,
    val toolUses: Int?,
    val tokens: Long?,
    val lastActivity: Instant?,
    val recentSteps: List<String>,
    val touchedFiles: List<Path>,
) {
    companion object {
        private const val TAIL_BYTES = 8192L

        /** Reads live telemetry for [task] from its resolved output file, or null when no output file exists. */
        fun read(task: BackgroundTask, session: ClaudeSession? = null): BackgroundLiveTelemetry? {
            val file = resolveBackgroundTaskFile(session, task) ?: return null
            if (!file.exists()) return null
            return if (task.kind == BackgroundTask.Kind.AGENT) {
                val transcript = AgentTranscript.read(file)
                if (!transcript.isJsonl) readPlainTail(file)
                else {
                    val steps = transcript.entries
                        .filter { it is AgentEntry.ToolCall || it is AgentEntry.AssistantText }
                        .takeLast(5)
                        .map { entry ->
                            when (entry) {
                                is AgentEntry.ToolCall -> {
                                    val mark = when {
                                        entry.result == null -> "▶"
                                        entry.isError -> "✗"
                                        else -> "✓"
                                    }
                                    val detail = entry.summary.takeIf(String::isNotEmpty)?.let { " $it" }.orEmpty()
                                    "$mark ${entry.name}$detail"
                                }
                                is AgentEntry.AssistantText -> "💬 ${entry.text.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty).orEmpty().take(120)}"
                                else -> ""
                            }
                        }
                        .filter(String::isNotEmpty)
                    BackgroundLiveTelemetry(
                        activity = transcript.liveActivityLine(),
                        toolUses = transcript.toolUses.takeIf { it > 0 },
                        tokens = transcript.tokens.takeIf { it > 0 },
                        lastActivity = transcript.lastActivity ?: runCatching { file.getLastModifiedTime().toInstant() }.getOrNull(),
                        recentSteps = steps,
                        touchedFiles = transcript.touchedFiles,
                    )
                }
            } else {
                readPlainTail(file)
            }
        }

        private fun readPlainTail(file: Path): BackgroundLiveTelemetry? {
            val size = runCatching { Files.size(file) }.getOrNull() ?: return null
            val mtime = runCatching { file.getLastModifiedTime().toInstant() }.getOrNull()
            val text = runCatching {
                Files.newByteChannel(file).use { ch ->
                    val start = (size - TAIL_BYTES).coerceAtLeast(0L)
                    ch.position(start)
                    val len = (size - start).toInt()
                    val buf = java.nio.ByteBuffer.allocate(len)
                    while (buf.hasRemaining()) {
                        if (ch.read(buf) < 0) break
                    }
                    String(buf.array(), 0, buf.position(), Charsets.UTF_8)
                }
            }.getOrNull() ?: return null
            val lines = AnsiText.strip(text).lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
            val lastLines = lines.takeLast(5)
            return BackgroundLiveTelemetry(
                activity = lastLines.lastOrNull()?.take(140),
                toolUses = null,
                tokens = null,
                lastActivity = mtime,
                recentSteps = lastLines,
                touchedFiles = emptyList(),
            )
        }
    }
}

/** One styled text segment parsed from ANSI SGR escape sequences. */
data class AnsiSpan(
    val text: String,
    val fgColor: Int? = null,
    val bold: Boolean = false,
    val dim: Boolean = false,
)

/** Minimal ANSI escape parser for shell task logs: strips escapes for plain text or splits SGR colors into spans. */
object AnsiText {
    private val ESCAPE = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
    private val SGR = Regex("\u001B\\[([0-9;]*)m")

    /** Removes all CSI ANSI escape sequences from [text]. */
    fun strip(text: String): String = ESCAPE.replace(text, "")

    /** Splits [text] into styled [AnsiSpan]s supporting standard 30-37 and bright 90-97 foreground colors, bold and dim. */
    fun parseSpans(text: String): List<AnsiSpan> {
        val out = ArrayList<AnsiSpan>()
        var fg: Int? = null
        var bold = false
        var dim = false
        var cursor = 0
        for (match in ESCAPE.findAll(text)) {
            if (match.range.first > cursor) {
                out.add(AnsiSpan(text.substring(cursor, match.range.first), fg, bold, dim))
            }
            val sgr = SGR.matchEntire(match.value)
            if (sgr != null) {
                val codes = sgr.groupValues[1].split(';').mapNotNull { it.ifEmpty { "0" }.toIntOrNull() }
                for (code in codes) {
                    when (code) {
                        0 -> { fg = null; bold = false; dim = false }
                        1 -> bold = true
                        2 -> dim = true
                        22 -> { bold = false; dim = false }
                        39 -> fg = null
                        in 30..37, in 90..97 -> fg = code
                    }
                }
            }
            cursor = match.range.last + 1
        }
        if (cursor < text.length) {
            out.add(AnsiSpan(text.substring(cursor), fg, bold, dim))
        }
        return out
    }
}
