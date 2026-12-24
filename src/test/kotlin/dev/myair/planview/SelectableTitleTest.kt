package dev.myair.planview

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import javax.swing.SwingUtilities

class SelectableTitleTest {
    private var clicks = 0
    private val title = SelectableTitle("Threads and reports work")
    private val row = Hover { clicks++ }.apply {
        add(title)
        setSize(400, 20)
        doLayout()
    }

    @Test
    fun `each of two quick clicks folds the row, though the second selects a word`() {
        press(5, 5, count = 1)
        press(5, 5, count = 2)
        assertEquals(2, clicks)
    }

    @Test
    fun `a click that moves by a letter folds the row`() {
        title.select(0, 1)
        press(5, 8, count = 1)
        assertEquals(1, clicks)
    }

    @Test
    fun `a drag selects text and does not fold the row`() {
        press(0, 60, count = 1)
        assertEquals(0, clicks)
        assertTrue(!title.selectedText.isNullOrEmpty())
    }

    @Test
    fun `a right click and a shift click do not fold the row`() {
        press(5, 5, count = 1, button = MouseEvent.BUTTON3)
        press(5, 5, count = 1, modifiers = InputEvent.SHIFT_DOWN_MASK)
        assertEquals(0, clicks)
    }

    private fun press(from: Int, to: Int, count: Int, button: Int = MouseEvent.BUTTON1, modifiers: Int = 0) = SwingUtilities.invokeAndWait {
        val down = modifiers or InputEvent.getMaskForButton(button)
        send(MouseEvent.MOUSE_PRESSED, from, down, count, button)
        if (from != to) send(MouseEvent.MOUSE_DRAGGED, to, down, count, MouseEvent.NOBUTTON)
        send(MouseEvent.MOUSE_RELEASED, to, modifiers, count, button)
        send(MouseEvent.MOUSE_CLICKED, to, modifiers, count, button)
    }

    private fun send(type: Int, x: Int, modifiers: Int, count: Int, button: Int) =
        title.dispatchEvent(MouseEvent(title, type, System.currentTimeMillis(), modifiers, x, 8, count, false, button))
}
