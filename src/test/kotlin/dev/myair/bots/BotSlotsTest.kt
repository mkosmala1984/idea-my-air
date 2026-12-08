package dev.myair.bots

import dev.myair.store.BotConfig
import dev.myair.store.BotTrigger
import dev.myair.store.TriggerKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class BotSlotsTest {
    private val zone = ZoneId.of("UTC")
    private val weekdays = setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)

    @Test
    fun `intervalTimes generates ascending times within window`() {
        assertEquals(
            listOf(LocalTime.of(9, 0), LocalTime.of(11, 0), LocalTime.of(13, 0), LocalTime.of(15, 0), LocalTime.of(17, 0)),
            intervalTimes(LocalTime.of(9, 0), LocalTime.of(17, 0), 120),
        )
    }

    @Test
    fun `interval trigger computes latestSlot, nextSlot, and respects catch-up and since`() {
        // 2026-12-08 is a Tuesday.
        val trigger = BotTrigger(
            id = "TR1",
            name = "Workday check",
            prompt = "Check repo",
            kind = TriggerKind.INTERVAL,
            enabled = true,
            days = weekdays,
            everyMinutes = 120,
            from = LocalTime.of(9, 0),
            until = LocalTime.of(17, 0),
            since = Instant.parse("2026-12-08T08:00:00Z"),
        )
        val bot = BotConfig(enabled = true, triggers = listOf(trigger))
        val now = ZonedDateTime.of(2026, 12, 8, 11, 30, 0, 0, zone)

        assertEquals(ZonedDateTime.of(2026, 12, 8, 11, 0, 0, 0, zone), latestSlot(trigger, now))
        assertEquals(ZonedDateTime.of(2026, 12, 8, 13, 0, 0, 0, zone), nextSlot(trigger, now))
        assertEquals(ZonedDateTime.of(2026, 12, 8, 11, 0, 0, 0, zone), dueSlot(bot, trigger, now) { false })
        assertNull(dueSlot(bot, trigger, now) { true })
        // Paused bot fires nothing.
        assertNull(dueSlot(bot.copy(enabled = false), trigger, now) { false })
        // Outside catch-up window (> 2h after 17:00 slot): 20:00 is 3h after 17:00.
        val evening = ZonedDateTime.of(2026, 12, 8, 20, 0, 0, 0, zone)
        assertNull(dueSlot(bot, trigger, evening) { false })
        // Next slot after 17:00 on Tuesday is Wednesday 09:00.
        assertEquals(ZonedDateTime.of(2026, 12, 9, 9, 0, 0, 0, zone), nextSlot(trigger, evening))
    }

    @Test
    fun `weekly trigger respects since and catch-up window`() {
        val trigger = BotTrigger(
            id = "TR1",
            name = "Morning",
            prompt = "Digest",
            kind = TriggerKind.WEEKLY,
            enabled = true,
            days = setOf(DayOfWeek.TUESDAY),
            time = LocalTime.of(9, 0),
            since = Instant.parse("2026-12-08T09:00:00Z"),
        )
        val bot = BotConfig(enabled = true, triggers = listOf(trigger))
        val midDay = ZonedDateTime.of(2026, 12, 8, 14, 0, 0, 0, zone)
        assertEquals(ZonedDateTime.of(2026, 12, 8, 9, 0, 0, 0, zone), dueSlot(bot, trigger, midDay) { false })
        // Slot before since does not run.
        val editedLater = trigger.copy(since = Instant.parse("2026-12-08T09:01:00Z"))
        assertNull(dueSlot(bot, editedLater, midDay) { false })
    }

    @Test
    fun `manual trigger has no slots`() {
        val trigger = BotTrigger("TR1", "On demand", "Run", TriggerKind.MANUAL)
        val now = ZonedDateTime.of(2026, 12, 8, 12, 0, 0, 0, zone)
        assertNull(latestSlot(trigger, now))
        assertNull(nextSlot(trigger, now))
        assertNull(dueSlot(BotConfig(), trigger, now) { false })
        assertEquals("Manual", triggerScheduleText(trigger))
    }

    @Test
    fun `triggerScheduleText formats schedules readably`() {
        val interval = BotTrigger("TR1", "Check", "p", TriggerKind.INTERVAL, days = weekdays, everyMinutes = 120, from = LocalTime.of(9, 0), until = LocalTime.of(17, 0))
        assertEquals("Mon–Fri · every 2h (09:00–17:00)", triggerScheduleText(interval))
        val daily = BotTrigger("TR2", "Daily", "p", TriggerKind.WEEKLY, days = DayOfWeek.entries.toSet(), time = LocalTime.of(8, 30))
        assertEquals("Daily · 08:30", triggerScheduleText(daily))
    }
}
