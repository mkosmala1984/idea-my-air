package dev.myair.projects

import dev.myair.store.ClaudeProject
import dev.myair.store.ProjectNote
import dev.myair.store.ThreadRecord
import dev.myair.store.ThreadStartMode
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Instant

class ProjectPromptsTest {
    private val notes = listOf(ProjectNote("retry-limits", "How often the client retries", "Twice."), ProjectNote("api-quirks", "Dates are local", "Yes."))
    private val memory = Path.of("E:/m/memory")
    private val thread = ThreadRecord("T8", "T8 Fix", Path.of("E:/p"), Instant.EPOCH, Path.of("E:/w"), "T8-fix", "main")
    private val index = "- [api-quirks](api-quirks.md): Dates are local\n- [retry-limits](retry-limits.md): How often the client retries\n"

    @Test
    fun `the coordinator and every thread get the memory index and where the notes lie`() {
        for (prompt in listOf(coordinatorPrompt("my/app", ClaudeProject(), notes, memory), threadPrompt("my/app", thread, notes, memory))) {
            assertTrue(index in prompt && "$memory" in prompt, prompt)
        }
        assertTrue("No notes yet." in threadPrompt("my/app", thread, emptyList(), memory))
    }

    @Test
    fun `a coordinator asks before it starts threads only in a project that proposes them`() {
        assertTrue("Start threads yourself" in coordinatorPrompt("my/app", ClaudeProject(), notes, memory))
        val proposing = coordinatorPrompt("my/app", ClaudeProject(start = ThreadStartMode.PROPOSE, maxThreads = 5), notes, memory)
        assertFalse("Start threads yourself" in proposing)
        assertTrue("user_approved true only for those the user agreed to" in proposing && "At most 5 threads" in proposing)
    }

    @Test
    fun `a thread knows its branch, or that it shares the directory`() {
        assertTrue("on branch T8-fix, made off main" in threadPrompt("my/app", thread, notes, memory))
        val shared = threadPrompt("my/app", ThreadRecord("T8", "T8 Fix", Path.of("E:/p"), Instant.EPOCH), notes, memory)
        assertTrue("no git repository here" in shared && "worktree" !in shared)
    }
}
