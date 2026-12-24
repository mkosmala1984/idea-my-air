package dev.myair.sessioninput

import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBTextArea
import java.awt.Font
import java.awt.FontMetrics
import java.awt.font.FontRenderContext
import kotlin.math.ceil
import kotlin.math.roundToInt

/** The height of a line in font sizes, as the page has it (`body` in `session.css`). */
internal const val LINE_EM = 1.6f

/** The highest and the lowest a line of ordinary text reaches. */
private const val REACH = "ÅŻŹÚŇ|gjpqyąçţ"

/**
 * [font] with lines as high as the page's. Swing makes a line as high as the font says it is, which for some is far more
 * than its letters need (Google Sans: 2.7 font sizes), where the page goes by the font's size alone. The letters, with
 * their accents and tails, stand in the middle. Widths are the font's own.
 */
internal class EvenLines(private val own: FontMetrics) : FontMetrics(own.font) {
    private val ascent: Int
    private val height: Int

    init {
        val ink = own.font.createGlyphVector(own.fontRenderContext, REACH).visualBounds
        height = maxOf((font.size2D * LINE_EM).roundToInt(), ceil(ink.height).toInt())
        ascent = ((height - ink.height) / 2 - ink.y).roundToInt()
    }

    override fun getAscent() = ascent
    override fun getDescent() = height - ascent
    override fun getLeading() = 0
    override fun getHeight() = height
    override fun getMaxAdvance() = own.maxAdvance
    override fun getFontRenderContext(): FontRenderContext = own.fontRenderContext
    override fun charWidth(codePoint: Int) = own.charWidth(codePoint)
    override fun charWidth(ch: Char) = own.charWidth(ch)
    override fun stringWidth(str: String) = own.stringWidth(str)
    override fun charsWidth(data: CharArray, off: Int, len: Int) = own.charsWidth(data, off, len)
    override fun getWidths(): IntArray = own.widths

    /** Those of [own], kept until it is another: Swing asks for them all the time. */
    class Kept {
        private var last: Pair<FontMetrics, EvenLines>? = null

        fun of(own: FontMetrics): FontMetrics = last?.takeIf { it.first === own }?.second ?: EvenLines(own).also { last = own to it }
    }
}

// Swing's constructors ask for the metrics before a field of these classes is set, hence the nullable `lines`.

/** A text area for text in the font of the sessions. */
internal open class SessionTextArea(text: String = "") : JBTextArea(text) {
    private val lines: EvenLines.Kept? = EvenLines.Kept()
    override fun getFontMetrics(font: Font): FontMetrics = super.getFontMetrics(font).let { lines?.of(it) ?: it }
}

internal class SessionCheckBox : JBCheckBox() {
    private val lines: EvenLines.Kept? = EvenLines.Kept()
    override fun getFontMetrics(font: Font): FontMetrics = super.getFontMetrics(font).let { lines?.of(it) ?: it }
}

internal class SessionRadioButton : JBRadioButton() {
    private val lines: EvenLines.Kept? = EvenLines.Kept()
    override fun getFontMetrics(font: Font): FontMetrics = super.getFontMetrics(font).let { lines?.of(it) ?: it }
}
