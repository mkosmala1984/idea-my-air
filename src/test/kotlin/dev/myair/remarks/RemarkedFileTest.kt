package dev.myair.remarks

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RemarkedFileTest {
    private val before = "a\nold\nb\n"
    private val file = RemarkedFile("t", "C:\\work\\a.kt", "a.kt", before, "a\nnew\nb\nc\n", true)

    @Test fun `each side has its own lines`() {
        assertEquals("old\nb", file.remark(RemarkSide.BEFORE, 1, 2).quote)
        assertEquals("new\nb", file.remark(RemarkSide.AFTER, 1, 2).quote)
        assertFalse(file.has(RemarkSide.BEFORE, 3))
        assertFailsWith<IllegalArgumentException> { file.remark(RemarkSide.BEFORE, 2, 3) }
    }

    @Test fun `only lines the turn took away count as removed`() {
        assertTrue(file.remark(RemarkSide.BEFORE, 1, 1).removed)
        assertFalse(file.remark(RemarkSide.BEFORE, 2, 2).removed)
        assertFalse(file.remark(RemarkSide.AFTER, 1, 1).removed)
        assertTrue(RemarkedFile("t", "a", "a", before, null, true).remark(RemarkSide.BEFORE, 0, 0).removed)
    }

    @Test fun `a remark belongs to its file in its turn, however the path is written`() {
        val remark = file.remark(RemarkSide.AFTER, 0, 0)
        assertTrue(RemarkedFile("t", "c:/Work/a.kt", "a.kt", null, null, true).holds(remark))
        assertFalse(RemarkedFile("t2", "C:\\work\\a.kt", "a.kt", null, null, true).holds(remark))
    }

    @Test fun `a remark is found again by its lines when the diff shows less of the file`() {
        val remark = file.remark(RemarkSide.AFTER, 2, 3)
        assertEquals(RemarkPlace(3, true), file.placeOf(remark))
        assertEquals(RemarkPlace(1, true), RemarkedFile("t", "a", "a", "", "b\nc\n", false).placeOf(remark))
        assertEquals(RemarkPlace(0, false), RemarkedFile("t", "a", "a", "", "new\n", false).placeOf(remark))
    }

    @Test fun `of equal lines the nearest are the remarked ones`() {
        val twice = RemarkedFile("t", "a", "a", null, "x\ny\nx\ny\nx\n", true)
        assertEquals(RemarkPlace(2, true), twice.placeOf(twice.remark(RemarkSide.AFTER, 2, 2)))
    }

    @Test fun `a selection across both sides in one view is about the side it ends on`() {
        val view = listOf(RemarkSide.AFTER to 0, RemarkSide.BEFORE to 1, RemarkSide.BEFORE to 2, RemarkSide.AFTER to 1, RemarkSide.AFTER to 2, null)
        fun of(lines: IntRange) = remarkedLines(lines, view::get)
        assertEquals(Triple(RemarkSide.BEFORE, 1, 2), of(0..2))
        assertEquals(Triple(RemarkSide.AFTER, 1, 2), of(1..5))
        assertEquals(Triple(RemarkSide.BEFORE, 2, 2), of(2..2))
        assertNull(of(5..5))
    }
}
