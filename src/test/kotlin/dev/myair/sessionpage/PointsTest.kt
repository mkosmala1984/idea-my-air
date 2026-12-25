package dev.myair.sessionpage

import dev.myair.sessioninput.RunningSettings
import dev.myair.sessionview.ModelChoice
import dev.myair.sessionview.Turn
import dev.myair.sessionview.TurnState
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PointsTest {
    private val turns = listOf("a", "b", "c").map { Turn(it, null, TurnState.DONE, Instant.EPOCH, null, emptyList()) }

    @Test fun `going back needs a running claude and a message no compaction covers, a new session only the models`() {
        val idle = pointsOf(known = true, running = true, begun = true, compacted = "b")
        assertEquals(listOf(Points.COMPACTED, Points.COMPACTED, null), turns.map { idle.rewindOff(turns, it.id) })
        assertNull(idle.newSession)
        val ended = pointsOf(known = true, running = false, begun = true, compacted = null)
        assertEquals("Claude is not running", ended.rewindOff(turns, "c"))
        assertNull(ended.newSession)
        assertNotNull(pointsOf(known = false, running = false, begun = true, compacted = null).newSession)
    }

    @Test fun `a session that has not written anything yet offers neither`() {
        val points = pointsOf(known = true, running = true, begun = false, compacted = null)
        assertNotNull(points.rewind)
        assertNotNull(points.newSession)
    }

    @Test fun `the question tells what leaves, what stops and what stays`() {
        val quiet = rewindConsequences(1, working = false, queued = 0, tasks = 0, files = false)
        assertTrue(quiet.first().startsWith("This message and its answer leave"))
        assertContains(quiet, "Files are not changed.")
        assertFalse(quiet.any { "interrupted" in it || "stopped" in it })
        val busy = rewindConsequences(3, working = true, queued = 2, tasks = 1, files = true).joinToString("\n")
        for (part in listOf("3 messages", "transcript", "interrupted", "2 messages Claude has not read yet come back", "1 background task of")) assertContains(busy, part)
        assertFalse("Files are not changed" in busy)
    }

    @Test fun `a new session gets the model and effort chosen and the mode of the first`() {
        val from = RunningSettings(listOf(ModelChoice("opus", "Opus", "", "claude-opus", listOf("low", "high"))), "claude-opus", "high", "default")
        assertEquals(mapOf("--model" to "haiku", "--permission-mode" to "manual"), newSessionSettings(from, "haiku", null))
        assertEquals(mapOf("--model" to "opus", "--effort" to "low", "--permission-mode" to "manual"), newSessionSettings(from, "opus", "low"))
        assertEquals("high", keptEffort(listOf("low", "high"), "high"))
        assertNull(keptEffort(listOf("low"), "high"))
    }

    @Test fun `another model is said to read the conversation anew, with its tokens when known`() {
        assertContains(beginningHint(empty = false, otherModel = true, tokens = 84_210), "about 84k tokens")
        assertFalse("tokens" in beginningHint(empty = false, otherModel = true, tokens = null))
        assertEquals("", beginningHint(empty = false, otherModel = false, tokens = 84_210))
        assertContains(beginningHint(empty = true, otherModel = true, tokens = null), "begins empty")
    }

    @Test fun `files are named from the session's directory`() {
        assertEquals(Path.of("src", "a.kt").toString(), shortPath("C:\\p\\src\\a.kt", Path.of("C:\\p")))
        assertEquals("C:\\q\\a.kt", shortPath("C:\\q\\a.kt", Path.of("C:\\p")))
    }
}
