package dev.myair.planview

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.awt.Cursor
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.SwingUtilities

class FoldOnClickTest {
    private var folds = 0
    private val text = JEditorPane("text/html", "<html><body>Plain words <a href='https://example.com'>linked words</a></body></html>").apply { isEditable = false }

    init {
        JPanel(null).apply {
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            add(text)
        }
        text.setSize(600, 40)
        foldOnClick(text) { folds++ }
    }

    @Test
    fun `a click on plain text folds the row, though the row shows a hand`() {
        click(at("Plain") + 3)
        assertEquals(1, folds)
    }

    @Test
    fun `a click on a link does not fold the row`() {
        click(at("linked") + 5)
        assertEquals(0, folds)
    }

    @Test
    fun `a click right of a line that ends with a link folds the row`() {
        click(550)
        assertEquals(1, folds)
    }

    private fun at(word: String): Int {
        val document = text.document
        return text.modelToView2D(document.getText(0, document.length).indexOf(word)).x.toInt()
    }

    private fun click(x: Int) = SwingUtilities.invokeAndWait {
        val y = text.modelToView2D(1).centerY.toInt()
        for ((type, modifiers) in listOf(MouseEvent.MOUSE_PRESSED to InputEvent.BUTTON1_DOWN_MASK, MouseEvent.MOUSE_RELEASED to 0))
            text.dispatchEvent(MouseEvent(text, type, System.currentTimeMillis(), modifiers, x, y, 1, false, MouseEvent.BUTTON1))
    }
}
