package dev.myair.toolwindow

import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import dev.myair.claude.isAtOrUnder
import java.nio.file.Path
import java.time.Instant
import javax.swing.tree.DefaultMutableTreeNode

/** How the Claude Sessions tool window arranges its sessions. */
enum class SessionsViewMode {
    PROJECTS,
    FOLDERS,
    INBOX,
}

/** Resolves [stored] (`dev.myair.viewMode`), falling back to [legacyFoldersMode] (`dev.myair.foldersMode`) when unset. */
fun viewModeFrom(stored: String?, legacyFoldersMode: Boolean): SessionsViewMode =
    stored?.let { runCatching { SessionsViewMode.valueOf(it) }.getOrNull() }
        ?: if (legacyFoldersMode) SessionsViewMode.FOLDERS else SessionsViewMode.PROJECTS

/** Priority bucket of a session in [SessionsViewMode.INBOX]. */
enum class InboxBucket { NEEDS_YOU, IN_MOTION, OPEN_IN_TABS, PINNED }

fun inboxBucket(
    live: LiveSession?,
    unread: Boolean,
    openInTab: Boolean = false,
    pinned: Boolean = false,
): InboxBucket = when (live?.status) {
    SessionStatus.NEEDS_INPUT -> InboxBucket.NEEDS_YOU
    SessionStatus.WORKING -> InboxBucket.IN_MOTION
    SessionStatus.IDLE -> when {
        unread -> InboxBucket.IN_MOTION
        openInTab -> InboxBucket.OPEN_IN_TABS
        pinned -> InboxBucket.PINNED
        else -> InboxBucket.OPEN_IN_TABS
    }
    null -> if (openInTab) InboxBucket.OPEN_IN_TABS else InboxBucket.PINNED
}

/** The four priority sections of the Zero-Shift Inbox: Needs you, In motion, Open in tabs, and Pinned. */
data class InboxSections(
    val needsYou: List<ClaudeSession> = emptyList(),
    val inMotion: List<ClaudeSession> = emptyList(),
    val openInTabs: List<ClaudeSession> = emptyList(),
    val pinned: List<ClaudeSession> = emptyList(),
) {
    val all: List<ClaudeSession> get() = needsYou + inMotion + openInTabs + pinned
    val isEmpty: Boolean get() = needsYou.isEmpty() && inMotion.isEmpty() && openInTabs.isEmpty() && pinned.isEmpty()
}

/**
 * Splits [sessions] (which arrive in pinned order, newest first within urgency) into [InboxSections].
 * Inside [InboxSections.inMotion], unread sessions come first, then working ones, newest first within each.
 * Quiet sessions are split between [InboxSections.openInTabs] (open in IDE tabs or live unpinned) and
 * [InboxSections.pinned] (explicitly pinned sessions not currently open in a tab).
 */
fun inboxSections(
    sessions: List<ClaudeSession>,
    live: Map<String, LiveSession>,
    unread: Set<String>,
    openTabs: Set<String> = emptySet(),
    pinnedIds: Set<String> = emptySet(),
): InboxSections {
    val needsYou = ArrayList<ClaudeSession>()
    val inMotionUnread = ArrayList<ClaudeSession>()
    val inMotionWorking = ArrayList<ClaudeSession>()
    val openInTabs = ArrayList<ClaudeSession>()
    val pinned = ArrayList<ClaudeSession>()
    for (session in sessions) {
        val entry = live[session.id]
        val isUnread = session.id in unread
        val isOpen = session.id in openTabs
        val isPinned = session.id in pinnedIds
        when (inboxBucket(entry, isUnread, openInTab = isOpen, pinned = isPinned)) {
            InboxBucket.NEEDS_YOU -> needsYou.add(session)
            InboxBucket.IN_MOTION -> if (isUnread) inMotionUnread.add(session) else inMotionWorking.add(session)
            InboxBucket.OPEN_IN_TABS -> openInTabs.add(session)
            InboxBucket.PINNED -> pinned.add(session)
        }
    }
    return InboxSections(needsYou, inMotionUnread + inMotionWorking, openInTabs, pinned)
}

/**
 * Result of resolving the displayed inbox order against a [hovering] pointer:
 * [shown] is what renders right now; [pending] is non-null when background changes want to reorder or add rows while
 * the pointer hovers, with [pendingNeedsYou] naming how many new sessions entered `Needs you`.
 */
