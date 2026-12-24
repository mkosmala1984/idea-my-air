package dev.myair.sessioninput

import com.intellij.util.ui.UIUtil
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.awt.Font
import javax.swing.JTextArea

class FontInFieldTest {
    @Test
    fun `a chosen font outlives a change of the theme`() {
        val field = JTextArea().inFont { UIUtil.getFontWithFallback("Verdana", Font.PLAIN, 15) }
        field.updateUI()
        assertEquals("Verdana" to 15, field.font.family to field.font.size)
    }
}
