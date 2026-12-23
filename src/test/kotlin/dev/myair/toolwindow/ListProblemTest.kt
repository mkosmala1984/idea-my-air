package dev.myair.toolwindow

import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ListProblemTest {
    private val first = Path.of("a.jsonl")

    @Test
    fun `nothing is said while everything is read`() {
        assertNull(listProblem(loaded = true, refreshError = null, broken = emptyMap()))
        assertNull(listProblem(loaded = false, refreshError = null, broken = emptyMap()))
    }

    @Test
    fun `a failed refresh is told before transcripts, and whether the lists still show an earlier one`() {
        assertEquals("The sessions are not up to date, as they cannot be read now. why", listProblem(loaded = true, refreshError = "why", broken = mapOf(first to "locked")))
        assertEquals("The sessions cannot be read. why", listProblem(loaded = false, refreshError = "why", broken = emptyMap()))
    }

    @Test
    fun `transcripts are counted and the first one named`() {
        assertEquals("A transcript cannot be read, so its session is missing or not up to date. a.jsonl: locked", listProblem(true, null, mapOf(first to "locked")))
        assertEquals(
            "2 transcripts cannot be read, so their sessions are missing or not up to date. The first one: a.jsonl: locked",
            listProblem(true, null, linkedMapOf(first to "locked", Path.of("b.jsonl") to "x")),
        )
    }
}
