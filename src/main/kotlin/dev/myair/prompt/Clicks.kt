package dev.myair.prompt

import com.intellij.ui.ClickListener
import java.awt.Component
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.SwingUtilities

/* AWT sends no mouseClicked once the pointer moved a few pixels between press and release, so a click of a moving hand is lost. */

/** Runs [run] when the left button is pressed and released over the component, wherever the pointer went meanwhile, as a button does. */
internal fun Component.onButtonClick(run: () -> Unit) = addMouseListener(object : MouseAdapter() {
    private var pressed = false

    override fun mousePressed(e: MouseEvent) {
        pressed = SwingUtilities.isLeftMouseButton(e)
    }

    override fun mouseReleased(e: MouseEvent) {
        val click = pressed && SwingUtilities.isLeftMouseButton(e) && contains(e.point)
        pressed = false
        if (click) run()
    }
})

/**
 * Runs [run] on every left click on a text that can be selected, told from a drag by how far the pointer moved and not by
 * what it selected: the second of two quick clicks selects a word and a moving hand a letter, and both are clicks.
 * Shift+click extends a selection.
 */
internal fun Component.onTextClick(run: (MouseEvent) -> Unit) = object : ClickListener() {
    override fun onClick(e: MouseEvent, clickCount: Int): Boolean {
        if (!SwingUtilities.isLeftMouseButton(e) || e.isShiftDown) return false
        run(e)
        return true
    }
}.installOn(this)
