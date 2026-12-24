package dev.myair.sessioninput

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBTextArea
import com.intellij.util.messages.Topic
import com.intellij.util.ui.ComponentWithEmptyText
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.myair.MyAirSettings
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.Font
import java.awt.LayoutManager
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.plaf.UIResource
import javax.swing.text.DefaultCaret

/**
 * The looks the thread, the prompt field and the requests share, as [MyAirSettings.appearance] has them. The page gets the
 * same width in pixels, and its `.thread` in `session.css` has the same margin, in `rem`, which is [fontSize].
 */
object SessionLooks {
    /** The margin left and right of the column, in font sizes. */
    const val MARGIN_EM = 1.5f

    private val appearance get() = MyAirSettings.getInstance().appearance

    /** The IDE's own, for a session whose font the user did not choose. */
    val ideFont: Font get() = JBUI.Fonts.label().biggerOn(1f)

    /** The size of the conversation's text and of the message field, in pixels. */
    val fontSize: Int get() = font.size

    val font: Font get() {
        val looks = appearance
        val own = ideFont
        val size = looks.fontSize ?: own.size
        return looks.fontFamily?.let { UIUtil.getFontWithFallback(it, Font.PLAIN, size) } ?: if (size == own.size) own else own.deriveFont(size.toFloat())
    }
    val boldFont: Font get() = font.deriveFont(Font.BOLD)

    /** The colour of the message being written, which follows the theme and the settings by itself. */
    val textColor: Color = JBColor.lazy { appearance.text.of(!JBColor.isBright())?.color ?: UIUtil.getTextAreaForeground() }

    /** The width of the column in a tab [available] pixels wide. */
    fun columnWidth(available: Int): Int = minOf(available, appearance.columnWidth(fontSize) ?: available)

    /** For code in the requests: the user's code font, else the editor's. */
    val monoFont: Font get() = Font(appearance.codeFamily ?: EditorColorsManager.getInstance().globalScheme.editorFontName, Font.PLAIN, fontSize - 1)
}

/** Hears on the EDT that [MyAirSettings.appearance] changed. */
fun interface SessionAppearanceListener {
    fun appearanceChanged()

    companion object {
        @Topic.AppLevel
        val TOPIC = Topic(SessionAppearanceListener::class.java, Topic.BroadcastDirection.NONE)
    }
}

private const val FONT = "dev.myair.sessioninput.font"

/** Gives the component [font], and again whenever [refreshFonts] finds it. */
internal fun <T : JComponent> T.inFont(font: () -> Font): T = apply {
    putClientProperty(FONT, font)
    showIn(font())
}

private fun JComponent.showIn(font: Font) {
    // A change of the theme replaces a font that is a UIResource with the component's own, which for a text area is monospaced.
    val kept = if (font is UIResource) Font(font.attributes) else font
    this.font = kept
    (this as? ComponentWithEmptyText)?.emptyText?.setFont(kept)
}

/** Gives everything in [root] that is [inFont] its font as it is now, and lays [root] out for it. */
internal fun refreshFonts(root: Component) {
    @Suppress("UNCHECKED_CAST")
    (root as? JComponent)?.let { part -> (part.getClientProperty(FONT) as (() -> Font)?)?.let { part.showIn(it()) } }
    if (root is Container) root.components.forEach(::refreshFonts)
    root.revalidate()
    root.repaint()
}

internal val ASK = JBColor(0xFFF6E0, 0x3A3221)
internal val ASK_LINE = JBColor(0xE5B34A, 0xA57F34)
internal val FOCUS_LINE = JBColor(0x3574F0, 0x6B9BFA)
internal val CODE = JBColor(0xFFFFFF, 0x1E1F22)
internal val ADDED = JBColor(0xE3F6E6, 0x20372A)
internal val REMOVED = JBColor(0xFDE7E8, 0x452A2D)
/** Dimmer than the text and still readable on [ASK]; the page has the same. */
internal val MUTED = JBColor(0x646874, 0xA3A6AE)

