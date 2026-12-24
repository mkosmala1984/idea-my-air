package dev.myair.sessioninput

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Random
import javax.imageio.ImageIO
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AttachmentsTest {
    private fun png(image: BufferedImage) = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()

    @Test fun `a file claude takes goes as it is`() {
        val bytes = png(BufferedImage(30, 20, BufferedImage.TYPE_INT_RGB))
        val attached = attachFile("a.PNG", bytes)
        assertEquals("image/png", attached.image.mediaType)
        assertContentEquals(bytes, attached.image.bytes)
        assertNull(imageType("notes.txt"))
    }

    @Test fun `one too large for claude is made smaller`() {
        val attached = attachFile("a.png", png(BufferedImage(4000, 10, BufferedImage.TYPE_INT_RGB)))
        val sent = ImageIO.read(attached.image.bytes.inputStream())
        assertEquals(MAX_SIDE to 5, sent.width to sent.height)
    }

    @Test fun `noise too heavy as a PNG goes as a JPEG`() {
        val random = Random(1)
        val noise = BufferedImage(1500, 1500, BufferedImage.TYPE_INT_ARGB)
        for (x in 0 until 1500) for (y in 0 until 1500) noise.setRGB(x, y, random.nextInt() or (0xFF shl 24))
        val image = attachPixels(noise).image
        assertEquals("image/jpeg", image.mediaType)
        assertTrue(image.bytes.size <= MAX_IMAGE_BYTES)
    }

    @Test fun `a file that only looks like an image is refused`() {
        assertThrows<IllegalArgumentException> { attachFile("a.png", "text".toByteArray()) }
    }
}
