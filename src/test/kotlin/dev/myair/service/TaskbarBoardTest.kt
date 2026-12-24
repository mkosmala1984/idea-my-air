package dev.myair.service

import dev.myair.claude.Brief
import dev.myair.claude.BriefTask
import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import dev.myair.claude.TaskStatus
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TaskbarBoardTest {
    /** Newest first, as the scanner returns them. */
    private val sessions = (1..4).map { ClaudeSession("s$it", Path.of("/work/p$it"), "title s$it", Instant.ofEpochMilli(100L - it), emptyList(), emptyList()) }

    private fun live(status: SessionStatus, waitingFor: String? = null) = LiveSession(1, "cli", status, waitingFor, Instant.EPOCH, Path.of("/p"), Instant.EPOCH)

    @Test
    fun `lists running sessions only, waiting for the user first, then idle, then working, newest first within a group`() {
        val live = mapOf(
            "s1" to live(SessionStatus.WORKING),
            "s2" to live(SessionStatus.NEEDS_INPUT),
            "s3" to live(SessionStatus.IDLE),
            "s4" to live(SessionStatus.NEEDS_INPUT),
        )
        assertEquals(listOf("s2", "s4", "s3", "s1"), boardSessions(sessions, live, emptyMap()).map { it.id })
    }

    @Test
    fun `a session in a worktree is named after the main checkout`() {
        val worktree = ClaudeSession("w", Path.of("/work/my-air/.claude/worktrees/552d9159"), "t", Instant.ofEpochMilli(1), emptyList(), emptyList(), project = Path.of("/work/my-air"))
        val board = boardSessions(listOf(worktree), mapOf("w" to live(SessionStatus.WORKING)), emptyMap())
        assertEquals(listOf("my-air"), board.map { it.project })
        assertEquals(listOf("my-air"), recentSessions(listOf(worktree), emptyList(), emptySet()).map { it.project })
    }

    @Test
    fun `a session in a drive root is named after the drive`() {
        val root = ClaudeSession("r", Path.of("E:\\"), "t", Instant.ofEpochMilli(1), emptyList(), emptyList())
        assertEquals(listOf("E:\\"), boardSessions(listOf(root), mapOf("r" to live(SessionStatus.WORKING)), emptyMap()).map { it.project })
        assertEquals(listOf("E:\\"), recentSessions(listOf(root), emptyList(), emptySet()).map { it.project })
    }

    @Test
    fun `a process whose transcript is not scanned yet is shown as a new session without a project, last in its group`() {
        val board = boardSessions(sessions, mapOf("fresh" to live(SessionStatus.NEEDS_INPUT, "dialog open"), "s3" to live(SessionStatus.NEEDS_INPUT)), emptyMap())
        assertEquals(
            listOf(
                BoardSession("s3", "title s3", "p3", SessionStatus.NEEDS_INPUT, null, 97, false, null),
                BoardSession("fresh", NEW_SESSION_TITLE, null, SessionStatus.NEEDS_INPUT, "dialog open", null, false, null),
            ),
            board,
        )
    }

    @Test
    fun `an idle session is unread while its last message is newer than when the user saw it, never when not seen yet`() {
        // s1, s2, s3 have their last message at 99, 98, 97.
        val live = mapOf("s1" to live(SessionStatus.IDLE), "s2" to live(SessionStatus.IDLE), "s3" to live(SessionStatus.IDLE), "s4" to live(SessionStatus.WORKING))
        val seen = mapOf("s1" to 50L, "s2" to 98L, "s4" to 0L)
        assertEquals(
            mapOf("s1" to true, "s2" to false, "s3" to false, "s4" to false),
            boardSessions(sessions, live, seen).associate { it.id to it.unread },
        )
    }

    @Test
    fun `a session's activity is its task in progress, else its goal`() {
        val tasks = listOf(BriefTask("export", TaskStatus.COMPLETED), BriefTask("map", TaskStatus.IN_PROGRESS))
        val briefed = listOf(
            sessions[0].copy(brief = Brief("Migrate", tasks)),
            sessions[1].copy(brief = Brief("Migrate", tasks.take(1))),
            sessions[2],
        )
        val live = (1..3).associate { "s$it" to live(SessionStatus.WORKING) }
        assertEquals(listOf("map", "Migrate", null), boardSessions(briefed, live, emptyMap()).map { it.activity })
    }

    /** The same text is parsed by BoardTest in taskbar/tests, which keeps both sides of the file format in step. */
    @Test
    fun `json names statuses by enum constant and leaves null fields out`() {
        val board = listOf(
            BoardSession("a", "Fix tray", "my-air", SessionStatus.IDLE, null, 1700000000000, true, "map statuses"),
            BoardSession("b", "New session", null, SessionStatus.NEEDS_INPUT, "permission", null, false, null),
        )
        assertEquals(
            """{"sessions":[{"id":"a","title":"Fix tray","project":"my-air","status":"IDLE","lastMessage":1700000000000,"unread":true,"activity":"map statuses"},""" +
                """{"id":"b","title":"New session","status":"NEEDS_INPUT","waitingFor":"permission","unread":false}],""" +
                """"recent":[{"id":"c","title":"Old work","project":"tulip","lastMessage":1690000000000}]}""",
            boardJson(board, listOf(RecentSession("c", "Old work", "tulip", 1690000000000))),
        )
    }

    @Test
    fun `recent sessions are the newest the other groups do not list, settled ones left out`() {
        val more = sessions + (5..8).map { ClaudeSession("s$it", Path.of("/work/p$it"), "title s$it", Instant.ofEpochMilli(100L - it), emptyList(), emptyList()) }
        // s1 needs input and s2 is unread: both have a group. s3 is idle and read, so it is only recent. s4 is settled.
        val live = mapOf("s1" to live(SessionStatus.NEEDS_INPUT), "s2" to live(SessionStatus.IDLE), "s3" to live(SessionStatus.IDLE))
        val board = boardSessions(more, live, mapOf("s2" to 0L, "s3" to 1000L))
        assertEquals(listOf("s3", "s5", "s6", "s7", "s8"), recentSessions(more, board, setOf("s4")).map { it.id })
    }

    @Test
    fun `a quiet session's finished turn is not unread, yet it shows when it needs input`() {
        val live = mapOf("s1" to live(SessionStatus.IDLE), "s2" to live(SessionStatus.IDLE), "s3" to live(SessionStatus.NEEDS_INPUT))
        val seen = mapOf("s1" to 0L, "s2" to 0L, "s3" to 0L)
        val board = boardSessions(sessions, live, seen, quiet = setOf("s1", "s3"))
        assertEquals(listOf("s2"), board.filter { it.unread }.map { it.id })
        assertEquals("s3", board.first().id)
    }

    @Test
    fun `mergeSeen keeps the newer timestamp from memory or disk`() {
        assertEquals(
            mapOf("a" to 200L, "b" to 300L, "c" to 50L),
            mergeSeen(mapOf("a" to 200L, "b" to 100L), mapOf("a" to 150L, "b" to 300L, "c" to 50L)),
        )
    }

    @Test
    fun `BoardWriter updates seen in memory immediately and coalesces queued board writes`(@TempDir myAir: Path) {
        val queued = ArrayList<() -> Unit>()
        val writer = BoardWriter(myAir) { queued += it }
        val live = mapOf("s1" to live(SessionStatus.IDLE))
        assertEquals(setOf("s1"), writer.update(sessions, live, emptySet(), diskSeen = mapOf("s1" to 0L), visible = emptyList()))
        assertEquals(emptySet(), writer.update(sessions, live, emptySet(), visible = listOf("s1")))
        assertEquals(2, queued.size)
        // First flush writes the latest coalesced board; deleting it before the second flush proves the second is a no-op.
        queued[0]()
        val boardFile = myAir.resolve("taskbar/board.json")
        assertTrue(writer.seenStore.read().getValue("s1") >= 99L)
        assertFalse("\"unread\":true" in boardFile.readText())
        java.nio.file.Files.delete(boardFile)
        queued[1]()
        assertFalse(java.nio.file.Files.exists(boardFile))
        // Stale background diskSeen does not revert in-memory seen or enqueue unnecessary work.
        queued.clear()
        assertEquals(emptySet(), writer.update(sessions, live, emptySet(), diskSeen = mapOf("s1" to 0L), visible = emptyList()))
        assertEquals(0, queued.size)
    }

    @Test
    fun `BoardWriter retries a failed board write on the next update`(@TempDir myAir: Path) {
        val queued = ArrayList<() -> Unit>()
        val writer = BoardWriter(myAir) { queued += it }
        val live = mapOf("s1" to live(SessionStatus.IDLE))
        val boardFile = myAir.resolve("taskbar/board.json")
        // Block board.json creation by placing a directory in its place during the first flush.
        java.nio.file.Files.createDirectories(boardFile)
        writer.update(sessions, live, emptySet(), diskSeen = mapOf("s1" to 0L), visible = emptyList())
        assertEquals(1, queued.size)
        assertFailsWith<Exception> { queued.removeFirst()() }
        java.nio.file.Files.delete(boardFile)
        // Next update produces identical board JSON, yet re-enqueues because the previous write failed.
        writer.update(sessions, live, emptySet(), visible = emptyList())
        assertEquals(1, queued.size)
        queued.removeFirst()()
        assertTrue("\"unread\":true" in boardFile.readText())
    }
}
