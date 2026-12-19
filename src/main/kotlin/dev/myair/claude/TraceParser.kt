package dev.myair.claude

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.exists

/** Normalized kind of a transcript trace event. */
enum class TraceEventKind { USER, ASSISTANT, TOOL }

/**
 * One normalized, noise-filtered event from a Claude Code JSONL transcript. [index] is 0-based and stable for a given
 * transcript prefix; [text] is the canonical text used for quote verification and display.
 */
data class TraceEvent(
    val index: Int,
    val kind: TraceEventKind,
    val text: String,
    val timestamp: Instant? = null,
    val tool: String? = null,
    val verb: String? = null,
    val detail: String? = null,
    val thinking: Boolean = false,
)

/** One conversational turn grouped from [TraceEvent]s: a user prompt, intermediate thinking/tool work, and assistant replies. */
data class TraceTurn(
    val turnIndex: Int,
    val userEvent: TraceEvent?,
    val workEvents: List<TraceEvent>,
    val assistantEvents: List<TraceEvent>,
) {
    val allEvents: List<TraceEvent> get() = listOfNotNull(userEvent) + workEvents + assistantEvents
}

private const val SYNTHETIC_MODEL = "<synthetic>"
private val NOISE_PREFIXES = listOf(
    "<system-reminder>",
    "<local-command-caveat>",
    "[SYSTEM NOTIFICATION",
    "[Request interrupted",
    "This session is being continued",
    "<task-notification>",
    "<local-command-stdout>",
)
private val GIT_COMMIT_OUTPUT = Regex("""^\[[^\]]+\s+([0-9a-f]{7,40})\]""", RegexOption.MULTILINE)

/** Collapses runs of whitespace into single spaces and trims; used for resilient quote verification. */
fun normalizeTraceWhitespace(text: String): String = text.trim().replace(Regex("""\s+"""), " ")

/** Whether [haystack] contains [quote] after normalizing whitespace on both sides. */
fun textIncludesQuote(haystack: String, quote: String): Boolean {
    val needle = normalizeTraceWhitespace(quote)
    if (needle.isEmpty()) return false
    return normalizeTraceWhitespace(haystack).contains(needle)
}

/**
 * Parses a Claude Code JSONL transcript [file] into normalized, noise-filtered [TraceEvent]s. Tolerates partial
 * trailing lines in live transcripts via [ClaudeSessionScanner.forEachCompleteLine].
 */
fun parseTraceTranscript(file: Path): List<TraceEvent> {
    if (!file.exists()) return emptyList()
    val events = ArrayList<TraceEvent>()
    ClaudeSessionScanner.forEachCompleteLine(file, 0L) { line ->
        if ("\"type\":\"user\"" !in line && "\"type\":\"assistant\"" !in line) return@forEachCompleteLine
        val o = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() ?: return@forEachCompleteLine
        if (o["isSidechain"]?.asBoolean == true || o["isMeta"]?.asBoolean == true) return@forEachCompleteLine
        val ts = o["timestamp"]?.asString?.let { runCatching { Instant.parse(it) }.getOrNull() }
        when (o["type"]?.asString) {
            "user" -> {
                val prompt = ClaudeSessionScanner.promptText(o)?.trim() ?: return@forEachCompleteLine
                if (prompt.isEmpty() || NOISE_PREFIXES.any { prompt.startsWith(it) }) return@forEachCompleteLine
                events += TraceEvent(events.size, TraceEventKind.USER, prompt, ts)
            }
            "assistant" -> {
                val message = o.getAsJsonObject("message") ?: return@forEachCompleteLine
                if (message["model"]?.asString == SYNTHETIC_MODEL) return@forEachCompleteLine
                val content = message["content"]?.takeIf { it.isJsonArray }?.asJsonArray ?: return@forEachCompleteLine
                for (item in content) {
                    val block = item.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    when (block["type"]?.asString) {
                        "text" -> {
                            val text = block["text"]?.asString?.trim() ?: continue
                            if (text.isEmpty() || NOISE_PREFIXES.any { text.startsWith(it) }) continue
                            events += TraceEvent(events.size, TraceEventKind.ASSISTANT, text, ts)
                        }
                        "thinking" -> {
                            val text = block["thinking"]?.asString?.trim() ?: continue
                            if (text.isEmpty()) continue
                            events += TraceEvent(events.size, TraceEventKind.ASSISTANT, text.take(2000), ts, thinking = true)
                        }
                        "tool_use" -> {
                            val name = block["name"]?.asString ?: continue
                            val input = block["input"]?.takeIf { it.isJsonObject }?.asJsonObject
                            val verb = normalizeToolVerb(name)
                            val detail = summarizeToolInput(name, input)
                            val canonical = if (detail.isNotEmpty()) "$verb $detail" else verb
                            events += TraceEvent(events.size, TraceEventKind.TOOL, canonical, ts, tool = name, verb = verb, detail = detail)
                        }
                    }
                }
            }
        }
    }
    return events
}

