package dev.myair.editor

import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class JobWatchTest {
    private val start = Instant.parse("2026-12-25T10:00:00Z")
    private fun live(status: SessionStatus = SessionStatus.WORKING, job: String? = "j1", pid: Long = 7) =
        LiveSession(pid, "cli", status, null, start, Path.of("E:/p"), start, job)

    private fun watch(job: String?) = JobWatch("s", job) { { false } }

    private fun JobWatch.look(live: Map<String, LiveSession>, seconds: Long, starting: Boolean = false, stopped: Boolean = false) =
        look(live, { starting }, { stopped }, start.plusSeconds(seconds))

    @Test
    fun `a job just woken is waited for, and seen once it registers`() {
        val watch = watch(null)
        assertEquals(JobSight.Starting, watch.look(emptyMap(), 0, starting = true))
        assertEquals(JobSight.Starting, watch.look(emptyMap(), 100, starting = true))
        assertEquals(JobSight.Runs(live()), watch.look(mapOf("s" to live()), 101))
    }

    @Test
    fun `a start that came to nothing ends`() {
        val watch = watch(null)
        watch.look(emptyMap(), 0, starting = true)
        watch.look(emptyMap(), 1)
        assertEquals(JobSight.Ended, watch.look(emptyMap(), 16))
    }

    @Test
    fun `an idle job gone for a moment may come back, and then it has ended`() {
        val watch = watch("j1")
        val idle = live(SessionStatus.IDLE)
        watch.look(mapOf("s" to idle), 0)
        assertEquals(JobSight.Runs(idle), watch.look(emptyMap(), 1))
        assertEquals(JobSight.Runs(live(pid = 8)), watch.look(mapOf("s" to live(pid = 8)), 2))
        watch.look(mapOf("s" to idle), 3)
        assertEquals(JobSight.Runs(idle), watch.look(emptyMap(), 4))
        assertEquals(JobSight.Ended, watch.look(emptyMap(), 7))
    }

    @Test
    fun `a job gone while it worked is waited for longer, as claude may start it again`() {
        val watch = watch("j1")
        watch.look(mapOf("s" to live()), 0)
        watch.look(emptyMap(), 1)
        assertEquals(JobSight.Runs(live()), watch.look(emptyMap(), 15))
        assertEquals(JobSight.Ended, watch.look(emptyMap(), 16))
    }

    @Test
    fun `a job told to stop has ended as soon as it is gone, not before`() {
        val watch = watch("j1")
        assertEquals(JobSight.Runs(live()), watch.look(mapOf("s" to live()), 0, stopped = true))
        assertEquals(JobSight.Ended, watch.look(emptyMap(), 1, stopped = true))
    }

    @Test
    fun `a job gone from the registry has not ended while its process still exits`() {
        val alive = mutableSetOf(7L)
        val watch = JobWatch("s", "j1") { pid -> { pid in alive } }
        val idle = live(SessionStatus.IDLE)
        watch.look(mapOf("s" to idle), 0)
        assertEquals(JobSight.Runs(idle), watch.look(emptyMap(), 1, stopped = true))
        assertEquals(JobSight.Runs(idle), watch.look(emptyMap(), 60, stopped = true))
        alive.clear()
        assertEquals(JobSight.Ended, watch.look(emptyMap(), 61, stopped = true))
    }

    @Test
    fun `a session another process has is not followed any more`() {
        val watch = watch("j1")
        watch.look(mapOf("s" to live()), 0)
        assertEquals(JobSight.Ended, watch.look(mapOf("s" to live(job = null)), 1))
    }

    @Test
    fun `after a clear in its terminal the job is followed to its new session`() {
        val watch = watch(null)
        watch.look(mapOf("s" to live()), 0)
        assertEquals(JobSight.Moved("t"), watch.look(mapOf("t" to live()), 1))
    }
}
