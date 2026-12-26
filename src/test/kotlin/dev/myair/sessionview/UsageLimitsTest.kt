package dev.myair.sessionview

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CompletableFuture
import kotlin.io.path.readLines
import kotlin.io.path.toPath
import kotlin.test.assertEquals
import kotlin.test.assertNull

private val FIVE_HOUR_RESET = Instant.parse("2026-12-25T12:20:00Z")
private val WEEK_RESET = Instant.parse("2027-01-01T03:00:00Z")

/** On answers recorded from claude 2.1.358. */
class UsageLimitsTest {
    private val now = Instant.parse("2026-12-25T09:00:00Z")

    private fun changed(line: JsonObject, change: JsonObject.() -> Unit) = line.deepCopy().apply(change)

    @Test fun `the windows of a plan come with whole percent, their resets and the limits of single models`() = assertEquals(
        UsageLimits(LimitWindow(8, FIVE_HOUR_RESET), LimitWindow(1, WEEK_RESET), listOf(ModelLimit("Fable", LimitWindow(0, WEEK_RESET))), now),
        UsageLimits.ofUsage(recorded("plan"), now),
    )

    @Test fun `the same is read from an answer claude made of response headers alone`() = assertEquals(
        UsageLimits(LimitWindow(8, FIVE_HOUR_RESET), LimitWindow(1, WEEK_RESET), emptyList(), now), UsageLimits.ofUsage(recorded("from-headers"), now),
    )

    @Test fun `an account without limits has none, not zero`() = assertNull(UsageLimits.ofUsage(recorded("api-key"), now))

    @Test fun `only a limit claude calls reached reads 100`() {
        fun used(utilization: Int, precise: Double) = UsageLimits.ofUsage(
            changed(recorded("plan")) { obj("rate_limits")!!.obj("five_hour")!!.apply { addProperty("utilization", utilization); addProperty("utilization_precise", precise) } }, now,
        )!!.fiveHour!!.used
        assertEquals(listOf(99, 100), listOf(used(99, 99.8), used(100, 99.8)))
    }

    @Test fun `a window claude does not know is left out`() {
        val limits = UsageLimits.ofUsage(changed(recorded("plan")) { obj("rate_limits")!!.add("five_hour", null) }, now)!!
        assertEquals(null to 1, limits.fiveHour to limits.week?.used)
    }

    @Test fun `an event brings both windows and keeps what it does not tell`() {
        val before = UsageLimits(LimitWindow(3, FIVE_HOUR_RESET), null, listOf(ModelLimit("Fable", LimitWindow(5, WEEK_RESET))), Instant.EPOCH)
        assertEquals(UsageLimits(LimitWindow(8, FIVE_HOUR_RESET), LimitWindow(1, WEEK_RESET), before.models, now), UsageLimits.ofEvent(recorded("event"), before, now))
    }

    @Test fun `an event that refuses says the limit is reached, also without the windows`() {
        val refused = changed(recorded("event")) { obj("rate_limit_info")!!.apply { addProperty("status", "rejected"); remove("unifiedWindows") } }
        assertEquals(UsageLimits(LimitWindow(100, FIVE_HOUR_RESET), null, emptyList(), now), UsageLimits.ofEvent(refused, null, now))
    }

    @Test fun `what cannot be read throws`() {
        assertThrows<IllegalStateException> { UsageLimits.ofUsage(json(), now) }
        assertThrows<IllegalStateException> { UsageLimits.ofUsage(json("rate_limits_available" to true, "rate_limits" to json("five_hour" to "8%")), now) }
        assertThrows<IllegalStateException> { UsageLimits.ofEvent(json("type" to "rate_limit_event"), null, now) }
    }
}

class AccountLimitsTest {
    private var now = Instant.parse("2026-12-25T09:00:00Z")
    private val clock = object : Clock() {
        override fun instant() = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId) = this
    }
    private val problems = ArrayList<String>()
    private val limits = AccountLimits({ problem, _ -> problems += problem }, clock)
    private val questions = ArrayList<CompletableFuture<JsonObject>>()
    private val ask = { CompletableFuture<JsonObject>().also { questions += it } }

    private fun answered(answer: JsonObject = recorded("plan")) {
        limits.refresh(ask = ask)
        questions.last().complete(answer)
        now += AccountLimits.EVERY
    }

    @Test fun `views that come at once ask one question and all hear the answer`() {
        val heard = ArrayList<Int?>()
        repeat(3) { limits.listen { heard += limits.told?.fiveHour?.used } }
        repeat(3) { limits.refresh(ask = ask) }
        questions.single().complete(recorded("plan"))
        assertEquals(listOf<Int?>(8, 8, 8), heard)
        limits.refresh(ask = ask)
        assertEquals(1, questions.size, "asked again within the minute")
        now += AccountLimits.EVERY
        limits.refresh(ask = ask)
        assertEquals(2, questions.size)
    }

    @Test fun `a turn that ends too early to ask again is made up for once`() {
        answered()
        limits.askIfDue(ask)
        assertEquals(1, questions.size, "nothing was due")
        limits.refresh(ask = ask)
        limits.refresh(changed = true, ask = ask)
        limits.askIfDue(ask)
        assertEquals(2, questions.size)
        now += AccountLimits.EVERY
        repeat(2) { limits.askIfDue(ask) }
        assertEquals(3, questions.size)
    }

    @Test fun `a window that is over is due`() {
        answered()
        now = FIVE_HOUR_RESET
        assertEquals(null to 1, limits.told!!.at(now).let { it.fiveHour to it.week?.used })
        limits.askIfDue(ask)
        assertEquals(2, questions.size)
    }

    @Test fun `an answer that fails or has no limits takes the old numbers away`() {
        answered()
        answered(recorded("api-key"))
        assertNull(limits.told)
        answered()
        limits.refresh(ask = ask)
        questions.last().completeExceptionally(ControlRequestFailed("no"))
        assertNull(limits.told)
        assertEquals(emptyList(), problems)
    }

    @Test fun `a session closed before it answered leaves the numbers and the next one asks at once`() {
        answered()
        limits.refresh(ask = ask)
        questions.last().completeExceptionally(ClaudeEnded("closed"))
        assertEquals(8, limits.told?.fiveHour?.used)
        limits.refresh(ask = ask)
        assertEquals(3, questions.size)
    }

    @Test fun `a malformed answer is reported once and shows nothing`() {
        answered()
        repeat(2) { answered(json("rate_limits_available" to "yes")) }
        limits.event(json("type" to "rate_limit_event"))
        assertEquals(1, problems.size)
        assertNull(limits.told)
    }

    @Test fun `an event counts as it comes, without a question`() {
        limits.event(recorded("event"))
        assertEquals(8 to 1, limits.told?.fiveHour?.used to limits.told?.week?.used)
        assertEquals(0, questions.size)
    }
}

private fun recorded(name: String): JsonObject = checkNotNull(UsageLimitsTest::class.java.getResource("/sessionview/usage-limits.jsonl")).toURI().toPath().readLines()
    .map { JsonParser.parseString(it).asJsonObject }.first { it.string("name") == name }.obj("line")!!
