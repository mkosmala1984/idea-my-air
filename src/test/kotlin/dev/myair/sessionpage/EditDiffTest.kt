package dev.myair.sessionpage

import dev.myair.sessionview.Hunk
import dev.myair.sessionview.Patch
import kotlin.test.Test
import kotlin.test.assertEquals

class EditDiffTest {
    private val patch = Patch("a.kt", listOf(Hunk(1, 1, listOf(" a", "-b", "+B", "+B2", " c")), Hunk(5, 6, listOf(" e", "-f"))))

    @Test
    fun `a file still holding the edit is shown whole, with the edit taken back before it`() {
        assertEquals(EditTexts("a\nb\nc\nd\ne\nf\ng", "a\nB\nB2\nc\nd\ne\ng", whole = true), editTexts(patch, "a\r\nB\r\nB2\r\nc\r\nd\r\ne\r\ng"))
    }

    @Test
    fun `a new file was empty before`() {
        assertEquals(EditTexts("", "x\ny", whole = true), editTexts(Patch("n", listOf(Hunk(0, 1, listOf("+x", "+y")))), "x\ny"))
    }

    @Test
    fun `an edit that emptied its place is put back there`() {
        assertEquals(EditTexts("a\nb\nc", "a\nc", whole = true), editTexts(Patch("n", listOf(Hunk(2, 1, listOf("-b")))), "a\nc"))
    }

    @Test
    fun `a file changed there since, or gone, leaves only the edited parts`() {
        val parts = EditTexts("a\nb\nc\n...\ne\nf", "a\nB\nB2\nc\n...\ne", whole = false)
        assertEquals(parts, editTexts(patch, "a\nother\nc"))
        assertEquals(parts, editTexts(patch, null))
    }
}
