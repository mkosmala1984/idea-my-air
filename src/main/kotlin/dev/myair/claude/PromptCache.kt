package dev.myair.claude

import java.time.Duration
import java.time.Instant

/** How long before its end a cache counts as [CacheLevel.EXPIRING]. */
private val EXPIRING_WITHIN: Duration = Duration.ofMinutes(10)

/**
 * The prompt cache of the main conversation, as its replies tell. [renewed]: the start of the last request that read or wrote it,
 * from which its lifetime runs. [lifetimeMinutes]: that of the last write; a reply that only read keeps the one before.
 */
data class PromptCache(val renewed: Instant, val lifetimeMinutes: Long) {
    val expires: Instant get() = renewed.plus(Duration.ofMinutes(lifetimeMinutes))
}

enum class CacheLevel { HOT, EXPIRING, COLD }

/** Why the cache does not serve the next message. */
enum class ColdCause { EXPIRED, COMPACTED, MODEL_CHANGED }

/** [left]: what remains of the lifetime, null while claude works, whose requests renew it, and once cold. [cause]: only when cold. */
data class CacheState(val level: CacheLevel, val cache: PromptCache, val left: Duration? = null, val cause: ColdCause? = null)

/**
 * Whether the next message of [session] finds its context cached at [now]; null before a reply told of a cache. [working]: claude
 * works on it. [chosenModel]: the model the session view runs it with, null when not known; a `/model` is in the transcript.
 */
fun cacheState(session: ClaudeSession, working: Boolean, chosenModel: String?, now: Instant): CacheState? {
    val usage = session.usage ?: return null
    val cache = usage.cache ?: return null
    if (working) return CacheState(CacheLevel.HOT, cache)
    fun cold(cause: ColdCause) = CacheState(CacheLevel.COLD, cache, cause = cause)
    val left = Duration.between(now, cache.expires)
    return when {
        usage.compactedSinceLastReply -> cold(ColdCause.COMPACTED)
        left <= Duration.ZERO -> cold(ColdCause.EXPIRED)
        otherModel(session.model, chosenModel) || otherModel(session.model, usage.modelSet) -> cold(ColdCause.MODEL_CHANGED)
        else -> CacheState(if (left <= EXPIRING_WITHIN) CacheLevel.EXPIRING else CacheLevel.HOT, cache, left)
    }
}

private val MODEL_VERSION = Regex("(opus|sonnet|haiku|fable|mythos)[ -](\\d+)(?:[.-](\\d{1,2})(?!\\d))?", RegexOption.IGNORE_CASE)

/** `opus-5-6` for `claude-opus-5-6[1m]`, `Opus 5.6` and `opus (claude-opus-5-6)`; null for a name without a version, as `opus`. */
internal fun modelVersion(name: String): String? =
    MODEL_VERSION.find(name)?.let { m -> m.groupValues.drop(1).filter { it.isNotEmpty() }.joinToString("-").lowercase() }

/** False when either name does not tell which model it is. */
private fun otherModel(replied: String?, chosen: String?): Boolean {
    val before = replied?.let(::modelVersion) ?: return false
    val after = chosen?.let(::modelVersion) ?: return false
    return before != after
}
