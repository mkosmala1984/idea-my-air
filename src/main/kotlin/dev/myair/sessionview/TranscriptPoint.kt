package dev.myair.sessionview

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.myair.claude.ClaudeSessionScanner
import dev.myair.store.OnProblem
import java.nio.file.Path
import java.util.Base64

/**
 * The place of a turn's message in a transcript. [target]: the uuid claude knows the message by. [before]: the last line of
 * the conversation before it, null for its first message. [after]: the last line of its answer, null while there is none.
 * [images] are those of the message. [tokensBefore] and [tokensAfter]: what claude had read and written at either line, null when no reply tells.
 */
class TranscriptPoint(
    val target: String, val before: String?, val after: String?, val images: List<ImageAttachment>, val tokensBefore: Long?, val tokensAfter: Long?,
)

/**
 * Finds the message that began with [messages] ([SessionThread.messagesOf]) in [file]; [next] is the turn after it, null for
 * the last one. Reads the whole file, so never on the EDT. Null when the file does not have the message (yet).
 */
fun transcriptPoint(file: Path, messages: List<String>, next: String?, onProblem: OnProblem): TranscriptPoint? {
    val index = LinkedHashMap<String, Link>()
    val images = ArrayList<ImageAttachment>()
    var message: Link? = null
    var targetName = ""
    var following: Link? = null
    var previous: Link? = null
    ClaudeSessionScanner.forEachCompleteLine(file, 0) { text ->
        if ("\"parentUuid\"" !in text) return@forEachCompleteLine
        // One damaged line is left out by the thread as well.
        val line = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return@forEachCompleteLine
        val uuid = line.string("uuid") ?: return@forEachCompleteLine
        if (line.flag("isSidechain")) return@forEachCompleteLine
        val link = index.getOrPut(uuid) {
            // A compaction may name a line written after it as the one before, when part of the talk was kept.
            val boundary = line.string("subtype") == "compact_boundary"
            val parent = line.string("parentUuid")?.let(index::get)
                ?: if (boundary) line.string("logicalParentUuid")?.let(index::get) ?: previous else null
            Link(uuid, parent, opensTurn(line), boundary, contextAfter(line))
        }
        previous = link
        val names = namesOf(line, uuid)
        if (messages.any { it in names }) {
            // Messages read one after another in the middle of a turn have a line each: the first is where they begin.
            if (message == null) {
                message = link
                // claude knows a message it read in the middle of a turn by the id it was sent with.
                targetName = line.obj("attachment")?.string("source_uuid") ?: uuid
            }
            if (message === link || link.uuid != message.uuid) images += imagesOf(line)
        }
        if (next != null && following == null && next in names) following = link
    }
    val target = message ?: return null
    // A turn nobody prompted has the id of its answer; it begins with the line that woke claude.
    val end = when (next) {
        null -> rewoundLines(file, onProblem).let { gone -> index.values.lastOrNull { it.uuid !in gone && target in it.back } }
        else -> following?.let { found -> (found.back.firstOrNull { it.opens } ?: found).parent }
    }
    fun tokens(from: Link?) = from?.back?.takeWhile { !it.boundary }?.firstNotNullOfOrNull { it.context }
    // What stands before the first message, as of a hook, is no conversation.
    val before = target.parent?.takeIf { it.back.any(Link::opens) }
    // What was only sent has no answer to keep.
    val after = end?.takeIf { it !== target && it !== before }
    return TranscriptPoint(targetName, before?.uuid, after?.uuid, images, tokens(before), after?.let(::tokens))
}

private class Link(val uuid: String, val parent: Link?, val opens: Boolean, val boundary: Boolean, val context: Long?) {
    /** This line and those before it, the nearest first. */
    val back: Sequence<Link> get() = generateSequence(this) { it.parent }
}

/** The ids a turn may have by [line]: that of its message, or of the answer it begins with. */
private fun namesOf(line: JsonObject, uuid: String): List<String> = when (line.string("type")) {
    "user" -> line["mergedSendUuids"]?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString }.orEmpty() + uuid
    "attachment" -> listOfNotNull(line.obj("attachment")?.takeIf { it.string("type") == "queued_command" }?.string("source_uuid"), uuid)
    "assistant" -> listOfNotNull(line.obj("message")?.string("id"))
    else -> listOf(uuid)
}

private fun imagesOf(line: JsonObject): List<ImageAttachment> {
    val blocks = line.obj("message")?.objects("content") ?: line.obj("attachment")?.objects("prompt").orEmpty()
    return blocks.filter { it.string("type") == "image" }.map { block ->
        val source = checkNotNull(block.obj("source")) { "an image without a source in line ${line.string("uuid")}" }
        check(source.string("type") == "base64") { "an image that is no base64 in line ${line.string("uuid")}" }
        ImageAttachment(source.required("media_type"), Base64.getDecoder().decode(source.required("data")))
    }
}

/** The tokens of the conversation up to and with a reply. */
private fun contextAfter(line: JsonObject): Long? {
    if (line.string("type") != "assistant") return null
    val usage = line.obj("message")?.obj("usage") ?: return null
    return listOf("input_tokens", "cache_creation_input_tokens", "cache_read_input_tokens", "output_tokens").sumOf { usage[it]?.takeUnless { v -> v.isJsonNull }?.asLong ?: 0L }.takeIf { it > 0 }
}