data class InboxOrder(
    val shown: InboxSections,
    val pending: InboxSections?,
    val pendingNeedsYou: Int,
)

/**
 * Keeps row identity stable under a hovering pointer: existing rows stay in their [frozen] bucket and slot with their
 * freshest [ClaudeSession] data, removed sessions (e.g. settled by the user) disappear immediately, and background
 * additions or reorderings wait in [InboxOrder.pending] until the pointer leaves or the user clicks Update.
 */
fun resolveInboxOrder(frozen: InboxSections?, fresh: InboxSections, hovering: Boolean): InboxOrder {
    if (!hovering || frozen == null) return InboxOrder(fresh, null, 0)
    val freshById = fresh.all.associateBy { it.id }
    fun keepExisting(list: List<ClaudeSession>) = list.mapNotNull { freshById[it.id] }
    val kept = InboxSections(
        needsYou = keepExisting(frozen.needsYou),
        inMotion = keepExisting(frozen.inMotion),
        openInTabs = keepExisting(frozen.openInTabs),
        pinned = keepExisting(frozen.pinned),
    )
    val sameOrder = kept.needsYou.map { it.id } == fresh.needsYou.map { it.id } &&
        kept.inMotion.map { it.id } == fresh.inMotion.map { it.id } &&
        kept.openInTabs.map { it.id } == fresh.openInTabs.map { it.id } &&
        kept.pinned.map { it.id } == fresh.pinned.map { it.id }
    if (sameOrder) return InboxOrder(kept, null, 0)
    val frozenNeedsIds = kept.needsYou.mapTo(HashSet()) { it.id }
    val newNeedsYou = fresh.needsYou.count { it.id !in frozenNeedsIds }
    return InboxOrder(kept, fresh, newNeedsYou)
}

/** Reversible settle record for the Inbox inline Undo bar. */
data class SettledUndo(val sessionId: String, val title: String, val wasPinned: Boolean)

/** An IntelliJ IDEA project offered in the Browse Workspaces chooser. */
data class WorkspaceChoice(val path: Path, val name: String, val open: Boolean)

/**
 * Discovered IDEA workspaces: open projects first, then recent projects, then any saved selection still on disk.
 * Paths are normalized and deduplicated (case-insensitively on Windows-style paths via normalized path equality).
 */
fun workspaceChoices(
    openPaths: List<String>,
    recentPaths: List<String>,
    savedPaths: List<String>,
    exists: (Path) -> Boolean,
): List<WorkspaceChoice> {
    val openNorm = openPaths.mapNotNull(::normalizedPathOrNull).toSet()
    val seen = HashSet<String>()
    val result = ArrayList<WorkspaceChoice>()
    fun add(raw: String, open: Boolean) {
        val path = normalizedPathOrNull(raw) ?: return
        val key = workspacePathKey(path)
        if (!seen.add(key)) return
        if (!exists(path)) return
        result.add(WorkspaceChoice(path, projectName(path), open || path in openNorm))
    }
    openPaths.forEach { add(it, open = true) }
    recentPaths.forEach { add(it, open = false) }
    savedPaths.forEach { add(it, open = false) }
    return result
}

/**
 * Which [choices] Browse Workspaces shows:
 * - when [selected] is null (never configured), defaults to all currently open IDEA projects (or up to 5 recent ones if none are open);
 * - when [selected] is non-null, keeps exactly the choices whose normalized path is in [selected].
 */
fun visibleWorkspaces(choices: List<WorkspaceChoice>, selected: Set<Path>?): List<WorkspaceChoice> {
    if (selected == null) {
        val open = choices.filter { it.open }
        return open.ifEmpty { choices.take(5) }
    }
    val keys = selected.mapTo(HashSet()) { workspacePathKey(it.normalize()) }
    return choices.filter { workspacePathKey(it.path) in keys }
}

/** Parses newline-separated workspace paths from `PropertiesComponent`; null means unset (use defaults). */
fun parseSelectedWorkspaces(stored: String?): Set<Path>? {
    if (stored == null) return null
    if (stored.isBlank()) return emptySet()
    return stored.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.mapNotNull(::normalizedPathOrNull).toSet()
}

