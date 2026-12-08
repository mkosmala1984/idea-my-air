package dev.myair.bots

import dev.myair.store.BotConfig
import dev.myair.store.BotTrigger
import dev.myair.store.TriggerKind
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toKotlinDuration

/** Maximum catch-up window for a weekly trigger missed while no IDE ran. */
val WEEKLY_CATCH_UP: Duration = 12.hours

/** Maximum catch-up window for an interval trigger: at most one interval, capped at 2 hours so missed ticks never burst. */
fun catchUpFor(trigger: BotTrigger): Duration = when (trigger.kind) {
    TriggerKind.WEEKLY -> WEEKLY_CATCH_UP
    TriggerKind.INTERVAL -> minOf(checkNotNull(trigger.everyMinutes).minutes, 2.hours)
    TriggerKind.MANUAL -> Duration.ZERO
}

/**
 * The latest slot of [trigger] at or before [now] in [now]'s zone, or null for [TriggerKind.MANUAL].
 */
fun latestSlot(trigger: BotTrigger, now: ZonedDateTime): ZonedDateTime? = when (trigger.kind) {
    TriggerKind.MANUAL -> null
    TriggerKind.WEEKLY -> {
        val time = checkNotNull(trigger.time)
        (0 downTo -7).asSequence()
            .map { now.toLocalDate().plusDays(it.toLong()) }
            .filter { it.dayOfWeek in trigger.days }
            .map { ZonedDateTime.of(it, time, now.zone) }
            .firstOrNull { !it.isAfter(now) }
    }
    TriggerKind.INTERVAL -> {
        val step = checkNotNull(trigger.everyMinutes)
        val from = checkNotNull(trigger.from)
        val until = checkNotNull(trigger.until)
        (0 downTo -7).asSequence()
            .map { now.toLocalDate().plusDays(it.toLong()) }
            .filter { it.dayOfWeek in trigger.days }
            .flatMap { day -> intervalTimes(from, until, step).asReversed().asSequence().map { ZonedDateTime.of(day, it, now.zone) } }
            .firstOrNull { !it.isAfter(now) }
    }
}

/**
 * The first slot of [trigger] strictly after [now] in [now]'s zone, or null for [TriggerKind.MANUAL].
 */
fun nextSlot(trigger: BotTrigger, now: ZonedDateTime): ZonedDateTime? = when (trigger.kind) {
    TriggerKind.MANUAL -> null
    TriggerKind.WEEKLY -> {
        val time = checkNotNull(trigger.time)
        (0..7).asSequence()
            .map { now.toLocalDate().plusDays(it.toLong()) }
            .filter { it.dayOfWeek in trigger.days }
            .map { ZonedDateTime.of(it, time, now.zone) }
            .firstOrNull { it.isAfter(now) }
    }
    TriggerKind.INTERVAL -> {
        val step = checkNotNull(trigger.everyMinutes)
        val from = checkNotNull(trigger.from)
        val until = checkNotNull(trigger.until)
        (0..7).asSequence()
            .map { now.toLocalDate().plusDays(it.toLong()) }
            .filter { it.dayOfWeek in trigger.days }
            .flatMap { day -> intervalTimes(from, until, step).asSequence().map { ZonedDateTime.of(day, it, now.zone) } }
            .firstOrNull { it.isAfter(now) }
    }
}

/**
 * All local times within `[from, until]` stepping by [everyMinutes] minutes from [from], ascending.
 */
fun intervalTimes(from: LocalTime, until: LocalTime, everyMinutes: Int): List<LocalTime> {
    require(everyMinutes > 0) { "everyMinutes must be positive: $everyMinutes" }
    val startMin = from.hour * 60 + from.minute
    val endMin = until.hour * 60 + until.minute
    if (endMin < startMin) return emptyList()
    val result = ArrayList<LocalTime>()
    var m = startMin
    while (m <= endMin) {
        result += LocalTime.of(m / 60, m % 60)
        m += everyMinutes
    }
    return result
}

/**
 * The slot [trigger] of [bot] should run at [now]: its latest slot when both [bot] and [trigger] are enabled,
 * at or after [BotTrigger.since], within [catchUpFor], and not already [claimed].
 */
fun dueSlot(bot: BotConfig, trigger: BotTrigger, now: ZonedDateTime, claimed: (ZonedDateTime) -> Boolean): ZonedDateTime? {
    if (!bot.enabled || !trigger.enabled || trigger.kind == TriggerKind.MANUAL) return null
    val slot = latestSlot(trigger, now) ?: return null
    val age = java.time.Duration.between(slot, now).toKotlinDuration()
    return slot.takeIf { it.toInstant() >= trigger.since && age <= catchUpFor(trigger) && !claimed(it) }
}

/** Short human-readable description of [trigger]'s schedule, e.g. `"Mon–Fri · every 2h (09:00–18:00)"`. */
fun triggerScheduleText(trigger: BotTrigger): String = when (trigger.kind) {
    TriggerKind.MANUAL -> "Manual"
    TriggerKind.WEEKLY -> "${daysText(trigger.days)} · ${trigger.time}"
    TriggerKind.INTERVAL -> {
        val mins = checkNotNull(trigger.everyMinutes)
        val every = if (mins % 60 == 0) "${mins / 60}h" else "${mins}m"
        val window = if (trigger.from == LocalTime.of(0, 0) && trigger.until == LocalTime.of(23, 59)) "" else " (${trigger.from}–${trigger.until})"
        "${daysText(trigger.days)} · every $every$window"
    }
}

private val WEEKDAYS = setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)
private val ALL_DAYS = DayOfWeek.entries.toSet()

fun daysText(days: Set<DayOfWeek>): String = when (days) {
    ALL_DAYS -> "Daily"
    WEEKDAYS -> "Mon–Fri"
    else -> days.sorted().joinToString(", ") { it.name.take(3).lowercase().replaceFirstChar(Char::uppercase) }
}

/** Local date helper for consistent naming in tests and services. */
fun slotDate(slot: ZonedDateTime): LocalDate = slot.toLocalDate()
