package dev.myair.sessioninput

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AppearanceTest {
    private val all = SessionAppearance(
        "Segoe UI", 18, ThemeColor(Rgb(0x112233), Rgb(0xDDEEFF)), PromptStyle.PLAIN, ThemeColor(Rgb(0xFFEECC), Rgb(0x000102)),
        promptBold = true, promptMarkdown = true, width = SessionWidth.CUSTOM, widthPx = 1234,
        codeFamily = "Cascadia Mono", code = ThemeColor(Rgb(0x223344), Rgb(0xCCDDEE)), copySelection = false, showWork = false,
    )

    @Test fun `every setting comes back as it was stored`() {
        assertEquals(all, SessionAppearance.parse(all.stored()))
        assertEquals(SessionAppearance(width = SessionWidth.NARROW), SessionAppearance.parse("""{"width":"narrow"}"""))
    }

    @Test fun `settings stored before code had a font and a colour are read, with the defaults for both`() {
        val stored = """{"fontFamily":"Google Sans","fontSize":15,"textLight":"#112233","promptStyle":"bubble","promptDark":"#24476b","promptBold":true,"width":"custom","widthPx":700}"""
        val looks = SessionAppearance(
            "Google Sans", 15, ThemeColor(light = Rgb(0x112233)), PromptStyle.BUBBLE, ThemeColor(dark = Rgb(0x24476B)), promptBold = true, width = SessionWidth.CUSTOM, widthPx = 700,
        )
        assertEquals(looks, SessionAppearance.parse(stored))
        assertNull(looks.codeFamily)
        assertEquals(true, SessionAppearance.parse(stored).copySelection)
        assertEquals(true, SessionAppearance.parse(stored).showWork)
    }

    @Test fun `the defaults store nothing, and nothing stored is the defaults`() {
        assertNull(SessionAppearance().stored())
        assertEquals(SessionAppearance(), SessionAppearance.parse(null))
    }

    @Test fun `what is stored and cannot be read throws and names what is wrong`() {
        val bad = mapOf(
            "{" to "not JSON", "[]" to "not a JSON object", """{"zoom":2}""" to "unknown zoom", """{"fontSize":"14"}""" to "fontSize cannot be", """{"fontSize":14.5}""" to "fontSize cannot be",
            """{"fontSize":99}""" to "font size 99", """{"textDark":"red"}""" to "\"red\" is not a colour", """{"promptStyle":"card"}""" to "unknown promptStyle",
            """{"width":"huge"}""" to "unknown width", """{"widthPx":1}""" to "width 1 ", """{"promptBold":"yes"}""" to "promptBold cannot be", """{"copySelection":1}""" to "copySelection cannot be", """{"fontFamily":"x\"; } body {"}""" to "no name of a font",
            """{"codeFamily":"x\", y"}""" to "no name of a font", """{"codeDark":"blue"}""" to "\"blue\" is not a colour",
        )
        for ((stored, words) in bad) assertContains(assertThrows<IllegalArgumentException>(stored) { SessionAppearance.parse(stored) }.message!!, words)
    }

    @Test fun `the width follows the size of the text, but not one in pixels or the whole tab`() {
        assertEquals(listOf(616, 812, 1120, null), listOf(SessionWidth.NARROW, SessionWidth.MEDIUM, SessionWidth.WIDE, SessionWidth.FULL).map { SessionAppearance(width = it).columnWidth(14) })
        assertEquals(1160, SessionAppearance().columnWidth(20))
        assertEquals(listOf(1234, 1234), listOf(14, 20).map(all::columnWidth))
    }

    @Test fun `a step changes the size shown, stops at the ends and goes back to following the IDE at its size`() {
        val plain = SessionAppearance()
        assertEquals(15, plain.resized(14, 1, ide = 14).fontSize)
        assertNull(plain.copy(fontSize = 15).resized(15, -1, ide = 14).fontSize)
        assertEquals(36, plain.resized(36, 1, ide = 14).fontSize)
        assertEquals(8, plain.resized(8, -3, ide = 14).fontSize)
    }

    @Test fun `a typed colour is taken in the ways people write one`() {
        assertEquals(listOf(Rgb(0xABCDEF), Rgb(0xABCDEF), null, null), listOf(" #ABCDEF", "abcdef", "#abc", "red").map(Rgb::typed))
        assertEquals("#00000f", Rgb(15).hex)
    }

    @Test fun `the defaults are readable, and a colour that is not is told for its theme`() {
        assertEquals(emptyList(), contrastWarnings(SessionAppearance()))
        assertEquals(21.0, contrast(Rgb(0), Rgb(0xFFFFFF)), 0.01)
        // #767676 on white is the known limit of 4.54, #777777 is 4.48.
        assertEquals(emptyList(), contrastWarnings(SessionAppearance(text = ThemeColor(light = Rgb(0x767676)), promptStyle = PromptStyle.PLAIN)))
        val gray = contrastWarnings(SessionAppearance(text = ThemeColor(light = Rgb(0x777777)), promptStyle = PromptStyle.PLAIN))
        assertEquals(listOf("Text in the light theme is hard to read: contrast 4.4:1, below 4.5:1"), gray)
    }

    @Test fun `a colour of code is judged on the ground of code`() {
        assertEquals(listOf("Code in the dark theme is hard to read: contrast 1.0:1, below 4.5:1"), contrastWarnings(SessionAppearance(code = ThemeColor(dark = Rgb(0x2B2D30)))))
    }

    @Test fun `a background of the user's messages is judged with their text, unless they have none`() {
        val pale = SessionAppearance(promptBackground = ThemeColor(dark = Rgb(0xFFF2CC)))
        assertContains(contrastWarnings(pale).single(), "Your messages' text in the dark theme")
        assertEquals(emptyList(), contrastWarnings(pale.copy(promptStyle = PromptStyle.PLAIN)))
    }
}
