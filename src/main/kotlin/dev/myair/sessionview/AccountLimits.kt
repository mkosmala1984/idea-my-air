package dev.myair.sessionview

import com.google.gson.JsonObject
import dev.myair.store.OnProblem
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * The usage limits of one account, shared by all views of its sessions, so that they ask claude once and not each for
 * itself. Not more often than every [EVERY]: claude reads them from a service that refuses frequent readers for minutes,
 * and the terminal's `/usage` with them. Any thread.
 */
class AccountLimits(private val onProblem: OnProblem, private val clock: Clock = Clock.systemUTC()) {
    private val lock = Any()
    private var asked: Instant? = null
    private var owed = false
    private var malformed = false
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** What claude told last, null while nothing is known. */
    @Volatile
    var told: UsageLimits? = null
        private set

    /** [changed] is called, from any thread, when [told] is another; the returned function ends that. */
    fun listen(changed: () -> Unit): () -> Unit {
        listeners += changed
        return { listeners -= changed }
    }

    /**
     * Asks with [ask] unless somebody did within [EVERY]. [changed]: a turn ended, so the numbers are others now, and an
     * [askIfDue] later makes up for a question not asked.
     */
    fun refresh(changed: Boolean = false, ask: () -> CompletableFuture<JsonObject>) {
        synchronized(lock) {
            val now = clock.instant()
            if (asked?.let { now < it + EVERY } == true) {
                owed = owed || changed
                return
            }
            asked = now
            owed = false
        }
        ask().orTimeout(ANSWER_LIMIT_SECONDS, TimeUnit.SECONDS).whenComplete { answer, e ->
            if (e == null) read { UsageLimits.ofUsage(answer, clock.instant()) }
            // The session was closed, which says nothing of the limits; another one may ask at once.
            else if (generateSequence(e) { it.cause }.last() is ClaudeEnded) synchronized(lock) { asked = null; owed = true }
            else tell(null)
        }
    }

    /** Asks when a turn ended since the last question or a window is over. For a view somebody looks at. */
    fun askIfDue(ask: () -> CompletableFuture<JsonObject>) {
        val due = synchronized(lock) { owed } || told?.nextReset?.let { it <= clock.instant() } == true
        if (due) refresh(ask = ask)
    }

    /** Takes a `rate_limit_event`. */
    fun event(line: JsonObject) = read { UsageLimits.ofEvent(line, told, clock.instant()) }

    private fun read(limits: () -> UsageLimits?) = tell(
        try {
            limits()
        } catch (e: RuntimeException) {
            val first = synchronized(lock) { !malformed.also { malformed = true } }
            if (first) onProblem("cannot read claude's usage limits", e)
            null
        },
    )

    internal fun tell(limits: UsageLimits?) {
        told = limits
        listeners.forEach { it() }
    }

    companion object {
        val EVERY: Duration = Duration.ofMinutes(1)
        private const val ANSWER_LIMIT_SECONDS = 30L
    }
}
