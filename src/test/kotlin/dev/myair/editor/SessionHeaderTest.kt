package dev.myair.editor

import dev.myair.claude.Brief
import dev.myair.claude.BriefTask
import dev.myair.claude.ClaudeSession
import dev.myair.claude.ContextLevel
import dev.myair.claude.PromptCache
import dev.myair.claude.SessionUsage
import dev.myair.claude.TaskStatus
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SessionHeaderTest {
    private val tasks = listOf(BriefTask("a", TaskStatus.COMPLETED), BriefTask("b", TaskStatus.IN_PROGRESS), BriefTask("c", TaskStatus.PENDING))
    private val project = Path.of("/my-air")
    private val workDir = Path.of("/my-air/.claude/worktrees/x")

    private fun session(brief: Brief?) =
        ClaudeSession("s1", workDir, "Title", Instant.EPOCH, emptyList(), emptyList(), brief, project = project)

    @Test
    fun `the header names the title, the project, where the session works, the branch, the goal and the task count`() {
        assertEquals(HeaderText("Title", project, workDir, "main", "Goal", "1/3", null), headerText(session(Brief("Goal", tasks)), "main"))
    }

    @Test
    fun `a plan without a goal says its task in progress`() {
        assertEquals(HeaderText("Title", project, workDir, null, "b", "1/3", null), headerText(session(Brief(null, tasks)), null))
    }

    @Test
    fun `a session without a brief says only where it works`() {
        assertEquals(HeaderText("Title", project, workDir, "main", null, null, null), headerText(session(null), "main"))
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

    private fun cacheAfter(time: Duration, working: Boolean = false, change: (SessionUsage) -> SessionUsage = { it }): HeaderCache? {
        val renewed = Instant.parse("2026-12-24T10:00:00Z")
        val usage = SessionUsage(apiCalls = 1, contextTokens = 196_000, cache = PromptCache(renewed, 60))
        return headerCache(session(null).copy(model = "claude-opus-5-6", usage = change(usage)), working, null, renewed + time, ZoneOffset.UTC)
    }

    @Test
    fun `the cache badge counts minutes down, warns in the last ten and ends cold`() {
        fun shown(seconds: Long) = cacheAfter(Duration.ofSeconds(seconds))!!.let { it.badge.text to it.badge.level }
        assertEquals("Cache 60m" to ContextLevel.NORMAL, shown(0))
        assertEquals("Cache 42m" to ContextLevel.NORMAL, shown(17 * 60 + 30))
        assertEquals("⚠ Cache 10m" to ContextLevel.HIGH, shown(50 * 60))
        assertEquals("⚠ Cache <1m" to ContextLevel.HIGH, shown(3599))
        assertEquals("Cache cold" to ContextLevel.NORMAL, shown(3600))
        assertNull(headerCache(session(null), true, null, Instant.EPOCH))
    }

    @Test
    fun `the cache badge changes just after the full minute, and not by itself while claude works or once cold`() {
        val first = cacheAfter(Duration.ofSeconds(17 * 60 + 30))!!
        assertEquals(Duration.ofMillis(30_001), first.changesIn)
        assertEquals("Cache 41m", cacheAfter(Duration.ofSeconds(17 * 60 + 30) + first.changesIn!!)!!.badge.text)
        assertEquals("Cache hot" to null, cacheAfter(Duration.ofMinutes(5), working = true)!!.let { it.badge.text to it.changesIn })
        assertNull(cacheAfter(Duration.ofMinutes(60))!!.changesIn)
    }

    @Test
    fun `the cache tooltip tells the times, the lifetime and what a cold cache costs in tokens`() {
        assertEquals(
            "<html>Prompt cache: hot, 42m left<br>Last request: 10:00<br>Expires: 11:00<br>Lifetime: 1 hour from the start of the last request<br>" +
                "Once it is cold, the next message reads the whole context (196k tokens) anew, which counts more towards the usage limit.</html>",
            cacheAfter(Duration.ofMinutes(18))!!.badge.tooltip,
        )
        val nextDay = cacheAfter(Duration.ofHours(20))!!.badge.tooltip
        assert("cold, expired Dec 24, 11:00" in nextDay && "The next message reads the whole context (196k tokens) anew" in nextDay) { nextDay }
        assert("was compacted" in cacheAfter(Duration.ofMinutes(1)) { it.copy(compactedSinceLastReply = true) }!!.badge.tooltip)
        assert("the model was changed" in cacheAfter(Duration.ofMinutes(1)) { it.copy(modelSet = "Sonnet 5.6") }!!.badge.tooltip)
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
