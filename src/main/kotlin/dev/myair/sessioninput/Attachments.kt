package dev.myair.sessioninput

import dev.myair.sessionview.ImageAttachment
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.math.max

/** The longest side of an image sent as it is; the API refuses a longer one in a conversation with many images. */
const val MAX_SIDE = 2000

/** The API takes 5 MB an image in base64, which is a third longer than the bytes. */
const val MAX_IMAGE_BYTES = 3_700_000

private val MEDIA_TYPES = mapOf("png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "gif" to "image/gif", "webp" to "image/webp")

/** The type of the image a file named [name] holds, null when it is none claude takes. */
fun imageType(name: String): String? = MEDIA_TYPES[name.substringAfterLast('.', "").lowercase()]

/** An image to send with the message; [pixels] draw its thumbnail. */
class AttachedImage(val name: String, val pixels: BufferedImage, val image: ImageAttachment)

/** The image file [name] holding [bytes], made smaller when claude would refuse it. Slow for a large one. */
fun attachFile(name: String, bytes: ByteArray): AttachedImage {
    val type = requireNotNull(imageType(name)) { "$name is no image claude takes" }
    val pixels = requireNotNull(ImageIO.read(bytes.inputStream())) { "$name cannot be read as an image" }
    val fits = max(pixels.width, pixels.height) <= MAX_SIDE && bytes.size <= MAX_IMAGE_BYTES
    return AttachedImage(name, pixels, if (fits) ImageAttachment(type, bytes) else encoded(pixels))
}

/** An image from the clipboard. */
fun attachPixels(pixels: BufferedImage) = AttachedImage("Pasted image", pixels, encoded(pixels))

private fun encoded(pixels: BufferedImage): ImageAttachment {
    val scale = MAX_SIDE.toDouble() / max(pixels.width, pixels.height)
    val fitting = if (scale >= 1) pixels else scaled(pixels, scale)
    val png = write(fitting, "png")
    if (png.size <= MAX_IMAGE_BYTES) return ImageAttachment("image/png", png)
    val jpeg = write(opaque(fitting), "jpg")
    check(jpeg.size <= MAX_IMAGE_BYTES) { "the image is ${jpeg.size} bytes even as a JPEG" }
    return ImageAttachment("image/jpeg", jpeg)
}

/** [pixels] at [scale], never less than a pixel wide or high. */
fun scaled(pixels: BufferedImage, scale: Double): BufferedImage {
    val result = BufferedImage(max(1, (pixels.width * scale).toInt()), max(1, (pixels.height * scale).toInt()), BufferedImage.TYPE_INT_ARGB)
    result.createGraphics().apply {
        setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        drawImage(pixels, 0, 0, result.width, result.height, null)
        dispose()
    }
    return result
}

/** JPEG has no transparency. */
private fun opaque(pixels: BufferedImage) = BufferedImage(pixels.width, pixels.height, BufferedImage.TYPE_INT_RGB).also { copy ->
    copy.createGraphics().apply { drawImage(pixels, 0, 0, java.awt.Color.WHITE, null); dispose() }
}

private fun write(pixels: BufferedImage, format: String) =
    ByteArrayOutputStream().also { check(ImageIO.write(pixels, format, it)) { "no $format writer" } }.toByteArray()

/** An image that was attached before. */
fun attached(name: String, image: ImageAttachment) =
    AttachedImage(name, checkNotNull(ImageIO.read(image.bytes.inputStream())) { "$name cannot be read again" }, image)
