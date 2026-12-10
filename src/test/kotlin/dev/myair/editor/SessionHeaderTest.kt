package dev.myair.editor

import dev.myair.claude.Brief
import dev.myair.claude.BriefTask
import dev.myair.claude.ClaudeSession
import dev.myair.claude.TaskStatus
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SessionHeaderTest {
    private val tasks = listOf(BriefTask("a", TaskStatus.COMPLETED), BriefTask("b", TaskStatus.IN_PROGRESS), BriefTask("c", TaskStatus.PENDING))
    private val project = Path.of("/my-air")

    private fun session(brief: Brief?) =
        ClaudeSession("s1", Path.of("/my-air/.claude/worktrees/x"), "Title", Instant.EPOCH, emptyList(), emptyList(), brief, project = project)

    @Test
    fun `the header names the title, the project, the branch, the goal and the task count`() {
        assertEquals(HeaderText("Title", project, "main", "Goal", "1/3", null), headerText(session(Brief("Goal", tasks)), "main"))
    }

    @Test
    fun `a plan without a goal says its task in progress`() {
        assertEquals(HeaderText("Title", project, null, "b", "1/3", null), headerText(session(Brief(null, tasks)), null))
    }

    @Test
    fun `a session without a brief says only where it works`() {
        assertEquals(HeaderText("Title", project, "main", null, null, null), headerText(session(null), "main"))
    }

    @Test
    fun `header carries the profile`() {
        assertEquals("work", headerText(session(null).copy(profile = "work"), null).profile)
        assertNull(headerText(session(null), null).profile)
    }

    @Test
    fun `header meter formats fill percentage, warning levels and compacted state`() {
        assertNull(headerMeter(session(null)))

        val normal = session(null).copy(
            model = "claude-opus-4-6",
            usage = dev.myair.claude.SessionUsage(inputTokens = 10_000, cacheReadTokens = 80_000, outputTokens = 2_000, apiCalls = 3, contextTokens = 90_000),
        )
        val normalMeter = headerMeter(normal)!!
        assertEquals("90k/450k (20%)", normalMeter.text)
        assertEquals(dev.myair.claude.ContextLevel.NORMAL, normalMeter.level)
        assert("Cache hit: 89%" in normalMeter.tooltip)

        val critical = normal.copy(usage = normal.usage!!.copy(contextTokens = 380_000))
        val critMeter = headerMeter(critical)!!
        assertEquals("⚠ 380k/450k (84%)", critMeter.text)
        assertEquals(dev.myair.claude.ContextLevel.CRITICAL, critMeter.level)
        assert("Distill &amp; Continue" in critMeter.tooltip)

        val compacted = normal.copy(usage = normal.usage.copy(compactions = 1, lastCompactionPreTokens = 390_000, compactedSinceLastReply = true))
        val compactMeter = headerMeter(compacted)!!
        assertEquals("Compacted · 450k", compactMeter.text)
        assertEquals(dev.myair.claude.ContextLevel.NORMAL, compactMeter.level)
    }

    @Test
    fun `newSessionHereArgs adds --effort for low, medium and high and omits it for null`() {
        assertEquals(listOf("low", "medium", "high"), NEW_SESSION_HERE_EFFORTS)
        assertEquals(emptyList(), newSessionHereArgs(null))
        assertEquals(listOf("--effort", "low"), newSessionHereArgs("low"))
        assertEquals(listOf("--effort", "medium"), newSessionHereArgs("medium"))
        assertEquals(listOf("--effort", "high"), newSessionHereArgs("high"))
        assertThrows<IllegalArgumentException> { newSessionHereArgs("xhigh") }
        assertThrows<IllegalArgumentException> { newSessionHereArgs("") }
    }

    @Test
    fun `sessionReference formats title and session id and normalizes whitespace`() {
        assertEquals("Fix auth bug (abc-123)", sessionReference("abc-123", "Fix auth bug"))
        assertEquals("Fix auth bug (abc-123)", sessionReference("abc-123", "  Fix\n  auth\tbug  "))
        assertEquals("abc-123", sessionReference("abc-123", "   "))
    }
}
