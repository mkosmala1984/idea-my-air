package dev.myair.claude

import java.util.Locale
import kotlin.math.roundToInt

/** Default practical context window capacity (450k tokens) for standard Claude models without an explicit `[1m]` suffix. */
const val DEFAULT_CONTEXT_WINDOW = 450_000L

/** Context window capacity for Haiku models. */
const val HAIKU_CONTEXT_WINDOW = 200_000L

/** Extended 1M context window capacity (`[1m]` suffix or observed usage above [DEFAULT_CONTEXT_WINDOW]). */
const val EXTENDED_CONTEXT_WINDOW = 1_000_000L

/** Context fill percentage at which the meter warns about heavy context / rising cost. */
const val HIGH_CONTEXT_PERCENT = 65

/** Context fill percentage at which the meter warns about imminent auto-compaction. */
const val CRITICAL_CONTEXT_PERCENT = 80

/**
 * Aggregated main-conversation token usage read incrementally from a session's `.jsonl` transcript.
 * Cumulative counters exclude sidechain, meta, `<synthetic>`, and API error lines; streaming chunks sharing a
 * `message.id` are deduplicated last-write-wins. [contextTokens] is the prompt size
 * (`input + cache_creation + cache_read`) of the latest valid main-conversation assistant reply.
 */
data class SessionUsage(
    val inputTokens: Long = 0L,
    val cacheCreation5mTokens: Long = 0L,
    val cacheCreation1hTokens: Long = 0L,
    val cacheReadTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val apiCalls: Int = 0,
    val contextTokens: Long = 0L,
    val compactions: Int = 0,
    val lastCompactionPreTokens: Long? = null,
    val compactedSinceLastReply: Boolean = false,
    /** Null before a reply told of a cache and its lifetime. */
    val cache: PromptCache? = null,
    /** The model a `/model` since the last reply set, in claude's words. */
    val modelSet: String? = null,
) {
    /** Total tokens written to prompt cache (5-minute + 1-hour TTL). */
    val cacheCreationTokens: Long get() = cacheCreation5mTokens + cacheCreation1hTokens

    /** Total prompt tokens across all API calls (uncached input + cache writes + cache reads). */
    val totalPromptTokens: Long get() = inputTokens + cacheCreationTokens + cacheReadTokens

    /** Share of prompt tokens served from cache (`0.0..1.0`), or null before any prompt tokens were counted. */
    val cacheHitRatio: Double? get() = if (totalPromptTokens == 0L) null else cacheReadTokens.toDouble() / totalPromptTokens

    /** [cacheHitRatio] rounded to a whole percentage (`0..100`), or null when unknown. */
    val cacheHitPercent: Int? get() = cacheHitRatio?.let { (it * 100.0).roundToInt().coerceIn(0, 100) }

    /** Whether any assistant usage or compaction event was recorded. */
    val hasActivity: Boolean get() = apiCalls > 0 || compactions > 0
}

/** Warning level of a session's current context window fill. */
enum class ContextLevel { NORMAL, HIGH, CRITICAL }

/** Active context window capacity resolved for a session's model and observed prompt size. */
data class ContextWindow(
    val capacity: Long,
    val explicit1m: Boolean = false,
    val inferred1m: Boolean = false,
)

/** Computed token/context meter snapshot for UI presentation across header, context pane, dashboard and remote-web. */
data class ContextMeter(
    val contextTokens: Long,
    val window: ContextWindow,
    val percent: Int,
    val level: ContextLevel,
    val cacheHitRatio: Double?,
    val estimatedCostUsd: Double?,
    val compactions: Int,
    val lastCompactionPreTokens: Long?,
    val compactedSinceLastReply: Boolean,
) {
    val cacheHitPercent: Int? get() = cacheHitRatio?.let { (it * 100.0).roundToInt().coerceIn(0, 100) }
}

/**
 * Resolves the context window capacity for [model] and observed [contextTokens]:
 * - explicit `[1m]` suffix -> [EXTENDED_CONTEXT_WINDOW] (1M);
 * - Haiku models -> [HAIKU_CONTEXT_WINDOW] (200k), scaling up if [contextTokens] exceeds it;
 * - any other model exceeding [DEFAULT_CONTEXT_WINDOW] -> [EXTENDED_CONTEXT_WINDOW] (inferred 1M);
 * - otherwise [DEFAULT_CONTEXT_WINDOW] (450k).
 */
fun contextWindowFor(model: String?, contextTokens: Long): ContextWindow {
    val lower = model?.lowercase(Locale.ROOT).orEmpty()
    if ("[1m]" in lower) return ContextWindow(EXTENDED_CONTEXT_WINDOW, explicit1m = true)
    if ("haiku" in lower) {
        return when {
            contextTokens > DEFAULT_CONTEXT_WINDOW -> ContextWindow(EXTENDED_CONTEXT_WINDOW, inferred1m = true)
            contextTokens > HAIKU_CONTEXT_WINDOW -> ContextWindow(DEFAULT_CONTEXT_WINDOW)
            else -> ContextWindow(HAIKU_CONTEXT_WINDOW)
        }
    }
    if (contextTokens > DEFAULT_CONTEXT_WINDOW) return ContextWindow(EXTENDED_CONTEXT_WINDOW, inferred1m = true)
    return ContextWindow(DEFAULT_CONTEXT_WINDOW)
}

