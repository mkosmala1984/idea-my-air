package dev.myair.service

import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.store.OnProblem
import dev.myair.store.SeenStore
import dev.myair.store.failOnProblem
import dev.myair.store.firstSight
import dev.myair.store.newToUser
import dev.myair.store.writeAtomically
import dev.myair.tabs.SessionHosts
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createDirectories

/**
 * Writes `<myAir>/taskbar/board.json` and keeps `<myAir>/seen/`. Every IDE writes the same content, derived from the same
 * files, so it needs no single owner. Disk reads ([readSeen]) run off the EDT and disk writes are dispatched through
 * [enqueue] so [update] never blocks the EDT; rapid board changes coalesce into the latest JSON.
 */
class BoardWriter(myAir: Path, onProblem: OnProblem = ::failOnProblem, private val enqueue: (() -> Unit) -> Unit = { it() }) {
    // In a directory of its own, which the service does not watch ([watchedIn]): every IDE would rescan on each write.
    private val file = myAir.resolve("taskbar").createDirectories().resolve("board.json")

    /** What this IDE last computed for [file]; folder, pin and title changes refresh too, but leave the board as it is. */
    private var written: String? = null

    /** Latest seen timestamps known on the EDT, merged with disk reads from [readSeen] and local marks. */
    private var seen: Map<String, Long> = emptyMap()

    private val pendingBoard = AtomicReference<String?>()
    private val pendingMarks = ConcurrentHashMap<String, Long>()

    val seenStore = SeenStore(myAir.resolve("seen"), onProblem)

    /** Reads `<myAir>/seen/` from disk; call off the EDT. */
    fun readSeen(): Map<String, Long> = seenStore.read()

    /**
     * Marks seen the sessions met for the first time and those whose tab the user looks at now, then schedules writing the
     * board. Returns the running idle sessions with a message the user has not seen, as the taskbar's "Unread" group lists
     * them, those of [quiet] left out. Call on the EDT; pass [diskSeen] from a background [readSeen] to pick up external marks (e.g. from the taskbar).
     */
    fun update(
        sessions: List<ClaudeSession>,
        live: Map<String, LiveSession>,
        settled: Set<String>,
        diskSeen: Map<String, Long>? = null,
        visible: Collection<String> = SessionHosts.visibleSessions(),
        quiet: Set<String> = emptySet(),
    ): Set<String> {
        if (diskSeen != null) seen = mergeSeen(seen, diskSeen)
        val now = System.currentTimeMillis()
        val marks = firstSight(sessions, live, seen) + newToUser(visible, sessions, seen).associateWith { now }
        if (marks.isNotEmpty()) {
            seen = seen + marks
            marks.forEach { (id, at) -> pendingMarks.merge(id, at, ::maxOf) }
        }
        val running = boardSessions(sessions, live, seen, quiet)
        val board = boardJson(running, recentSessions(sessions, running, settled))
        val boardChanged = board != written
        if (boardChanged) {
            written = board
            pendingBoard.set(board)
        }
        if (marks.isNotEmpty() || boardChanged || pendingMarks.isNotEmpty() || pendingBoard.get() != null) {
            enqueue(::flush)
        }
        return running.filter { it.unread }.map { it.id }.toSet()
    }

    /** Writes pending seen marks and the latest board JSON; failed items stay queued for the next update. */
    private fun flush() {
        var firstError: Throwable? = null
        fun record(e: Throwable) {
            val existing = firstError
            if (existing == null) firstError = e else existing.addSuppressed(e)
        }
        for ((id, at) in pendingMarks.entries.map { it.key to it.value }) {
            try {
                seenStore.mark(id, at)
                pendingMarks.remove(id, at)
            } catch (e: Throwable) {
                record(e)
            }
        }
        val board = pendingBoard.get()
        if (board != null) {
            try {
                writeAtomically(file, board)
                pendingBoard.compareAndSet(board, null)
            } catch (e: Throwable) {
                record(e)
            }
        }
        firstError?.let { throw it }
    }
}

/** Merges in-memory seen marks with a disk snapshot, keeping the newer timestamp for each session id. */
internal fun mergeSeen(memory: Map<String, Long>, disk: Map<String, Long>): Map<String, Long> {
    if (memory.isEmpty()) return disk
    val merged = HashMap<String, Long>(disk)
    for ((id, at) in memory) merged.merge(id, at, ::maxOf)
    return merged
}
