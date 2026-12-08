package dev.myair.claude

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.exists

/** One non-blank text piece written by the assistant at [timestamp]. */
data class ReplyChunk(val text: String, val timestamp: Instant?)

/**
 * One assistant turn in a session's transcript: all non-blank text blocks the model wrote between one human prompt
 * ([prompt], null before the first prompt) and the next. [index] is 1-based and stays stable as the turn receives more
 * blocks after tool calls. [chunks] preserves each block's individual timestamp.
 */
data class ReplyTurn @JvmOverloads constructor(
    val index: Int,
    val prompt: String?,
    val timestamp: Instant?,
    val blocks: List<String>,
    val chunks: List<ReplyChunk> = blocks.map { ReplyChunk(it, timestamp) },
) {
    /** The full Markdown reply of this turn. */
    val text: String get() = blocks.joinToString("\n\n")

    /** The first non-blank line of the reply, for the collapsed row. */
    val preview: String get() = blocks.asSequence()
        .flatMap { it.lineSequence() }
        .map { it.trim() }
        .firstOrNull { it.isNotEmpty() }
        .orEmpty()

    /** Case-insensitive match: every word of [query] must occur in [text] or [prompt]. */
    fun matches(query: String): Boolean {
        val words = queryWords(query)
        if (words.isEmpty()) return true
        return words.all { word -> text.contains(word, ignoreCase = true) || prompt?.contains(word, ignoreCase = true) == true }
    }
}

/**
 * Assistant turns read from [file] up to byte [offset]. Transcripts are append-only, so [read] parses only newly
 * appended complete lines when [file] grows and resets when [file] changes or shrinks.
 */
data class TranscriptReplies(
    val file: Path?,
    val offset: Long,
    val turns: List<ReplyTurn>,
    internal val pendingPrompt: String? = null,
    internal val awaitingNewTurn: Boolean = true,
) {
    companion object {
        val EMPTY = TranscriptReplies(null, 0L, emptyList())

        private const val USER = "\"type\":\"user\""
        private const val ASSISTANT = "\"type\":\"assistant\""
        private const val SYNTHETIC = "<synthetic>"

        /** Reads [file] incrementally from [previous] when it is the same file and has not shrunk. */
        fun read(file: Path, previous: TranscriptReplies = EMPTY): TranscriptReplies {
            if (!file.exists()) return EMPTY
            val size = Files.size(file)
            if (previous.file == file && size == previous.offset) return previous
            val base = if (previous.file == file && size > previous.offset) previous else EMPTY
            val turns = base.turns.toMutableList()
            var pendingPrompt = base.pendingPrompt
            var awaitingNewTurn = base.awaitingNewTurn

            val end = ClaudeSessionScanner.forEachCompleteLine(file, base.offset) { line ->
                if (USER !in line && ASSISTANT !in line) return@forEachCompleteLine
                val o = JsonParser.parseString(line).asJsonObject
                if (o["isSidechain"]?.asBoolean == true || o["isMeta"]?.asBoolean == true) return@forEachCompleteLine
                when (o["type"]?.asString) {
                    "user" -> {
                        val prompt = ClaudeSessionScanner.promptText(o) ?: return@forEachCompleteLine
                        pendingPrompt = prompt
                        awaitingNewTurn = true
                    }
                    "assistant" -> {
                        val texts = assistantTexts(o)
                        if (texts.isEmpty()) return@forEachCompleteLine
                        val timestamp = o["timestamp"]?.asString?.let(Instant::parse)
                        val newChunks = texts.map { ReplyChunk(it, timestamp) }
                        if (awaitingNewTurn || turns.isEmpty()) {
                            turns.add(ReplyTurn(turns.size + 1, pendingPrompt, timestamp, texts, newChunks))
                            pendingPrompt = null
                            awaitingNewTurn = false
                        } else {
                            val last = turns.last()
                            turns[turns.lastIndex] = last.copy(
                                timestamp = timestamp ?: last.timestamp,
                                blocks = last.blocks + texts,
                                chunks = last.chunks + newChunks,
                            )
                        }
                    }
                }
            }
            return TranscriptReplies(file, end, turns, pendingPrompt, awaitingNewTurn)
        }

        private fun assistantTexts(o: JsonObject): List<String> {
            val message = o.getAsJsonObject("message") ?: return emptyList()
            if (message["model"]?.asString == SYNTHETIC) return emptyList()
            val content = message["content"] ?: return emptyList()
            if (!content.isJsonArray) return emptyList()
            return content.asJsonArray
                .map { it.asJsonObject }
                .filter { it["type"]?.asString == "text" }
                .mapNotNull { it["text"]?.asString?.trim()?.takeIf(String::isNotEmpty) }
        }
    }
}
