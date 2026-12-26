package dev.myair.sessionview

import com.google.gson.JsonObject
import java.time.Instant
import java.time.OffsetDateTime
import kotlin.math.roundToInt

/** A window of a usage limit: [used] of it in whole percent, 100 only when claude calls it reached. [resets] is null for one that has not begun. */
data class LimitWindow(val used: Int, val resets: Instant?) {
    init {
        require(used in 0..100) { "$used% of a limit" }
    }

    /** Whether the window went on past [now]: after its reset nothing is known of the next one. */
    fun isOver(now: Instant): Boolean = resets != null && resets <= now
}

/** The weekly limit one model has to itself, under the name claude gives it. */
data class ModelLimit(val model: String, val window: LimitWindow)

/** How much of its limits an account has used, as claude told at [read]. A window claude did not tell of is null. */
data class UsageLimits(val fiveHour: LimitWindow?, val week: LimitWindow?, val models: List<ModelLimit>, val read: Instant) {
    /** Without the windows that are over at [now]. */
    fun at(now: Instant) = copy(
        fiveHour = fiveHour?.takeUnless { it.isOver(now) }, week = week?.takeUnless { it.isOver(now) }, models = models.filterNot { it.window.isOver(now) },
    )

    /** When the first of the windows is over. */
    val nextReset: Instant? get() = (listOf(fiveHour, week) + models.map { it.window }).mapNotNull { it?.resets }.minOrNull()

    companion object {
        /** The answer to `get_usage`; null when claude knows no limits of the account, as with an API key. Throws on one it cannot read. */
        fun ofUsage(response: JsonObject, now: Instant): UsageLimits? {
            val available = response["rate_limits_available"]
            check(available != null && available.isJsonPrimitive && available.asJsonPrimitive.isBoolean) { "get_usage without rate_limits_available" }
            if (!available.asBoolean) return null
            val limits = response.part("rate_limits") ?: return null
            val named = limits.objects("model_scoped").mapNotNull { scoped -> usageWindow(scoped)?.let { ModelLimit(scoped.required("display_name"), it) } }
            val own = listOf("Opus" to "seven_day_opus", "Sonnet" to "seven_day_sonnet")
                .filter { (model, _) -> named.none { it.model == model } }
                .mapNotNull { (model, key) -> limits.part(key)?.let(::usageWindow)?.let { ModelLimit(model, it) } }
            return UsageLimits(limits.part("five_hour")?.let(::usageWindow), limits.part("seven_day")?.let(::usageWindow), named + own, now)
        }

        /** What a `rate_limit_event` adds to [before]; it tells nothing of the limits of single models. Throws on one it cannot read. */
        fun ofEvent(line: JsonObject, before: UsageLimits?, now: Instant): UsageLimits? {
            val info = checkNotNull(line.part("rate_limit_info")) { "rate_limit_event without rate_limit_info" }
            val windows = info.part("unifiedWindows")
            fun window(key: String): LimitWindow? {
                val refused = info.string("status") == "rejected" && info.string("rateLimitType") == key
                val window = windows?.part(key) ?: info.takeIf { it.string("rateLimitType") == key } ?: return null
                val reached = refused || window.string("status") == "rejected"
                val part = window.number("utilization") ?: if (reached) 1.0 else return null
                val used = percent(part * 100, reached || part >= 1)
                return LimitWindow(used, window.number("resetsAt")?.let { Instant.ofEpochSecond(it.toLong()) })
            }
            val fiveHour = window("five_hour")
            val week = window("seven_day")
            if (fiveHour == null && week == null) return before
            return UsageLimits(fiveHour ?: before?.fiveHour, week ?: before?.week, before?.models.orEmpty(), now)
        }

        /** `utilization` is rounded up, so 1.2% is 2 there and 1 in an event; only it tells that the limit is reached. */
        private fun usageWindow(window: JsonObject): LimitWindow? {
            val used = window.number("utilization") ?: return null
            return LimitWindow(percent(window.number("utilization_precise") ?: used, used >= 100), window.string("resets_at")?.let { OffsetDateTime.parse(it).toInstant() })
        }

        /** A limit that is only nearly [reached] never reads 100. */
        private fun percent(used: Double, reached: Boolean): Int {
            check(used >= 0) { "a limit used to $used%" }
            return if (reached) 100 else used.roundToInt().coerceAtMost(99)
        }

        /** Null when [name] is missing or null, which claude writes for what it does not know. */
        private fun JsonObject.part(name: String): JsonObject? = this[name]?.takeUnless { it.isJsonNull }?.let {
            check(it.isJsonObject) { "$name is no object: ${it.toString().take(100)}" }
            it.asJsonObject
        }

        private fun JsonObject.number(name: String): Double? = this[name]?.takeUnless { it.isJsonNull }?.let {
            check(it.isJsonPrimitive && it.asJsonPrimitive.isNumber) { "$name is no number: ${it.toString().take(100)}" }
            it.asDouble
        }
    }
}