/** Warning level for [contextTokens] inside [window]; immediately after a compaction reports [ContextLevel.NORMAL]. */
fun contextLevelFor(contextTokens: Long, window: ContextWindow, compactedSinceLastReply: Boolean): ContextLevel {
    if (compactedSinceLastReply || window.capacity <= 0L) return ContextLevel.NORMAL
    val percent = ((contextTokens * 100.0) / window.capacity).roundToInt()
    return when {
        percent >= CRITICAL_CONTEXT_PERCENT -> ContextLevel.CRITICAL
        percent >= HIGH_CONTEXT_PERCENT -> ContextLevel.HIGH
        window.capacity >= EXTENDED_CONTEXT_WINDOW && contextTokens >= DEFAULT_CONTEXT_WINDOW -> ContextLevel.HIGH
        else -> ContextLevel.NORMAL
    }
}

private data class ModelPricing(val inputPerMillion: Double, val outputPerMillion: Double) {
    val cacheWrite5mPerMillion: Double get() = inputPerMillion * 1.25
    val cacheWrite1hPerMillion: Double get() = inputPerMillion * 2.0
    val cacheReadPerMillion: Double get() = inputPerMillion * 0.1
}

private fun pricingFor(model: String?): ModelPricing? {
    val m = model?.lowercase(Locale.ROOT)?.substringBefore('[') ?: return null
    return when {
        "opus" in m -> when {
            "opus-4-1" in m || "opus-4-0" in m || "opus-4-2" in m || "opus-3" in m -> ModelPricing(15.0, 75.0)
            else -> ModelPricing(5.0, 25.0) // Opus 4.5 / 4.6 / 5+
        }
        "sonnet" in m -> ModelPricing(3.0, 15.0)
        "haiku" in m -> when {
            "haiku-3-5" in m -> ModelPricing(0.80, 4.0)
            "haiku-3" in m -> ModelPricing(0.25, 1.25)
            else -> ModelPricing(1.0, 5.0) // Haiku 4.5+
        }
        else -> null
    }
}

/**
 * Estimates notional API-equivalent cost in USD for [usage] under [model]'s rates; null when [model] is unknown or null.
 * Uses 1.25x input for 5m cache writes, 2.0x for 1h cache writes, and 0.1x for cache reads.
 */
fun estimateCostUsd(model: String?, usage: SessionUsage): Double? {
    val pricing = pricingFor(model) ?: return null
    return (usage.inputTokens * pricing.inputPerMillion +
        usage.cacheCreation5mTokens * pricing.cacheWrite5mPerMillion +
        usage.cacheCreation1hTokens * pricing.cacheWrite1hPerMillion +
        usage.cacheReadTokens * pricing.cacheReadPerMillion +
        usage.outputTokens * pricing.outputPerMillion) / 1_000_000.0
}

/** Computes [ContextMeter] for [session], or null when no usage or compaction activity was scanned. */
fun contextMeter(session: ClaudeSession): ContextMeter? {
    val usage = session.usage?.takeIf { it.hasActivity } ?: return null
    val window = contextWindowFor(session.model, usage.contextTokens)
    val percent = if (usage.compactedSinceLastReply || window.capacity <= 0L) 0
    else ((usage.contextTokens * 100.0) / window.capacity).roundToInt().coerceAtLeast(0)
    return ContextMeter(
        contextTokens = if (usage.compactedSinceLastReply) 0L else usage.contextTokens,
        window = window,
        percent = percent,
        level = contextLevelFor(usage.contextTokens, window, usage.compactedSinceLastReply),
        cacheHitRatio = usage.cacheHitRatio,
        estimatedCostUsd = estimateCostUsd(session.model, usage),
        compactions = usage.compactions,
        lastCompactionPreTokens = usage.lastCompactionPreTokens,
        compactedSinceLastReply = usage.compactedSinceLastReply,
    )
}

/** Sum of reported tokens across background agents and workflows launched by [session]. */
fun subagentTokens(session: ClaudeSession): Long = session.background.sumOf { it.usage?.tokens ?: 0L }

/** Formats a token count compactly: `950`, `42k`, `450k`, `1M`, `1.4M`. */
fun formatTokens(n: Long): String = when {
    n < 1_000L -> "$n"
    n < 1_000_000L -> "${n / 1_000L}k"
    n % 1_000_000L == 0L -> "${n / 1_000_000L}M"
    else -> String.format(Locale.ROOT, "%.1fM", n / 1_000_000.0)
}

/** Formats an estimated USD cost compactly: `<$0.01`, `~$0.42`, `~$12.30`. */
fun formatUsd(cost: Double): String = when {
    cost <= 0.0 -> "~\$0.00"
    cost < 0.005 -> "<\$0.01"
    else -> String.format(Locale.ROOT, "~\$%.2f", cost)
}
