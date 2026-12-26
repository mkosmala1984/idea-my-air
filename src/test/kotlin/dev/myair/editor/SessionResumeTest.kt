package dev.myair.editor

import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SessionResumeTest {
    private fun live(status: SessionStatus, job: String? = null) = LiveSession(42, "cli", status, null, Instant.EPOCH, Path.of("/shop"), Instant.EPOCH, job)

    private fun refusal(known: Boolean = true, live: LiveSession? = null, here: StartState? = null, elsewhere: String? = null) =
        resumeRefusal("s1", known, live, here, elsewhere)

    @Test
    fun `a finished session goes on, also one whose tab still shows its ended process`() {
        assertNull(refusal())
        assertNull(refusal(here = StartState.ENDED))
    }

    @Test
    fun `an unknown session is refused by its id`() = assertEquals("no session 's1'", refusal(known = false))

    @Test
    fun `a running session is refused in every status, and as a background job`() {
        SessionStatus.entries.forEach { assertContains(assertNotNull(refusal(live = live(it))), "running already (${it.name.lowercase()}, pid 42)") }
        assertContains(assertNotNull(refusal(live = live(SessionStatus.WORKING, job = "ab12"))), "background job ab12")
    }

    @Test
    fun `a running session without a transcript yet is running, not unknown`() =
        assertContains(assertNotNull(refusal(known = false, live = live(SessionStatus.IDLE))), "running already")

    @Test
    fun `a process of this IDE counts before the registry tells of it`() {
        (StartState.entries - StartState.ENDED).forEach { assertContains(assertNotNull(refusal(here = it), it.name), "running already") }
    }

    @Test
    fun `a session another IDE shows is refused, naming where it is`() =
        assertContains(assertNotNull(refusal(elsewhere = "another IDE (pid 7)")), "open in another IDE (pid 7)")
}
