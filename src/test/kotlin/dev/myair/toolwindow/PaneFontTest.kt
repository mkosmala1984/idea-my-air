package dev.myair.toolwindow

import org.junit.jupiter.api.Test
import java.awt.Font
import javax.swing.JPanel
import javax.swing.JTextField
import kotlin.test.assertEquals

class PaneFontTest {
    @Test
    fun `applyDelta does not compound on reused components and restores base size at zero`() {
        val field = JTextField().apply { font = Font("Dialog", Font.PLAIN, 13) }
        val container = JPanel().apply { add(field) }

        PaneFont.applyDelta(container, 2f)
        assertEquals(15f, field.font.size2D)

        // Repeated renders with the same reused field must keep 15pt, not grow to 17pt, 19pt, ...
        PaneFont.applyDelta(container, 2f)
        PaneFont.applyDelta(container, 2f)
        assertEquals(15f, field.font.size2D)

        // Changing delta recomputes from the remembered base font.
        PaneFont.applyDelta(container, 4f)
        assertEquals(17f, field.font.size2D)

        // Resetting delta to 0 restores the original base font.
        PaneFont.applyDelta(container, 0f)
        assertEquals(13f, field.font.size2D)
    }
}
