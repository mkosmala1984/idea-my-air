package dev.myair.toolwindow

import dev.myair.store.ThreadRecord
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertEquals

class ThreadsQuestionTest {
    private fun thread(task: String, title: String) = ThreadRecord(task, "$task $title", Path.of("E:/p"), Instant.EPOCH)

    @Test
    fun `a question about deleting projects names every thread that would be stopped, and nothing without one`() {
        val threads = mapOf("f" to listOf(thread("T1", "Fix login"), thread("T2", "Add logs")), "g" to listOf(thread("T9", "Port")))
        assertEquals("\nIts running thread(s) are stopped: T1 Fix login, T2 Add logs, T9 Port. Their branches and worktrees stay.", threadsQuestion(threads))
        assertEquals("", threadsQuestion(emptyMap()))
    }
}
