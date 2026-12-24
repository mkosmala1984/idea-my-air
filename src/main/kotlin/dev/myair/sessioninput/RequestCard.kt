package dev.myair.sessioninput

import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.myair.prompt.Rounded
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.Font
import java.awt.KeyboardFocusManager
import java.awt.Rectangle
import java.awt.event.InputEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.beans.PropertyChangeListener
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.Scrollable
import javax.swing.Timer
import javax.swing.text.JTextComponent

/**
 * One request docked above the composer: [title], how many wait, and below what the kind of request adds. It takes the focus
 * only through [takeFocus]. For [ARMING_MS] after it appears nothing in it answers: a click or key meant for the request
 * before it, or for what was in its place, must not.
 */
internal abstract class RequestCard(title: String, private val leave: () -> Unit) : Rounded(ASK, JBUI.scale(14), squareTop = false, ASK_LINE) {
    private val hint = JBLabel().apply { foreground = MUTED }
    private var waited = false
    private val arming = Timer(ARMING_MS) { waited = true; update() }.apply { isRepeats = false }
    private var others = 0
    protected val title = wrapped(title, SessionLooks.font.deriveFont(Font.BOLD))

    /** The request may be answered now. */
    protected val armed: Boolean get() = waited && isReady()

    private val focusWatch = PropertyChangeListener { showFocus() }

    init {
        layout = BorderLayout(0, JBUI.scale(8))
        border = JBUI.Borders.empty(10, 14)
        isFocusable = true
        add(clear(BorderLayout(JBUI.scale(10), 0)).apply {
            add(this@RequestCard.title, BorderLayout.CENTER)
            add(clear(BorderLayout()).apply { add(hint, BorderLayout.NORTH) }, BorderLayout.EAST)
        }, BorderLayout.NORTH)
    }

    /** Everything needed to decide is on the screen. */
    protected abstract fun isReady(): Boolean

    /** Enables what answers while [armed]. */
    protected abstract fun update()

    /** The key [number], from 1. */
    protected abstract fun chosen(number: Int)

    /** Enter anywhere but on a button. */
    protected abstract fun entered(from: Component)

    fun takeFocus() {
        requestFocusInWindow()
    }

    fun waiting(more: Int) {
        others = more
        showFocus()
    }

    private fun showFocus() {
        val inside = UIUtil.isFocusAncestor(this)
        line = if (inside) FOCUS_LINE else ASK_LINE
        val count = if (others > 0) "1 of ${others + 1}  ·  " else ""
        hint.text = count + if (inside) "Press a number, Escape to go back" else "Alt+Up to answer by key"
    }

    override fun addNotify() {
        super.addNotify()
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addPropertyChangeListener("focusOwner", focusWatch)
        arming.start()
        showFocus()
    }

    override fun removeNotify() {
        KeyboardFocusManager.getCurrentKeyboardFocusManager().removePropertyChangeListener("focusOwner", focusWatch)
        arming.stop()
        super.removeNotify()
    }

    /** Lets the number keys, Enter and Escape work wherever the focus is in the card. Once, when all is in it. */
    protected fun listenToKeys(component: Component = this) {
        component.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when (e.keyCode) {
                    KeyEvent.VK_ESCAPE -> leave()
                    KeyEvent.VK_ENTER -> if (component is JButton || e.isShiftDown) return else entered(component)
                    else -> return
                }
                e.consume()
            }

            // Typed, not pressed: a field the key moves the focus to would get the character otherwise.
            override fun keyTyped(e: KeyEvent) {
                if (component is JTextComponent && component.isEditable || e.keyChar !in '1'..'9') return
                if (e.modifiersEx and (InputEvent.CTRL_DOWN_MASK or InputEvent.ALT_DOWN_MASK) != 0) return
                e.consume()
                chosen(e.keyChar - '0')
            }
        })
        if (component is Container) component.components.forEach(::listenToKeys)
    }

    private companion object {
        const val ARMING_MS = 500
    }
}

/** Scrolls [view] once it is higher than [max] says. */
internal class CappedScroll(private val view: Component, private val max: () -> Int) : JBScrollPane(view) {
    init {
        isOpaque = false
        viewport.isOpaque = false
        border = JBUI.Borders.empty()
        verticalScrollBar.unitIncrement = JBUI.scale(16)
    }

    override fun getPreferredSize(): Dimension {
        val wanted = view.preferredSize
        val bar = if (width > 0 && wanted.width > width && horizontalScrollBarPolicy != HORIZONTAL_SCROLLBAR_NEVER) horizontalScrollBar.preferredSize.height else 0
        return Dimension(wanted.width, minOf(wanted.height + bar, max()))
    }

    override fun getMinimumSize() = Dimension(0, preferredSize.height)
}

/** A column as wide as the scroll pane it is in. */
internal class ScrolledColumn(layout: java.awt.LayoutManager) : JPanel(layout), Scrollable {
    init {
        isOpaque = false
    }

    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableUnitIncrement(visible: Rectangle, orientation: Int, direction: Int) = JBUI.scale(16)
    override fun getScrollableBlockIncrement(visible: Rectangle, orientation: Int, direction: Int) = visible.height
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false
}
