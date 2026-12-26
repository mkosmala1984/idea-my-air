package dev.myair.sessionview

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.myair.claude.ClaudeSessionScanner
import java.io.IOException
import java.nio.file.Path
import java.util.Base64
import javax.imageio.ImageIO

/** Which image of a session, for finding it again: a thread holds no pixels. It is the one at [index] of [count] in its place. */
sealed interface SessionImage {
    val index: Int
    val count: Int
}

/** An image in the result of the call [tool]. */
data class ToolImage(val tool: String, override val index: Int, override val count: Int) : SessionImage

/**
 * Image [index] of the [count] in the message with the uuid [message].
 * [number] is the one in claude's mark `[Image #3]` in the text, null when it is not certain that the mark means this image.
 */
data class PromptImage(val message: String, override val index: Int, override val count: Int, val number: Int?) : SessionImage

/** An image that cannot be shown; the message is for the user. */
class NoImage(message: String) : Exception(message)

/** [bytes] of one of the types claude takes; [extension] is that of the type they are, whatever was said of them. */
class OpenedImage(val bytes: ByteArray, val extension: String)

/** More than claude takes in one image. */
private const val MAX_OPENED_BYTES = 10_000_000

/** The API takes 8000 pixels a side; a small file may claim any number, and the viewer would make room for them. */
private const val MAX_OPENED_SIDE = 10_000

private const val GONE = "The transcript of this session does not hold the image, or no longer does."

/**
 * The images in [content] of message [message]. [line] is the transcript's line or attachment they are from: its
 * `imagePasteIds` are the numbers of the images in their order, while the marks in the text may stand in another one.
 */
internal fun promptImages(content: JsonElement, message: String, line: JsonObject? = null): List<PromptImage> {
    val count = UserText.imageCount(content)
    // Only claude's own message field writes marks. One in a message that came another way was typed by hand.
    val numbers = line?.takeIf { it.string("promptSource") != "sdk" }?.get("imagePasteIds")?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asInt }
    return List(count) { PromptImage(message, it, count, numbers?.takeIf { all -> all.size == count && all.distinct().size == count }?.get(it)) }
}

/** What the page gets of [images]: the number of each, or null; one that two images have names neither. */
internal fun imageNumbers(images: List<PromptImage>): List<Int?> = images.map { image -> image.number?.takeIf { number -> images.count { it.number == number } == 1 } }

/** [image] as one of [transcripts] holds it. Reads whole files, so never on the EDT; throws [NoImage]. */
fun readImage(transcripts: List<Path>, image: SessionImage): OpenedImage {
    val holder = when (image) {
        is PromptImage -> image.message
        is ToolImage -> image.tool
    }
    var source: JsonObject? = null
    for (file in transcripts) {
        try {
            ClaudeSessionScanner.forEachCompleteLine(file, 0) { text ->
                if (source == null && holder in text && "\"image\"" in text) source = imageSource(text, image)
            }
        } catch (e: IOException) {
            throw NoImage("The transcript of this session cannot be read: ${e.message}")
        }
        if (source != null) break
    }
    val data = (source ?: throw NoImage(GONE)).string("data") ?: throw NoImage("The transcript holds no data of the image.")
    if (data.length / 4L * 3 > MAX_OPENED_BYTES) throw tooLarge()
    val bytes = try {
        Base64.getDecoder().decode(data)
    } catch (_: IllegalArgumentException) {
        throw NoImage("The image is damaged in the transcript of this session.")
    }
    return checkedImage(bytes)
}

/** The `source` of [image] when [text] is the line that holds it. */
private fun imageSource(text: String, image: SessionImage): JsonObject? {
    val line = try {
        JsonParser.parseString(text) as? JsonObject
    } catch (_: RuntimeException) {
        // SessionThread has reported the damaged line.
        null
    } ?: return null
    val content = when (image) {
        is PromptImage -> messageContent(line, image.message)
        is ToolImage -> line.obj("message")?.objects("content")?.firstOrNull { it.string("tool_use_id") == image.tool }?.objects("content")
    } ?: return null
    val images = content.filter { it.string("type") == "image" }
    // Of messages claude joined into one line it is not known which image was whose.
    return if (images.size == image.count) images[image.index].obj("source") else null
}

/** The blocks of the message with the uuid [message] when [line] is its line or its attachment. */
private fun messageContent(line: JsonObject, message: String): List<JsonObject>? {
    val command = line.obj("attachment")
    if (line.string("uuid") != message && command?.string("source_uuid") != message) return null
    return if (command != null) command.objects("prompt") else line.obj("message")?.objects("content")
}

/** [bytes] when they are an image of a type and size that may be opened; throws [NoImage]. */
fun checkedImage(bytes: ByteArray): OpenedImage {
    if (bytes.size > MAX_OPENED_BYTES) throw tooLarge()
    val extension = extensionOf(bytes) ?: throw NoImage("The image is damaged, or of a type that My Air does not open.")
    val (width, height) = sizeOf(bytes) ?: throw NoImage("The image is damaged.")
    if (maxOf(width, height) > MAX_OPENED_SIDE) throw NoImage("The image is too large to open: $width × $height pixels.")
    return OpenedImage(bytes, extension)
}

private fun tooLarge() = NoImage("The image is too large to open: more than ${MAX_OPENED_BYTES / 1_000_000} MB.")

private fun extensionOf(bytes: ByteArray): String? {
    val head = String(bytes, 0, minOf(bytes.size, 12), Charsets.ISO_8859_1)
    return when {
        head.startsWith("\u0089PNG\r\n\u001A\n") -> "png"
        head.startsWith("\u00FF\u00D8\u00FF") -> "jpg"
        head.startsWith("GIF87a") || head.startsWith("GIF89a") -> "gif"
        head.startsWith("RIFF") && head.endsWith("WEBP") -> "webp"
        else -> null
    }
}

/** From the head alone, no pixels are read. */
private fun sizeOf(bytes: ByteArray): Pair<Int, Int>? = ImageIO.createImageInputStream(bytes.inputStream()).use { input ->
    val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
    try {
        reader.input = input
        reader.getWidth(0) to reader.getHeight(0)
    } catch (_: IOException) {
        null
    } finally {
        reader.dispose()
    }
}
