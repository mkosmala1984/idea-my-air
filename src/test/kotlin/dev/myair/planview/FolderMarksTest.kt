package dev.myair.planview

import dev.myair.claude.Brief
import dev.myair.claude.ClaudeSession
import dev.myair.editor.SessionState
import dev.myair.folders.Plan
import dev.myair.folders.SessionFolders
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertEquals

class FolderMarksTest {
    /** Plan p with task T2, folder top holding folder sub. */
    private val structure = SessionFolders().createFolder(null, "p", "Plan", plan = Plan()).addMilestone("p", "First").addTask("M1", "A")
        .createFolder(null, "top", "Top").createFolder("top", "sub", "Sub")

    private fun session(id: String, task: String? = null) =
        ClaudeSession(id, Path.of("/app"), id, Instant.EPOCH, emptyList(), emptyList(), brief = Brief("g", emptyList(), planTask = task))

    @Test
    fun `a plan works while a session on its task does, though its manager is idle`() {
        val running = listOf(session("m") to SessionState.IDLE, session("w", "T2") to SessionState.WORKING)
        assertEquals(SessionState.WORKING, folderStates(structure.assign("m", "p"), running, mapOf("m" to "p"))["p"])
    }

    @Test
    fun `a session needing input outweighs working ones, those an unread reply, and that an idle one`() {
        val states = listOf(SessionState.IDLE, SessionState.UNREAD, SessionState.WORKING, SessionState.NEEDS_INPUT)
        for (count in 1..states.size) {
            val running = states.take(count).mapIndexed { i, state -> session("s$i", "T2") to state }
            assertEquals(states[count - 1], folderStates(structure, running.reversed(), emptyMap())["p"])
        }
    }

    @Test
    fun `a manager counts for its folder wherever it is filed`() {
        val states = folderStates(structure.assign("m", "sub"), listOf(session("m") to SessionState.WORKING), mapOf("m" to "p"))
        assertEquals(SessionState.WORKING, states["p"])
    }

    @Test
    fun `a folder shows what runs below it, and one with nothing running is offline`() {
        val states = folderStates(structure.assign("s", "sub"), listOf(session("s") to SessionState.UNREAD), emptyMap())
        assertEquals(mapOf("p" to SessionState.OFFLINE, "top" to SessionState.UNREAD, "sub" to SessionState.UNREAD), states)
    }
}