/** One child in the middle, no wider than the thread; its height is what it needs at that width. */
internal class ColumnLayout : LayoutManager {
    /** The height asked for last. */
    private var asked = -1
    private var settling = false

    private fun column(parent: Container): Pair<Int, Int> {
        val margin = (SessionLooks.fontSize * SessionLooks.MARGIN_EM).toInt()
        val width = SessionLooks.columnWidth(parent.width)
        return (parent.width - width) / 2 + margin to maxOf(0, width - 2 * margin)
    }

    override fun preferredLayoutSize(parent: Container): Dimension {
        val child = parent.getComponent(0)
        val insets = parent.insets
        asked = child.preferredSize.height
        return Dimension(SessionLooks.columnWidth(Int.MAX_VALUE).let { if (it == Int.MAX_VALUE) parent.width else it }, child.preferredSize.height + insets.top + insets.bottom)
    }

    override fun minimumLayoutSize(parent: Container) = Dimension(0, preferredLayoutSize(parent).height)

    override fun layoutContainer(parent: Container) {
        val (x, width) = column(parent)
        val insets = parent.insets
        parent.getComponent(0).setBounds(x, insets.top, width, parent.height - insets.top - insets.bottom)
        if (!settling) SwingUtilities.invokeLater { settle(parent) }
    }

    /**
     * Text and rows of chips wrap once they have their width, so the height the child needs is known only after a layout.
     * AWT keeps the preferred sizes it found during that layout, so they are dropped before asking again.
     */
    private fun settle(parent: Container) {
        val root = SwingUtilities.getRootPane(parent) ?: return
        measureAnew(parent.getComponent(0))
        val changed = parent.getComponent(0).preferredSize.height != asked
        settling = true
        try {
            root.validate()
        } finally {
            settling = false
        }
        if (changed) root.repaint()
    }

    private fun measureAnew(component: Component) {
        component.invalidate()
        if (component is Container) component.components.forEach(::measureAnew)
    }

    override fun addLayoutComponent(name: String?, comp: Component?) = Unit
    override fun removeLayoutComponent(comp: Component?) = Unit
}

/** Text of claude's shown as it is: it wraps, may be selected and is never read as HTML, as a label's would be. */
internal fun wrapped(text: String, font: () -> Font = SessionLooks::font, color: Color = UIUtil.getLabelForeground()): JBTextArea = wrapping(SessionTextArea(text), font, color)

/** As [wrapped], beside the IDE's labels: in a [font] of theirs and with lines as high as theirs. */
internal fun note(text: String, font: () -> Font = { JBUI.Fonts.label() }, color: Color = MUTED): JBTextArea = wrapping(JBTextArea(text), font, color)

private fun wrapping(area: JBTextArea, font: () -> Font, color: Color) = area.inFont(font).apply {
    foreground = color
    isEditable = false
    isOpaque = false
    lineWrap = true
    wrapStyleWord = true
    border = JBUI.Borders.empty()
    margin = JBUI.emptyInsets()
    // A caret that follows the text scrolls whatever holds it.
    (caret as DefaultCaret).updatePolicy = DefaultCaret.NEVER_UPDATE
}

/** Keeps Swing from reading the component's text as HTML, which text of claude's may be. */
internal fun <T : JComponent> T.plainText(): T = apply { putClientProperty("html.disable", true) }

internal fun button(text: String, primary: Boolean = false, tooltip: String? = null, click: () -> Unit) = JButton().plainText().apply {
    this.text = text
    toolTipText = tooltip
    isOpaque = false
    if (primary) putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true)
    addActionListener { click() }
}

internal fun clear(layout: LayoutManager) = JPanel(layout).apply { isOpaque = false }

/** [text] cut in the middle to [max] characters, since the end of a command often tells as much as its beginning. */
internal fun shortened(text: String, max: Int): String {
    val line = text.replace(Regex("\\s+"), " ")
    return if (line.length <= max) line else line.take(max * 2 / 3) + "…" + line.takeLast(max - max * 2 / 3 - 1)
}
