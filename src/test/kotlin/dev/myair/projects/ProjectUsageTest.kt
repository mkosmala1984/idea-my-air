package dev.myair.projects

import dev.myair.claude.BackgroundTask
import dev.myair.claude.ClaudeSession
import dev.myair.claude.SessionUsage
import dev.myair.store.ThreadRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Instant

class ProjectUsageTest {
    private val usage = SessionUsage(inputTokens = 1_000, cacheCreation5mTokens = 100_000, cacheCreation1hTokens = 100_000, cacheReadTokens = 2_000_000, outputTokens = 99_000, apiCalls = 3)

    private fun session(id: String, usage: SessionUsage? = this.usage, model: String? = "claude-opus-5-6", background: List<BackgroundTask> = emptyList()) =
        ClaudeSession(id, Path.of("/p"), "t", Instant.EPOCH, emptyList(), emptyList(), model = model, usage = usage, background = background)

    @Test
    fun `a project's usage adds up every kind of token of its sessions and their cost`() {
        val total = checkNotNull(usageOf(listOf(session("a"), session("b"), session("silent", usage = null), session("compacted", SessionUsage(compactions = 1), model = null))))
        assertEquals(4_600_000, total.tokens)
        // Per session: input 0.005, cache writes 0.625 and 1, cache read 1, output 2.475.
        assertEquals("4.6M tokens · ~\$10.21", total.summary)
        assertEquals(listOf("2 sessions", "Input 2k", "Output 198k", "Cache read 4M", "Cache write 400k", "The cost is what the API would charge"), total.details)
        assertNull(usageOf(listOf(session("silent", usage = null))))
    }

    @Test
    fun `no cost is shown when the price of one model is unknown`() {
        val total = checkNotNull(usageOf(listOf(session("a"), session("b", model = "local"))))
        assertEquals("4.6M tokens", total.summary)
    }

    @Test
    fun `background agents are named apart from the total`() {
        val agent = BackgroundTask("a1", BackgroundTask.Kind.AGENT, "review", Instant.EPOCH, usage = BackgroundTask.Usage(120_000, 10, null))
        val total = checkNotNull(usageOf(listOf(session("a", background = listOf(agent)))))
        assertEquals(2_300_000, total.tokens)
        assertEquals("Background agents 120k, not in the total", total.details[5])
    }

    @Test
    fun `a session that belongs to the project in several ways counts once`() {
        val thread = ThreadRow(ThreadView(ThreadRecord("T1", "T1 x", Path.of("E:/p"), Instant.EPOCH, session = "thread"), ThreadState.IDLE, null), "x", null, Instant.EPOCH)
        val starting = ThreadRow(ThreadView(ThreadRecord("T2", "T2 y", Path.of("E:/p"), Instant.EPOCH), ThreadState.STARTING, null), "y", null, Instant.EPOCH)
        assertEquals(setOf("boss", "thread", "filed", "worker"), projectSessions("boss", listOf(thread, starting), listOf("boss", "thread", "filed"), listOf(session("worker"), session("thread"))))
    }
}
