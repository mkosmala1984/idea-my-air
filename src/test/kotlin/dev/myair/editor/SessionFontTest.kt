package dev.myair.editor

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SessionFontTest {
    @Test
    fun `clampFontSize keeps values inside the supported range`() {
        assertEquals(MIN_FONT_SIZE, clampFontSize(2f))
        assertEquals(13f, clampFontSize(13f))
        assertEquals(MAX_FONT_SIZE, clampFontSize(99f))
    }

    @Test
    fun `stepFontSize increments and clamps at bounds`() {
        assertEquals(14f, stepFontSize(13f, 1f))
        assertEquals(12f, stepFontSize(13f, -1f))
        assertEquals(MIN_FONT_SIZE, stepFontSize(MIN_FONT_SIZE, -1f))
        assertEquals(MAX_FONT_SIZE, stepFontSize(MAX_FONT_SIZE, 1f))
    }

    @Test
    fun `formatFontSize drops trailing zero on whole numbers`() {
        assertEquals("13", formatFontSize(13f))
        assertEquals("13.5", formatFontSize(13.5f))
    }

    @Test
    fun `clampSpacing, stepSpacing and formatSpacing handle bounds and rounding`() {
        assertEquals(MIN_SPACING, clampSpacing(0.1f))
        assertEquals(MAX_SPACING, clampSpacing(9f))
        assertEquals(0.95f, stepSpacing(1.0f, -SPACING_STEP))
        assertEquals(1.25f, stepSpacing(1.2f, SPACING_STEP))
        assertEquals("1.0", formatSpacing(1.0f))
        assertEquals("1.2", formatSpacing(1.2f))
        assertEquals("0.95", formatSpacing(0.95f))
    }

    @Test
    fun `filterFonts matches case-insensitively and ignores surrounding spaces`() {
        val fonts = listOf("Cascadia Code", "Consolas", "Fira Code", "JetBrains Mono")
        assertEquals(fonts, filterFonts(fonts, "   "))
        assertEquals(listOf("Cascadia Code", "Fira Code"), filterFonts(fonts, " code "))
        assertEquals(listOf("JetBrains Mono"), filterFonts(fonts, "MONO"))
        assertEquals(emptyList<String>(), filterFonts(fonts, "arial"))
    }

    @Test
    fun `FontSession tracks modifications and reverts to initial choice`() {
        val initial = FontChoice("JetBrains Mono", 13f)
        val session = FontSession(initial)

        assertFalse(session.isModified)
        assertEquals(initial, session.current)

        assertEquals(FontChoice("Fira Code", 13f), session.withFamily("Fira Code"))
        assertTrue(session.isModified)

        assertEquals(FontChoice("Fira Code", 14f), session.stepSize(1f))
        assertEquals(FontChoice("Fira Code", MAX_FONT_SIZE), session.withSize(200f))
        assertEquals(FontChoice("Fira Code", MAX_FONT_SIZE, 1.15f, 1.0f), session.stepLineSpacing(-SPACING_STEP))
        assertEquals(FontChoice("Fira Code", MAX_FONT_SIZE, 1.15f, 0.95f), session.stepColumnSpacing(-SPACING_STEP))

        assertEquals(initial, session.revert())
        assertFalse(session.isModified)
        assertEquals(initial, session.current)
    }

    @Test
    fun `missingSuggestedFonts hides fonts already installed by prefix and keeps the rest`() {
        val installed = listOf("JetBrains Mono", "Cascadia Mono", "Consolas", "MesloLGS Nerd Font")
        val missing = missingSuggestedFonts(installed)
        val names = missing.map { it.name }

        assertFalse("JetBrains Mono" in names)
        assertFalse("Cascadia Code" in names)
        assertFalse("MesloLGS Nerd Font" in names)
        assertTrue("Fira Code" in names)
        assertTrue("Geist Mono" in names)
    }

    @Test
    fun `every suggested console font has a name, note and https url`() {
        assertTrue(SUGGESTED_CONSOLE_FONTS.isNotEmpty())
        for (font in SUGGESTED_CONSOLE_FONTS) {
            assertTrue(font.name.isNotBlank())
            assertTrue(font.note.isNotBlank())
            assertTrue(font.url.startsWith("https://"))
        }
    }
}
