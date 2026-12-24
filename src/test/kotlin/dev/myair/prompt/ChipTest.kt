package dev.myair.prompt

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import javax.swing.SwingUtilities

class ChipTest {
    private var clicks = 0
    private val chip = Chip(null) { clicks++ }.apply { setSize(80, 24) }

    @Test
    fun `a press and release in the chip is a click though the pointer moved between them`() {
        drag(10, 30)
        assertEquals(1, clicks)
    }

    @Test
    fun `a release outside the chip is no click`() {
        drag(10, 200)
        assertEquals(0, clicks)
    }

    @Test
    fun `a disabled chip takes no click`() {
        chip.isEnabled = false
        drag(10, 10)
        assertEquals(0, clicks)
    }

    // As AWT does after such a move, it sends no MOUSE_CLICKED.
    private fun drag(from: Int, to: Int) = SwingUtilities.invokeAndWait {
        send(MouseEvent.MOUSE_PRESSED, from, InputEvent.BUTTON1_DOWN_MASK)
        send(MouseEvent.MOUSE_RELEASED, to, 0)
    }

    private fun send(type: Int, x: Int, modifiers: Int) =
        chip.dispatchEvent(MouseEvent(chip, type, System.currentTimeMillis(), modifiers, x, 8, 1, false, MouseEvent.BUTTON1))
}
