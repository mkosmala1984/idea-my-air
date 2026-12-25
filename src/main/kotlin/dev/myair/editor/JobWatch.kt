package dev.myair.editor

import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import dev.myair.claude.shownBy
import java.time.Duration
import java.time.Instant

/** What became of the background job a tab follows. */
sealed interface JobSight {
    /** It was started or woken and is not in the live registry yet. */
    data object Starting : JobSight
    data class Runs(val live: LiveSession) : JobSight

    /** It goes on in [session], after a `/clear` in its terminal. */
    data class Moved(val session: String) : JobSight

    /** The job does not run any more, or another process has the session. */
    data object Ended : JobSight
}

/**
 * Follows the job that runs [session] through looks at the live registry. A job missing from it is taken for ended only
 * after a while: claude's daemon may be starting its process anew, and a second one beside it must not be. A process leaves
 * the registry about a second before it exits, so the job never ends while [process], asked of its pid, says it is alive.
 */
class JobWatch(private val session: String, private var job: String?, private val process: (pid: Long) -> () -> Boolean = ::aliveness) {
    private var last: JobSight = JobSight.Starting
    private var missingSince: Instant? = null
    private var pid: Long? = null
    private var alive: () -> Boolean = { false }

    /** [starting]: whoever starts or wakes the job is still at it; [stopped]: it was told to end, so nobody will start it anew. Both are asked only when it is missing. */
    fun look(live: Map<String, LiveSession>, starting: () -> Boolean, stopped: () -> Boolean, now: Instant): JobSight {
        val found = job?.let { live.shownBy(null, it) } ?: live.entries.firstOrNull { it.key == session }
        last = when {
            found == null -> missing(starting, stopped, now)
            found.value.job == null -> JobSight.Ended
            found.key != session -> JobSight.Moved(found.key)
            else -> {
                job = found.value.job
                missingSince = null
                if (found.value.pid != pid) {
                    pid = found.value.pid
                    alive = process(found.value.pid)
                }
                JobSight.Runs(found.value)
            }
        }
        return last
    }

    private fun missing(starting: () -> Boolean, stopped: () -> Boolean, now: Instant): JobSight {
        if (starting()) return JobSight.Starting.also { missingSince = null }
        if (alive()) return last
        val since = missingSince ?: now.also { missingSince = it }
        val idle = (last as? JobSight.Runs)?.live?.status == SessionStatus.IDLE
        return if (stopped() || Duration.between(since, now) >= if (idle) IDLE_GRACE else BUSY_GRACE) JobSight.Ended else last
    }

    companion object {
        /** Of the process that has [pid] now, not of a later one with the same number. */
        private fun aliveness(pid: Long): () -> Boolean {
            val handle = ProcessHandle.of(pid).orElse(null)
            return { handle?.isAlive == true }
        }

        val IDLE_GRACE: Duration = Duration.ofSeconds(3)

        /** One that worked did not end by itself: it was stopped elsewhere, or its process broke down. */
        val BUSY_GRACE: Duration = Duration.ofSeconds(15)
    }
}
