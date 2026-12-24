package dev.myair.sessioninput

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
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
import javax.swing.text.DefaultCaret

/**
 * The looks the thread, the prompt field and the requests share. The page's `.thread` in `session.css` has the same
 * width and margin, in `rem`, which is [fontSize].
 */
object SessionLooks {
    /** The widest the column gets, in font sizes, its margins included. */
    const val WIDTH_EM = 58f

    /** The margin left and right of the column, in font sizes. */
    const val MARGIN_EM = 1.5f

    /** The size of the conversation's text and of the message field, in pixels. */
    val fontSize: Int get() = font.size

    val font: Font get() = JBUI.Fonts.label().biggerOn(1f)
    val monoFont: Font get() = Font(EditorColorsManager.getInstance().globalScheme.editorFontName, Font.PLAIN, fontSize - 1)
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
        val width = minOf(parent.width, (SessionLooks.fontSize * SessionLooks.WIDTH_EM).toInt())
        return (parent.width - width) / 2 + margin to maxOf(0, width - 2 * margin)
    }

    override fun preferredLayoutSize(parent: Container): Dimension {
        val child = parent.getComponent(0)
        val insets = parent.insets
        asked = child.preferredSize.height
        return Dimension((SessionLooks.fontSize * SessionLooks.WIDTH_EM).toInt(), child.preferredSize.height + insets.top + insets.bottom)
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
internal fun wrapped(text: String, font: Font = SessionLooks.font, color: Color = UIUtil.getLabelForeground()) = JBTextArea(text).apply {
    this.font = font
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
