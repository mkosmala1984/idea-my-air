package dev.myair.sessioninput

import org.junit.jupiter.api.Test
import java.awt.Color
import java.awt.Font
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JTextArea
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LinesTest {
    private val fontFile = Path.of(System.getProperty("java.home"), "lib", "fonts", "JetBrainsMono-Regular.ttf")

    /** An ordinary font that says its lines are 1.5 font sizes above and 1.2 below the baseline, as Google Sans does. */
    private val swollen: Font = run {
        val font = ByteBuffer.wrap(Files.readAllBytes(fontFile))
        val tables = (0 until font.getShort(4)).associate { i ->
            val at = 12 + 16 * i
            String(ByteArray(4) { font.get(at + it) }, Charsets.US_ASCII) to font.getInt(at + 8)
        }
        val em = font.getShort(tables.getValue("head") + 18)
        val above = (em * 1.5).toInt()
        val below = (em * 1.2).toInt()
        val hhea = tables.getValue("hhea")
        font.putShort(hhea + 4, above.toShort()).putShort(hhea + 6, (-below).toShort())
        val os2 = tables.getValue("OS/2")
        font.putShort(os2 + 68, above.toShort()).putShort(os2 + 70, (-below).toShort()).putShort(os2 + 74, above.toShort()).putShort(os2 + 76, below.toShort())
        Font.createFont(Font.TRUETYPE_FONT, ByteArrayInputStream(font.array()))
    }
    private val ordinary = Font.createFont(Font.TRUETYPE_FONT, fontFile.toFile())

    private fun fonts() = listOf(swollen, ordinary, Font("Verdana", Font.PLAIN, 1)).flatMap { font -> listOf(8f, 14f, 15f, 36f).map(font::deriveFont) }

    private fun area(text: String, font: Font) = SessionTextArea(text).inFont { font }.apply {
        border = null
        foreground = Color.BLACK
        background = Color.WHITE
        setSize(2000, 2000)
    }

    /** The rows [area] paints something in. */
    private fun rows(area: JTextArea): IntRange {
        val image = BufferedImage(600, 200, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply { clip = Rectangle(0, 0, 600, 200); area.paint(this); dispose() }
        val inked = (0 until 200).filter { y -> (0 until 600).any { x -> image.getRGB(x, y) and 0xFF < 128 } }
        return inked.first()..inked.last()
    }

    @Test fun `the test's font has lines far higher than its text`() {
        val height = JTextArea().getFontMetrics(swollen.deriveFont(15f)).height
        assertTrue(height >= 40, "$height")
    }

    @Test fun `a line is as high as the page's in every font and size, and so are the caret and the selection`() {
        for (font in fonts()) {
            val area = area("one\ntwo", font)
            val line = Math.round(font.size * 1.6f)
            assertEquals(listOf(line, 2 * line), listOf(area.getFontMetrics(font).height, area.preferredSize.height), "$font")
            val caret = area.modelToView2D(5)
            assertEquals(line.toDouble() to line.toDouble(), caret.y to caret.height, "$font")
        }
    }

    @Test fun `accents and tails are whole and stand in the middle of the line`() {
        for (font in fonts()) {
            val line = Math.round(font.size * 1.6f)
            val first = rows(area("ŻÓŁĆgjąęy|", font))
            assertTrue(first.first >= 0 && first.last < line, "$font: $first of $line")
            assertTrue(abs(first.first - (line - 1 - first.last)) <= 3, "$font: $first is off the middle of $line")
            // On the second line the accents have ink of nothing above them to hide in.
            assertEquals(first.last - first.first, rows(area("\nŻÓŁĆgjąęy|", font)).let { it.last - it.first }, "$font")
        }
    }

    @Test fun `a letter stands where the font's own widths put it`() {
        for (font in fonts()) {
            val text = "Zażółć gęślą jaźń, 123 iiii WWWW\tend"
            val plain = JTextArea(text).apply { this.font = font; border = null; setSize(2000, 2000) }
            val area = area(text, font)
            for (at in 0..text.length) assertEquals(plain.modelToView2D(at).x, area.modelToView2D(at).x, "$font at $at")
        }
    }

    @Test fun `an option of a question takes a line, not the height the font asks for`() {
        val font = swollen.deriveFont(15f)
        for (button in listOf(SessionRadioButton(), SessionCheckBox())) {
            button.text = "Option"
            button.font = font
            assertEquals(24, button.getFontMetrics(font).height)
            assertTrue(button.preferredSize.height < 34, "${button.preferredSize}")
        }
    }
}
