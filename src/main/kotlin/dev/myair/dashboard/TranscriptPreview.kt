package dev.myair.dashboard

import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import dev.myair.claude.ClaudeSessionScanner
import java.nio.ByteBuffer
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile

internal const val DEFAULT_TAIL_BYTES = 256L * 1024
internal const val DEFAULT_MAX_CHUNK_BYTES = 2L * 1024 * 1024
private const val NEWLINE = '\n'.code.toByte()
private const val MAX_CHUNK_READ_BYTES = (Int.MAX_VALUE - 8).toLong()

/**
 * Latest human prompt, latest non-synthetic assistant reply, and human prompt count found in the scanned portion
 * of a transcript.
 */
data class TranscriptPreview(val lastPrompt: String?, val lastReply: String?, val promptCount: Int)

/**
 * Truncates [text] to at most [maxChars] characters, replacing the overflow with a trailing ellipsis.
 */
fun truncatePreview(text: String, maxChars: Int): String = when {
    maxChars <= 0 -> ""
    text.length <= maxChars -> text
    else -> text.take(maxChars - 1) + "…"
}

/**
 * Reads a transcript [file] backward from EOF in disjoint chunks starting at [tailBytes].
 *
 * When either [TranscriptPreview.lastPrompt] or [TranscriptPreview.lastReply] is still missing after the tail chunk,
 * earlier chunks up to [maxChunkBytes] (doubling when a single line spans the whole window) are scanned backward
 * until both are found or the start of the file is reached.
 */
fun readTranscriptPreview(
    file: Path,
    tailBytes: Long = DEFAULT_TAIL_BYTES,
    maxChunkBytes: Long = DEFAULT_MAX_CHUNK_BYTES,
): TranscriptPreview {
    require(tailBytes > 0) { "tailBytes must be positive: $tailBytes" }
    require(maxChunkBytes > 0) { "maxChunkBytes must be positive: $maxChunkBytes" }
    if (Thread.currentThread().isInterrupted) throw InterruptedException()
    if (!file.exists() || !file.isRegularFile()) return TranscriptPreview(null, null, 0)

    return try {
        FileChannel.open(file, StandardOpenOption.READ).use { channel ->
            val size = channel.size()
            if (size == 0L) return TranscriptPreview(null, null, 0)

            var cursor = size
            var lastPrompt: String? = null
            var lastReply: String? = null
            var promptCount = 0

            while (cursor > 0L && (lastPrompt == null || lastReply == null)) {
                val initialWindow = if (cursor == size) tailBytes else maxChunkBytes
                val chunk = readAlignedChunk(channel, cursor, initialWindow) ?: break

                val result = scanChunk(
                    text = chunk.text,
                    allowPartialLastLine = chunk.chunkEnd == size && !chunk.endsWithNewline,
                )
                // Keep the newest prompt/reply seen in later chunks when earlier chunks are scanned backward.
                if (lastPrompt == null) lastPrompt = result.lastPrompt
                if (lastReply == null) lastReply = result.lastReply
                promptCount += result.promptCount
                cursor = chunk.nextCursor
            }
            TranscriptPreview(lastPrompt, lastReply, promptCount)
        }
    } catch (e: ClosedByInterruptException) {
        throw InterruptedException(e.message ?: "interrupted while reading $file").apply { initCause(e) }
    }
}

private class AlignedChunk(
    val text: String,
    val nextCursor: Long,
    val chunkEnd: Long,
    val endsWithNewline: Boolean,
)

private class ChunkScanResult(
    val lastPrompt: String?,
    val lastReply: String?,
    val promptCount: Int,
)

