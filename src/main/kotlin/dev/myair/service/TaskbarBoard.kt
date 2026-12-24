package dev.myair.service

import com.google.gson.Gson
import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import dev.myair.store.SeenStore

/**
 * A running session as the taskbar widget (`taskbar/`) shows it. [project] names [ClaudeSession.project], the main checkout
 * for a session in one of its worktrees; it and [lastMessage] (epoch ms) are null while the transcript is not scanned yet.
 * [unread]: idle, with a message after the user last looked at it. [activity]: the task in progress of its brief, else the
 * brief's goal.
 */
data class BoardSession(
    val id: String, val title: String, val project: String?, val status: SessionStatus, val waitingFor: String?,
    val lastMessage: Long?, val unread: Boolean, val activity: String?,
)

/**
 * Every session with a running process, for `~/.my-air/taskbar/board.json`: waiting for the user first, then idle, then
 * working; newest first within a group, as [sessions] arrive. A process whose session has no transcript yet comes last
 * in its group, titled [NEW_SESSION_TITLE]. [seen] is [SeenStore.read]. A session of [quiet] is never unread.
 */
fun boardSessions(sessions: List<ClaudeSession>, live: Map<String, LiveSession>, seen: Map<String, Long>, quiet: Set<String> = emptySet()): List<BoardSession> {
    val scanned = sessions.mapNotNull { s ->
        val at = s.lastMessage.toEpochMilli()
        live[s.id]?.let {
            val unread = it.status == SessionStatus.IDLE && s.id !in quiet && seen[s.id]?.let { seenAt -> at > seenAt } == true
            BoardSession(s.id, s.title, projectName(s), it.status, it.waitingFor, at, unread, s.brief?.current?.content ?: s.brief?.goal)
        }
    }
    val unscanned = (live.keys - sessions.map { it.id }.toSet()).map { id ->
        live.getValue(id).let { BoardSession(id, NEW_SESSION_TITLE, null, it.status, it.waitingFor, null, false, null) }
    }
    return (scanned + unscanned).sortedBy { it.status.waitRank }
}

/** A session for the flyout's "Recent" group, with or without a process; [lastMessage] is epoch ms. */
data class RecentSession(val id: String, val title: String, val project: String, val lastMessage: Long)

/** Sessions the "Recent" group shows at most. */
const val RECENT = 5

/**
 * The [RECENT] newest of [sessions] (newest first, as the scanner returns them) that no other group of the flyout
 * lists: idle and read, or without a process. Settled sessions are left out, as from the list and the tree.
 */
fun recentSessions(sessions: List<ClaudeSession>, board: List<BoardSession>, settled: Set<String>): List<RecentSession> {
    val grouped = board.filter { it.status != SessionStatus.IDLE || it.unread }.map { it.id }.toSet()
    return sessions.asSequence().filter { it.id !in grouped && it.id !in settled }.take(RECENT)
        .map { RecentSession(it.id, it.title, projectName(it), it.lastMessage.toEpochMilli()) }.toList()
}

/** The last name of [session]'s project; a drive root has none and shows whole. */
private fun projectName(session: ClaudeSession) = (session.project.fileName ?: session.project).toString()

/** The file the widget reads; status names are the enum constants, a null field is left out. */
fun boardJson(board: List<BoardSession>, recent: List<RecentSession>): String = Gson().toJson(mapOf("sessions" to board, "recent" to recent))
