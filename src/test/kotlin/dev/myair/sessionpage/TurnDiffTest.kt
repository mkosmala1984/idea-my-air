package dev.myair.sessionpage

import dev.myair.sessionview.ChangedFile
import dev.myair.sessionview.FileContent
import dev.myair.sessionview.FileVersions
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TurnDiffTest {
    private val dir = Path.of("C:/work")
    private fun diff(before: FileContent?, after: FileContent?, parts: Pair<String, String>? = null, mixed: Boolean = false) =
        turnDiff(FileVersions(ChangedFile("C:\\work\\src\\a.kt", ChangedFile.State.CHANGED, 1, 1), before, after, parts, mixed), dir)

    @Test fun `whole contents are named as before and after the turn`() =
        assertEquals(TurnDiff("src/a.kt", "Before the turn", "After Claude's changes in the turn", "a", "b"), diff(FileContent("a"), FileContent("b")))

    @Test fun `a side without a file says so`() {
        assertEquals("No file before the turn", diff(FileContent(null), FileContent("b"))!!.beforeTitle)
        assertEquals("Deleted in the turn", diff(FileContent("a"), FileContent(null))!!.afterTitle)
    }

    @Test fun `parts are never shown as the whole file`() {
        val parts = diff(FileContent("a"), null, "x" to "y")!!
        assertEquals("x" to "y", parts.before to parts.after)
        for (title in listOf(parts.title, parts.beforeTitle, parts.afterTitle)) assertContains(title, "the changed parts")
    }

    @Test fun `changes of others in between are told of, and nothing known gives no diff`() {
        assertContains(diff(FileContent("a"), FileContent("b"), mixed = true)!!.afterTitle, "others")
        assertNull(diff(null, null))
    }
}