private fun readAlignedChunk(channel: FileChannel, cursor: Long, initialWindow: Long): AlignedChunk? {
    var window = initialWindow
    while (true) {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val readLen = minOf(window, cursor, MAX_CHUNK_READ_BYTES).toInt()
        val chunkStart = cursor - readLen
        val bytes = readBytes(channel, chunkStart, readLen)
        if (bytes.isEmpty()) return null

        val chunkEnd = chunkStart + bytes.size
        val endsWithNewline = bytes[bytes.size - 1] == NEWLINE
        if (chunkStart == 0L) {
            return AlignedChunk(
                text = String(bytes, Charsets.UTF_8),
                nextCursor = 0L,
                chunkEnd = chunkEnd,
                endsWithNewline = endsWithNewline,
            )
        }

        // Locate the first raw 0x0A byte before UTF-8 decoding so a split multi-byte sequence at chunkStart is dropped.
        // Require a newline strictly before the last byte so a line spanning across chunkStart expands the window.
        val nl = indexOfNewline(bytes, endExclusive = bytes.size - 1)
        if (nl >= 0) {
            val contentStart = nl + 1
            return AlignedChunk(
                text = String(bytes, contentStart, bytes.size - contentStart, Charsets.UTF_8),
                nextCursor = chunkStart + contentStart,
                chunkEnd = chunkEnd,
                endsWithNewline = endsWithNewline,
            )
        }

        if (window >= cursor || readLen.toLong() == MAX_CHUNK_READ_BYTES) {
            return AlignedChunk(
                text = String(bytes, Charsets.UTF_8),
                nextCursor = chunkStart,
                chunkEnd = chunkEnd,
                endsWithNewline = endsWithNewline,
            )
        }
        window = if (window >= cursor / 2) cursor else window * 2
    }
}

private fun readBytes(channel: FileChannel, offset: Long, length: Int): ByteArray {
    val bytes = ByteArray(length)
    val buffer = ByteBuffer.wrap(bytes)
    var pos = offset
    while (buffer.hasRemaining()) {
        val n = channel.read(buffer, pos)
        if (n < 0) break
        pos += n
    }
    return if (buffer.position() == length) bytes else bytes.copyOf(buffer.position())
}

private fun indexOfNewline(bytes: ByteArray, endExclusive: Int): Int {
    for (i in 0 until endExclusive) {
        if (bytes[i] == NEWLINE) return i
    }
    return -1
}

private fun scanChunk(text: String, allowPartialLastLine: Boolean): ChunkScanResult {
    var lastPrompt: String? = null
    var lastReply: String? = null
    var promptCount = 0

    var pos = 0
    val len = text.length
    while (pos < len) {
        val nl = text.indexOf('\n', pos)
        val lineEnd = if (nl >= 0) nl else len
        val isTrailingUnterminated = allowPartialLastLine && nl < 0
        val raw = text.substring(pos, lineEnd)
        val line = if (raw.endsWith('\r')) raw.substring(0, raw.length - 1) else raw
        pos = if (nl >= 0) nl + 1 else len
        if (line.isBlank()) continue

        val o = parseLine(line, isTrailingUnterminated) ?: continue
        if (o.bool("isSidechain") == true || o.bool("isMeta") == true) continue

        when (o.str("type")) {
            "user" -> {
                val prompt = userPromptText(o)
                if (prompt != null) {
                    lastPrompt = prompt
                    promptCount++
                }
            }
            "assistant" -> {
                val reply = assistantReplyText(o)
                if (reply != null) {
                    lastReply = reply
                }
            }
        }
    }
    return ChunkScanResult(lastPrompt, lastReply, promptCount)
}

private fun parseLine(line: String, tolerateIncomplete: Boolean): JsonObject? {
    val parsed = try {
        JsonParser.parseString(line)
    } catch (e: JsonParseException) {
        if (tolerateIncomplete) return null
        throw e
    }
    if (!parsed.isJsonObject) {
        if (tolerateIncomplete) return null
        throw IllegalStateException("Expected JSON object in transcript line: ${line.take(200)}")
    }
    return parsed.asJsonObject
}

private fun userPromptText(o: JsonObject): String? {
    val message = o["message"]?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
    val content = message["content"] ?: return null
    if (!content.isJsonPrimitive && !content.isJsonArray) return null
    return ClaudeSessionScanner.promptText(o)
}

private fun assistantReplyText(o: JsonObject): String? {
    val message = o["message"]?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
    if (message.str("model") == "<synthetic>") return null
    val content = message["content"] ?: return null
    val raw = when {
        content.isJsonPrimitive && content.asJsonPrimitive.isString -> content.asString
        content.isJsonArray -> content.asJsonArray
            .mapNotNull { it.takeIf { el -> el.isJsonObject }?.asJsonObject }
            .filter { it.str("type") == "text" }
            .mapNotNull { it.str("text") }
            .joinToString("\n")
        else -> return null
    }
    return raw.trim().takeIf { it.isNotEmpty() }
}

private fun JsonObject.str(key: String): String? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

private fun JsonObject.bool(key: String): Boolean? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
