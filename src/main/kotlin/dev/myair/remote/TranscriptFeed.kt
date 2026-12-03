package dev.myair.remote

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.myair.claude.ClaudeSessionScanner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists

/** One tool call inside an assistant turn, summarized for mobile/tablet display. */
data class FeedToolCall(
    val id: String,
    val name: String,
    val summary: String? = null,
    val isError: Boolean = false,
)

/**
 * One conversation turn in a session's transcript: optional human [prompt], assistant Markdown [blocks],
 * and summarized [tools] invoked during the turn.
 */
data class FeedTurn(
    val index: Int,
    val prompt: String?,
    val promptTimestamp: String?,
    val timestamp: String?,
    val blocks: List<String>,
    val tools: List<FeedToolCall>,
)

/**
 * Incremental conversation feed read from a session's `.jsonl` transcript up to byte [offset].
 * When the user has sent a prompt and no assistant message has followed yet, [pendingPrompt] holds it.
 */
data class TranscriptFeed(
    val file: Path?,
    val offset: Long,
    val turns: List<FeedTurn>,
    val pendingPrompt: String? = null,
    val pendingPromptTimestamp: String? = null,
    internal val awaitingNewTurn: Boolean = true,
) {
    companion object {
        val EMPTY = TranscriptFeed(null, 0L, emptyList())

        private const val USER = "\"type\":\"user\""
        private const val ASSISTANT = "\"type\":\"assistant\""
        private const val SYNTHETIC = "<synthetic>"
        private const val MAX_SUMMARY_CHARS = 160

        /** Reads [file] incrementally from [previous] when it is the same file and has not shrunk. */
        fun read(file: Path, previous: TranscriptFeed = EMPTY): TranscriptFeed {
            if (!file.exists()) return EMPTY
            val size = Files.size(file)
            if (previous.file == file && size == previous.offset) return previous
            val base = if (previous.file == file && size > previous.offset) previous else EMPTY

            val turns = base.turns.toMutableList()
            var pendingPrompt = base.pendingPrompt
            var pendingPromptTimestamp = base.pendingPromptTimestamp
            var awaitingNewTurn = base.awaitingNewTurn

            val end = ClaudeSessionScanner.forEachCompleteLine(file, base.offset) { line ->
                if (USER !in line && ASSISTANT !in line) return@forEachCompleteLine
                val o = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() ?: return@forEachCompleteLine
                if (o["isSidechain"]?.asBoolean == true || o["isMeta"]?.asBoolean == true) return@forEachCompleteLine
                val ts = o["timestamp"]?.asString
                when (o["type"]?.asString) {
                    "user" -> {
                        val errorIds = toolResultErrorIds(o)
                        if (errorIds.isNotEmpty() && turns.isNotEmpty()) {
                            markToolErrors(turns, errorIds)
                        }
                        val prompt = ClaudeSessionScanner.promptText(o) ?: return@forEachCompleteLine
                        pendingPrompt = prompt
                        pendingPromptTimestamp = ts
                        awaitingNewTurn = true
                    }
                    "assistant" -> {
                        val message = o.getAsJsonObject("message") ?: return@forEachCompleteLine
                        if (message["model"]?.asString == SYNTHETIC) return@forEachCompleteLine
                        val content = message["content"]?.takeIf { it.isJsonArray }?.asJsonArray ?: return@forEachCompleteLine
                        val texts = mutableListOf<String>()
                        val tools = mutableListOf<FeedToolCall>()
                        for (el in content) {
                            if (!el.isJsonObject) continue
                            val block = el.asJsonObject
                            when (block["type"]?.asString) {
                                "text" -> {
                                    val t = block["text"]?.asString?.trim()
                                    if (!t.isNullOrEmpty()) texts.add(t)
                                }
                                "tool_use" -> {
                                    val id = block["id"]?.asString ?: continue
                                    val name = block["name"]?.asString ?: continue
                                    val summary = summarizeToolInput(block["input"])
                                    tools.add(FeedToolCall(id = id, name = name, summary = summary))
                                }
                            }
                        }
                        if (texts.isEmpty() && tools.isEmpty()) return@forEachCompleteLine
                        if (awaitingNewTurn || turns.isEmpty()) {
                            turns.add(
                                FeedTurn(
                                    index = turns.size + 1,
                                    prompt = pendingPrompt,
                                    promptTimestamp = pendingPromptTimestamp,
                                    timestamp = ts,
                                    blocks = texts,
                                    tools = tools,
                                ),
                            )
                            pendingPrompt = null
                            pendingPromptTimestamp = null
                            awaitingNewTurn = false
                        } else {
                            val last = turns.last()
                            val existingIds = last.tools.mapTo(HashSet()) { it.id }
                            val mergedTools = last.tools + tools.filter { it.id !in existingIds }
                            turns[turns.lastIndex] = last.copy(
                                timestamp = ts ?: last.timestamp,
                                blocks = last.blocks + texts,
                                tools = mergedTools,
                            )
                        }
                    }
                }
            }
            return TranscriptFeed(file, end, turns, pendingPrompt, pendingPromptTimestamp, awaitingNewTurn)
        }

        private fun toolResultErrorIds(o: JsonObject): Set<String> {
            val content = o.getAsJsonObject("message")?.get("content") ?: return emptySet()
            if (!content.isJsonArray) return emptySet()
            val ids = HashSet<String>()
            for (el in content.asJsonArray) {
                if (!el.isJsonObject) continue
                val block = el.asJsonObject
                if (block["type"]?.asString == "tool_result" && block["is_error"]?.asBoolean == true) {
                    block["tool_use_id"]?.asString?.let(ids::add)
                }
            }
            return ids
        }

        private fun markToolErrors(turns: MutableList<FeedTurn>, errorIds: Set<String>) {
            for (i in turns.indices.reversed()) {
                val turn = turns[i]
                if (turn.tools.any { it.id in errorIds }) {
                    turns[i] = turn.copy(
                        tools = turn.tools.map { if (it.id in errorIds) it.copy(isError = true) else it },
                    )
                    return
                }
            }
        }

        private val SUMMARY_KEYS = listOf(
            "command",
            "file_path",
            "path",
            "pattern",
            "query",
            "description",
            "url",
            "goal",
            "prompt",
            "skill",
        )

        internal fun summarizeToolInput(input: JsonElement?): String? {
            if (input == null || !input.isJsonObject) return null
            val obj = input.asJsonObject
            for (key in SUMMARY_KEYS) {
                val el = obj[key] ?: continue
                if (el.isJsonPrimitive && el.asJsonPrimitive.isString) {
                    val value = el.asString.trim().replace(Regex("\\s+"), " ")
                    if (value.isNotEmpty()) {
                        return if (value.length > MAX_SUMMARY_CHARS) value.take(MAX_SUMMARY_CHARS - 1) + "…" else value
                    }
                }
            }
            return null
        }
    }
}
