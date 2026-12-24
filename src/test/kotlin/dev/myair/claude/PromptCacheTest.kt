package dev.myair.claude

import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PromptCacheTest {
    private val renewed = Instant.parse("2026-12-24T10:00:00Z")

    private fun session(lifetime: Long = 60, usage: SessionUsage = SessionUsage(apiCalls = 1, contextTokens = 90_000, cache = PromptCache(renewed, lifetime))) =
        ClaudeSession("s1", Path.of("/p"), "Title", Instant.EPOCH, emptyList(), emptyList(), model = "claude-opus-5-6", usage = usage)

    private fun ClaudeSession.after(time: Duration, working: Boolean = false, model: String? = null) = cacheState(this, working, model, renewed + time)
    private fun minutes(n: Long) = Duration.ofMinutes(n)

    @Test
    fun `the cache is hot, expiring for its last ten minutes, and cold at exactly sixty`() {
        val s = session()
        assertEquals(CacheLevel.HOT to minutes(60), s.after(minutes(0))!!.let { it.level to it.left })
        assertEquals(CacheLevel.HOT, s.after(minutes(50).minusMillis(1))!!.level)
        assertEquals(CacheLevel.EXPIRING to minutes(10), s.after(minutes(50))!!.let { it.level to it.left })
        assertEquals(CacheLevel.EXPIRING, s.after(minutes(60).minusMillis(1))!!.level)
        assertEquals(CacheLevel.COLD to ColdCause.EXPIRED, s.after(minutes(60))!!.let { it.level to it.cause })
    }

    @Test
    fun `a cache written for five minutes is cold after five`() {
        assertEquals(CacheLevel.EXPIRING, session(5).after(minutes(4))!!.level)
        assertEquals(ColdCause.EXPIRED, session(5).after(minutes(5))!!.cause)
    }

    @Test
    fun `while claude works the cache is hot without a countdown`() {
        assertEquals(CacheState(CacheLevel.HOT, PromptCache(renewed, 60)), session().after(minutes(70), working = true))
    }

    @Test
    fun `a compaction makes the cache cold before it expires`() {
        val s = session().let { it.copy(usage = it.usage!!.copy(compactedSinceLastReply = true)) }
        assertEquals(ColdCause.COMPACTED, s.after(minutes(1))!!.cause)
    }

    @Test
    fun `another model than the last reply's makes the cache cold`() {
        val s = session()
        assertEquals(ColdCause.MODEL_CHANGED, s.after(minutes(1), model = "claude-sonnet-5-6")!!.cause)
        assertEquals(ColdCause.MODEL_CHANGED, s.copy(usage = s.usage!!.copy(modelSet = "`Opus 5.5` and saved as your default")).after(minutes(1))!!.cause)
        for (same in listOf("claude-opus-5-6[1m]", "opus", "opusplan", null)) assertEquals(CacheLevel.HOT, s.after(minutes(1), model = same)!!.level, "$same")
        assertEquals(CacheLevel.HOT, s.copy(usage = s.usage.copy(modelSet = "`opus (claude-opus-5-6)`")).after(minutes(1))!!.level)
    }

    @Test
    fun `model names of claude's ids and menus are read alike`() {
        assertEquals("haiku-4-5", modelVersion("claude-haiku-4-5-20251001"))
        assertEquals("opus-5", modelVersion("claude-opus-5"))
        assertEquals("opus-4", modelVersion("claude-opus-4-20250514"))
        assertEquals("fable-5-1", modelVersion("Fable 5.1"))
        assertNull(modelVersion("default"))
    }

    @Test
    fun `without a reply that used a cache nothing is known`() {
        assertNull(cacheState(session().copy(usage = null), true, null, renewed))
        assertNull(session(usage = SessionUsage(compactions = 1, compactedSinceLastReply = true)).after(minutes(1)))
    }
}