/** Groups flat [events] into 1-based [TraceTurn]s (one per user prompt, with work events and assistant text separated). */
fun groupTraceTurns(events: List<TraceEvent>): List<TraceTurn> {
    if (events.isEmpty()) return emptyList()
    val turns = ArrayList<TraceTurn>()
    var currentUser: TraceEvent? = null
    var work = ArrayList<TraceEvent>()
    var replies = ArrayList<TraceEvent>()

    fun flush() {
        if (currentUser != null || work.isNotEmpty() || replies.isNotEmpty()) {
            turns += TraceTurn(turns.size + 1, currentUser, work, replies)
            currentUser = null
            work = ArrayList()
            replies = ArrayList()
        }
    }

    for (e in events) {
        when {
            e.kind == TraceEventKind.USER -> {
                flush()
                currentUser = e
            }
            e.kind == TraceEventKind.TOOL || e.thinking -> work += e
            else -> replies += e
        }
    }
    flush()
    return turns
}

/** Finds the [TraceTurn] containing event [eventIndex], or null when absent. */
fun findTurnForEvent(turns: List<TraceTurn>, eventIndex: Int): TraceTurn? =
    turns.firstOrNull { t -> t.allEvents.any { it.index == eventIndex } }

/**
 * Extracts commit SHAs created by `git commit` inside [file] from Bash `tool_result` outputs (standard git format
 * `[branch <sha>] subject`). Purely local: works retroactively on historical transcripts with zero git hooks.
 */
fun extractCommitsFromTranscript(file: Path): Set<String> {
    if (!file.exists()) return emptySet()
    val shas = LinkedHashSet<String>()
    ClaudeSessionScanner.forEachCompleteLine(file, 0L) { line ->
        if ("tool_result" !in line || "[" !in line) return@forEachCompleteLine
        val o = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() ?: return@forEachCompleteLine
        val content = o.getAsJsonObject("message")?.get("content")?.takeIf { it.isJsonArray }?.asJsonArray ?: return@forEachCompleteLine
        for (item in content) {
            val block = item.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            if (block["type"]?.asString != "tool_result") continue
            val text = toolResultText(block["content"]) ?: continue
            for (m in GIT_COMMIT_OUTPUT.findAll(text)) {
                shas += m.groupValues[1].lowercase()
            }
        }
    }
    return shas
}

private fun toolResultText(content: JsonElement?): String? = when {
    content == null || content.isJsonNull -> null
    content.isJsonPrimitive && content.asJsonPrimitive.isString -> content.asString
    content.isJsonArray -> content.asJsonArray.mapNotNull { el ->
        el.takeIf { it.isJsonObject }?.asJsonObject?.get("text")?.takeIf { it.isJsonPrimitive }?.asString
    }.joinToString("\n").ifEmpty { null }
    else -> null
}

private fun normalizeToolVerb(tool: String): String = when (tool) {
    "Bash" -> "Ran"
    "Edit", "MultiEdit", "NotebookEdit" -> "Edited"
    "Write" -> "Wrote"
    "Read" -> "Read"
    "Grep", "Glob" -> "Searched"
    "WebSearch" -> "Searched web"
    "WebFetch" -> "Fetched"
    "Agent", "Task" -> "Ran agent"
    else -> "Called $tool"
}

private fun summarizeToolInput(tool: String, input: JsonObject?): String {
    if (input == null) return ""
    val raw = when (tool) {
        "Bash" -> input["description"]?.asString ?: input["command"]?.asString
        "Read", "Edit", "MultiEdit", "Write" -> input["file_path"]?.asString
        "Grep", "Glob" -> input["pattern"]?.asString
        "WebSearch" -> input["query"]?.asString
        "WebFetch" -> input["url"]?.asString
        else -> input["path"]?.asString ?: input["folder"]?.asString ?: input["title"]?.asString ?: input["query"]?.asString
    } ?: ""
    return raw.replace(Regex("""\s+"""), " ").trim().take(140)
}
