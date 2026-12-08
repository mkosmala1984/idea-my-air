package dev.myair.claude

import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TokenUsageTest {
    private fun session(model: String?, usage: SessionUsage?, background: List<BackgroundTask> = emptyList()) =
        ClaudeSession("s1", Path.of("/p"), "Title", Instant.EPOCH, emptyList(), emptyList(), model = model, usage = usage, background = background)

    @Test
    fun `context window defaults to 450k, uses 200k for haiku, 1M for explicit 1m or observed usage above 450k`() {
        assertEquals(ContextWindow(450_000L), contextWindowFor("claude-opus-4-6", 120_000L))
        assertEquals(ContextWindow(450_000L), contextWindowFor("claude-sonnet-4-6", 450_000L))
        assertEquals(ContextWindow(450_000L), contextWindowFor(null, 50_000L))
        assertEquals(ContextWindow(200_000L), contextWindowFor("claude-haiku-4-5-20251001", 80_000L))
        assertEquals(ContextWindow(1_000_000L, explicit1m = true), contextWindowFor("claude-opus-4-6[1m]", 100_000L))
        assertEquals(ContextWindow(1_000_000L, explicit1m = true), contextWindowFor("claude-sonnet-4-6[1M]", 100_000L))
        assertEquals(ContextWindow(1_000_000L, inferred1m = true), contextWindowFor("claude-opus-4-6", 460_000L))
    }

    @Test
    fun `context levels warn at 65 percent and 80 percent, and reset to normal right after compaction`() {
        val w450 = ContextWindow(450_000L)
        assertEquals(ContextLevel.NORMAL, contextLevelFor(200_000L, w450, false))
        assertEquals(ContextLevel.HIGH, contextLevelFor(300_000L, w450, false)) // 67%
        assertEquals(ContextLevel.CRITICAL, contextLevelFor(365_000L, w450, false)) // 81%
        assertEquals(ContextLevel.NORMAL, contextLevelFor(365_000L, w450, compactedSinceLastReply = true))

        val w1m = ContextWindow(1_000_000L, explicit1m = true)
        assertEquals(ContextLevel.NORMAL, contextLevelFor(300_000L, w1m, false))
        assertEquals(ContextLevel.HIGH, contextLevelFor(460_000L, w1m, false)) // >= 450k heavy context
        assertEquals(ContextLevel.CRITICAL, contextLevelFor(820_000L, w1m, false))
    }

    @Test
    fun `cost estimation prices input, output, 5m and 1h cache writes, and cache reads per model family`() {
        val usage = SessionUsage(
            inputTokens = 1_000_000L,
            cacheCreation5mTokens = 1_000_000L,
            cacheCreation1hTokens = 1_000_000L,
            cacheReadTokens = 1_000_000L,
            outputTokens = 1_000_000L,
            apiCalls = 5,
            contextTokens = 100_000L,
        )
        // Opus 4.6: 5 + 6.25 + 10 + 0.5 + 25 = 46.75
        assertEquals(46.75, estimateCostUsd("claude-opus-4-6", usage)!!, 0.001)
        // Sonnet 4.6: 3 + 3.75 + 6 + 0.3 + 15 = 28.05
        assertEquals(28.05, estimateCostUsd("claude-sonnet-4-6[1m]", usage)!!, 0.001)
        // Haiku 4.5: 1 + 1.25 + 2 + 0.1 + 5 = 9.35
        assertEquals(9.35, estimateCostUsd("claude-haiku-4-5", usage)!!, 0.001)
        // Legacy Opus 4.1: 15 + 18.75 + 30 + 1.5 + 75 = 140.25
        assertEquals(140.25, estimateCostUsd("claude-opus-4-1-20250805", usage)!!, 0.001)
        assertNull(estimateCostUsd("my-local-model", usage))
        assertNull(estimateCostUsd(null, usage))
    }

    @Test
    fun `contextMeter summarizes fill, cache hit ratio, cost and subagent tokens`() {
        assertNull(contextMeter(session("claude-opus-4-6", null)))
        assertNull(contextMeter(session("claude-opus-4-6", SessionUsage())))

        val usage = SessionUsage(
            inputTokens = 10_000L,
            cacheCreation5mTokens = 40_000L,
            cacheReadTokens = 950_000L,
            outputTokens = 20_000L,
            apiCalls = 12,
            contextTokens = 315_000L,
            compactions = 1,
            lastCompactionPreTokens = 380_000L,
        )
        val bg = listOf(
            BackgroundTask("a1", BackgroundTask.Kind.AGENT, "review", Instant.EPOCH, usage = BackgroundTask.Usage(120_000L, 10, null)),
            BackgroundTask("w1", BackgroundTask.Kind.WORKFLOW, "wf", Instant.EPOCH, usage = BackgroundTask.Usage(30_000L, 4, null)),
        )
        val s = session("claude-opus-4-6", usage, bg)
        val meter = assertNotNull(contextMeter(s))
        assertEquals(315_000L, meter.contextTokens)
        assertEquals(450_000L, meter.window.capacity)
        assertEquals(70, meter.percent)
        assertEquals(ContextLevel.HIGH, meter.level)
        assertEquals(95, meter.cacheHitPercent)
        assertEquals(1, meter.compactions)
        assertEquals(380_000L, meter.lastCompactionPreTokens)
        assertFalse(meter.compactedSinceLastReply)
        assertTrue(meter.estimatedCostUsd!! > 0.0)
        assertEquals(150_000L, subagentTokens(s))
    }

    @Test
    fun `formatTokens and formatUsd render compact human readable values`() {
        assertEquals("950", formatTokens(950))
        assertEquals("42k", formatTokens(42_100))
        assertEquals("450k", formatTokens(450_000))
        assertEquals("1M", formatTokens(1_000_000))
        assertEquals("1.4M", formatTokens(1_420_000))

        assertEquals("~$0.00", formatUsd(0.0))
        assertEquals("<$0.01", formatUsd(0.002))
        assertEquals("~$1.48", formatUsd(1.481))
    }

    @Test
    fun `mcpToolCounts counts tools per server excluding auth-only servers`() {
        val tools = listOf(
            "mcp__idea__read_file",
            "mcp__idea__search_text",
            "mcp__atlassian__getJiraIssue",
            "mcp__slack__authenticate",
            "mcp__slack__complete_authentication",
        )
        assertEquals(mapOf("atlassian" to 1, "idea" to 2), mcpToolCounts(tools))
    }
}