/** Serializes selected workspace paths for `PropertiesComponent`; empty set serializes as `""` (distinct from null). */
fun serializeSelectedWorkspaces(paths: Set<Path>): String =
    paths.map { it.normalize().toString() }.sorted().joinToString("\n")

private fun normalizedPathOrNull(raw: String): Path? =
    raw.trim().takeIf { it.isNotEmpty() }?.let { runCatching { Path.of(it).normalize() }.getOrNull() }

internal fun workspacePathKey(path: Path): String =
    path.normalize().toString().replace('\\', '/').trimEnd('/').lowercase()

/** Tree node for an IntelliJ IDEA project in Browse Workspaces; toString() is its TreeState id. */
data class WorkspaceItem(val path: Path, val name: String, val open: Boolean) {
    override fun toString() = "workspace $path"
}

/**
 * Tree node for a Git worktree (the main checkout or a linked worktree) under a [WorkspaceItem]; toString() is its TreeState id.
 */
data class WorkspaceWorktree(
    val workspace: Path,
    val path: Path,
    val branch: String?,
    val isMain: Boolean,
    val created: Instant,
    val gone: Boolean,
) {
    override fun toString() = "ws-worktree $workspace -> $path"
}

/**
 * Assigns each session in [sessions] to at most one worktree of [worktrees], matching the most specific (longest) path
 * first so a linked worktree nested inside a main checkout is never double-counted under the main checkout.
 */
fun matchWorkspaceSessions(
    worktrees: List<WorkspaceWorktree>,
    sessions: List<ClaudeSession>,
): Map<Path, List<ClaudeSession>> {
    if (worktrees.isEmpty()) return emptyMap()
    val ordered = worktrees.sortedByDescending { it.path.normalize().toString().length }
    val buckets = worktrees.associate { it.path to ArrayList<ClaudeSession>() }
    for (session in sessions) {
        val hit = ordered.firstOrNull { wt -> session.workDir.isAtOrUnder(wt.path.toString()) }
            ?: ordered.firstOrNull { wt -> session.cwd.isAtOrUnder(wt.path.toString()) }
        if (hit != null) buckets.getValue(hit.path).add(session)
    }
    return buckets
}

/**
 * Builds the Browse Workspaces tree:
 * - Level 1: each visible IDEA project ([WorkspaceItem]).
 * - Level 2: its Git worktrees ([WorkspaceWorktree], main checkout first then linked worktrees newest first); for a
 *   non-git project (`worktreesOf` returns empty), sessions in that project sit directly under the [WorkspaceItem].
 * - Level 3: sessions belonging to that worktree, newest first.
 * When [filter] is non-null, empty worktrees and empty workspaces are hidden; when null, all selected workspaces and
 * their worktrees stay visible so new sessions can be started in any of them.
 */
fun workspacesTree(
    workspaces: List<WorkspaceItem>,
    worktreesOf: (Path) -> List<WorkspaceWorktree>,
    sessions: List<ClaudeSession>,
    branchOf: (Path) -> String?,
    filter: ((ClaudeSession) -> Boolean)?,
): DefaultMutableTreeNode {
    val shown = filter?.let(sessions::filter) ?: sessions
    val root = DefaultMutableTreeNode(null)
    for (ws in workspaces) {
        val wts = worktreesOf(ws.path)
        val wsNode = DefaultMutableTreeNode(ws)
        if (wts.isEmpty()) {
            val direct = shown.filter { it.workDir.isAtOrUnder(ws.path.toString()) || it.cwd.isAtOrUnder(ws.path.toString()) }
            if (filter != null && direct.isEmpty()) continue
            direct.forEach { wsNode.add(sessionNode(it, branchOf)) }
        } else {
            val matched = matchWorkspaceSessions(wts, shown)
            for (wt in wts) {
                val wtSessions = matched[wt.path].orEmpty()
                if (filter != null && wtSessions.isEmpty()) continue
                val wtNode = DefaultMutableTreeNode(wt)
                wtSessions.forEach { wtNode.add(sessionNode(it, branchOf)) }
                wsNode.add(wtNode)
            }
            if (filter != null && wsNode.childCount == 0) continue
        }
        root.add(wsNode)
    }
    return root
}
