package dev.myair.remarks

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RemarksTest {
    @TempDir
    lateinit var dir: Path

    private fun remarks() = Remarks(RemarkStore(dir.resolve("remarks"))) { it.run() }
    private val file = RemarkedFile("t", "C:\\work\\a.kt", "a.kt", "old \"ą\"\n", "new\n", true)
    private val one = file.remark(RemarkSide.AFTER, 0, 0).copy(text = "one\ntwo")
    private val deleted = RemarkedFile("t", "b", "b", "old\n", null, true).remark(RemarkSide.BEFORE, 0, 0).copy(text = "why?")

    @Test fun `remarks come back whole after a restart, each session's own`() {
        remarks().apply { keep("s1", one); keep("s1", deleted) }
        assertEquals(listOf(one, deleted), remarks().of("s1").value)
        assertEquals(emptyList(), remarks().of("s2").value)
    }

    @Test fun `an edited remark takes the place of the one before, a deleted one goes`() {
        val remarks = remarks().apply { keep("s1", one); keep("s1", deleted); keep("s1", one.copy(text = "changed")) }
        assertEquals(listOf("changed", "why?"), remarks.of("s1").value.map { it.text })
        remarks.delete("s1", one.id)
        assertEquals(listOf(deleted), remarks().of("s1").value)
    }

    @Test fun `what went into a message is gone, what changed or came meanwhile stays`() {
        val remarks = remarks().apply { keep("s1", one); keep("s1", deleted) }
        val written = remarks.of("s1").value
        remarks.keep("s1", deleted.copy(text = "edited"))
        remarks.written("s1", written)
        assertEquals(listOf("edited"), remarks.of("s1").value.map { it.text })
        remarks.written("s1", remarks.of("s1").value)
        assertFalse(dir.resolve("remarks/s1.json").exists())
    }

    @Test fun `remarks follow the session to its next id`() {
        val remarks = remarks().apply { keep("s2", deleted); keep("s1", one) }
        remarks.move("s1", "s2")
        assertEquals(listOf(deleted, one), remarks.of("s2").value)
        assertEquals(emptyList(), remarks.of("s1").value)
        assertEquals(listOf(deleted, one), remarks().of("s2").value)
    }

    @Test fun `what another IDE wrote is neither lost nor overlooked`() {
        val here = remarks().apply { of("s1") }
        remarks().keep("s1", one)
        here.keep("s1", deleted)
        assertEquals(listOf(one, deleted), here.of("s1").value)
        remarks().delete("s1", one.id)
        here.reload("s1")
        assertEquals(listOf(deleted), here.of("s1").value)
    }

    @Test fun `a file of a newer version is refused, not overwritten`() {
        val stored = dir.resolve("remarks/s1.json")
        remarks().keep("s1", one)
        val newer = stored.readText().replace("\"version\":1", "\"version\":2").also(stored::writeText)
        assertTrue(runCatching { RemarkStore(dir.resolve("remarks")).change("s1") { it + deleted } }.isFailure)
        assertEquals(newer, stored.readText())
    }
}
