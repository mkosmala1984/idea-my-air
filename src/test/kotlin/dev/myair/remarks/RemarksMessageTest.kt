package dev.myair.remarks

import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class RemarksMessageTest {
    private val before = "a\nold\nb\n"
    private val after = "a\nnew 1\nnew 2\nb\n"
    private fun file(path: String = "C:\\work\\src\\a.kt", whole: Boolean = true, turn: String = "t1") =
        RemarkedFile(turn, path, path.substringAfter("work\\").replace('\\', '/'), before, after, whole)

    private fun remark(side: RemarkSide, first: Int, last: Int, text: String, file: RemarkedFile = file()) = file.remark(side, first, last).copy(text = text)
    private fun message(vararg remarks: Remark, now: FileNow = FileNow.SAME) = remarksMessage(remarks.toList()) { now }

    @Test fun `a remark names the file, the lines counted from one, quotes them and says the remark`() = assertEquals(
        """
        My remark on lines of files you changed. Line numbers are those right after the turn that changed the file, of removed lines those right before it.

        src/a.kt:2-3
        ```
        new 1
        new 2
        ```
        One constant, please.
        """.trimIndent(),
        message(remark(RemarkSide.AFTER, 1, 2, "One constant, please.\n")),
    )

    @Test fun `a remark on the old side says that its lines were removed`() {
        assertContains(message(remark(RemarkSide.BEFORE, 1, 1, "Why?")), "src/a.kt, removed line 2\n```\nold\n```\nWhy?")
        assertContains(message(remark(RemarkSide.BEFORE, 0, 0, "Why?")), "src/a.kt, line 1 as before the turn\n```\na\n```")
    }

    @Test fun `remarks of several files are in one message, each file's together and in the order of its lines`() {
        val other = file("C:\\work\\b.kt")
        val text = message(remark(RemarkSide.AFTER, 3, 3, "four"), remark(RemarkSide.AFTER, 0, 0, "other", other), remark(RemarkSide.AFTER, 0, 0, "one"))
        assertContains(text, "My 3 remarks")
        assertEquals(listOf("one", "four", "other"), listOf("one", "four", "other").sortedBy(text::indexOf))
        assertContains(text, "b.kt:1\n")
    }

    @Test fun `a file changed since the turn sends claude to the quoted text`() {
        val remark = remark(RemarkSide.AFTER, 1, 1, "x")
        assertContains(message(remark, now = FileNow.CHANGED), "src/a.kt:2 (the file has changed since then: go by the quoted text, not by the line numbers)\n```\nnew 1")
        assertContains(message(remark, now = FileNow.GONE), "not there any more")
        assertContains(message(remark, now = FileNow.UNREADABLE), "may have changed")
        assertFalse("go by the quoted text" in message(remark))
    }

    @Test fun `the parts of a file give no line numbers`() {
        val text = message(remark(RemarkSide.AFTER, 1, 2, "x", file(whole = false)), remark(RemarkSide.BEFORE, 1, 1, "y", file(whole = false)), now = FileNow.CHANGED)
        assertContains(text, "src/a.kt, lines, numbers unknown")
        assertContains(text, "src/a.kt, a removed line, numbers unknown")
        assertContains(text, "(go by the quoted text)")
        assertFalse(Regex("a\\.kt:\\d|lines? \\d|numbers are|line numbers").containsMatchIn(text), text)
    }

    @Test fun `quoted backticks do not end the quote and a long quote keeps its ends`() {
        val lines = (1..100).map { "line $it" }
        val long = RemarkedFile("t", "a.md", "a.md", null, (listOf("```") + lines).joinToString("\n"), true)
        val text = message(long.remark(RemarkSide.AFTER, 0, 100).copy(text = "x"))
        assertContains(text, "a.md:1-101\n````\n```\nline 1\n")
        assertContains(text, "\n[... 61 lines left out ...]\n")
        assertContains(text, "\nline 100\n````\nx")
        assertFalse("line 50\n" in text)
    }

    @Test fun `a file is the same whatever its line breaks, and another one after any change`() {
        val remark = remark(RemarkSide.AFTER, 0, 0, "x")
        assertEquals(FileNow.SAME, fileNow(remark, contentSum("\uFEFF" + after.replace("\n", "\r\n"))))
        assertEquals(FileNow.CHANGED, fileNow(remark, contentSum(after + "c\n")))
        assertEquals(FileNow.GONE, fileNow(remark, null))
    }

    @Test fun `a file the turn deleted is as it was left while it is not there`() {
        val deleted = RemarkedFile("t", "a", "a", before, null, true).remark(RemarkSide.BEFORE, 0, 0)
        assertEquals(FileNow.SAME, fileNow(deleted, null))
        assertEquals(FileNow.CHANGED, fileNow(deleted, contentSum(before)))
    }

    @Test fun `a file known in parts only is never taken for unchanged`() {
        val part = remark(RemarkSide.AFTER, 0, 0, "x", file(whole = false))
        assertEquals(FileNow.CHANGED, fileNow(part, contentSum(after)))
        assertEquals(FileNow.GONE, fileNow(part, null))
    }
}
