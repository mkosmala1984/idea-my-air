package dev.myair.worktrees

import dev.myair.actions.BlockReason
import dev.myair.actions.BranchFate
import dev.myair.actions.FileChange
import dev.myair.actions.Worktree
import dev.myair.actions.WorktreeLosses
import dev.myair.actions.counted
import dev.myair.claude.ClaudeSession
import dev.myair.claude.SessionStatus
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant

/** High-level safety verdict for triaging a linked worktree. */
enum class SafetyVerdict(val label: String) {
    /** Nothing in it is kept nowhere else, it is unlocked, without active/pinned/unsettled sessions, and merged, 0 commits ahead, or its directory is gone. */
    SAFE("Safe to Remove"),
    /** No hard process/window/lock blocker, but has dirty or ignored files or commits only it holds, unsettled/pinned sessions, or unmerged commits. */
    REVIEW("Needs Review"),
    /** Protected right now: locked, live Claude process, open IDE window, or git error. */
    ACTIVE("Active / Protected"),
}

/** Quick filter pills for the Worktrees Manager list. */
enum class WorktreeFilter(val label: String) {
    ALL("All"),
    SAFE("Safe"),
    REVIEW("Review"),
    ACTIVE("Active"),
    DIRTY("Uncommitted"),
    NO_SESSIONS("No Sessions"),
}

/** Grouping modes for the master list. */
enum class WorktreeGrouping(val label: String) {
    PROJECT("Project"),
    SAFETY("Safety Status"),
}

/** Sorting modes for worktrees inside each group. */
enum class WorktreeSort(val label: String) {
    SAFETY("Safety"),
    AGE_OLDEST("Oldest First"),
    AGE_NEWEST("Newest First"),
    DISK_SIZE("Largest First"),
    NAME("Name"),
}

/** Heuristic hint distinguishing likely code changes from config/generated noise. */
enum class FileImportanceHint {
    CODE,
    CONFIG_OR_NOISE,
}

/** One uncommitted file change paired with its noise/code classification hint. */
data class DirtyFileInfo(
    val change: FileChange,
    val hint: FileImportanceHint,
)

/** A session associated with a linked worktree and its live/pin/settle state. */
data class AttachedSessionInfo(
    val id: String,
    val title: String,
    val lastMessage: Instant,
    val liveStatus: SessionStatus?,
    val isOpenTab: Boolean,
    val isDetached: Boolean,
    val isPinned: Boolean,
    val isSettled: Boolean,
    val isUnread: Boolean,
    val session: ClaudeSession?,
) {
    val isLiveProcess: Boolean get() = liveStatus != null
    val isActive: Boolean get() = isLiveProcess || isOpenTab || isDetached
    val isWorkingOrNeedsInput: Boolean
        get() = liveStatus == SessionStatus.WORKING || liveStatus == SessionStatus.NEEDS_INPUT
}

/** Aggregated session counts and details for a linked worktree. */
data class SessionSummary(
    val sessions: List<AttachedSessionInfo> = emptyList(),
    /** Running processes/tabs matched by path without a known transcript session. */
    val extraLiveLabels: List<String> = emptyList(),
) {
    val liveCount: Int get() = sessions.count { it.isLiveProcess } + extraLiveLabels.size
    val openTabCount: Int get() = sessions.count { it.isOpenTab || it.isDetached }
    val activeCount: Int get() = sessions.count { it.isActive } + extraLiveLabels.size
    val workingCount: Int get() = sessions.count { it.liveStatus == SessionStatus.WORKING }
    val needsInputCount: Int get() = sessions.count { it.liveStatus == SessionStatus.NEEDS_INPUT }
    val pinnedCount: Int get() = sessions.count { it.isPinned }
    val unsettledCount: Int get() = sessions.count { !it.isSettled }
    val settledCount: Int get() = sessions.count { it.isSettled }
    val unreadCount: Int get() = sessions.count { it.isUnread }

    val hasLiveOrOpen: Boolean get() = activeCount > 0
    val hasUnsettledOrPinned: Boolean get() = unsettledCount > 0 || pinnedCount > 0
    val hasAnyNonSettled: Boolean get() = hasLiveOrOpen || hasUnsettledOrPinned
    val unsettledIds: List<String> get() = sessions.filter { !it.isSettled }.map { it.id }
    val pinnedIds: List<String> get() = sessions.filter { it.isPinned }.map { it.id }
}

/** Git and disk details loaded asynchronously for a linked worktree. */
data class WorktreeGitDetails(
    val base: String?,
    val fate: BranchFate?,
    val commitsAhead: Int?,
    val isZeroAheadAncestor: Boolean,
    val uncommitted: List<DirtyFileInfo>,
    val stashCount: Int,
    val diskSizeBytes: Long?,
    /** What only the worktree holds; its uncommitted files are those of [uncommitted]. */
    val losses: WorktreeLosses,
    val gitError: String?,
) {
    val addedLines: Int get() = uncommitted.sumOf { it.change.added }
    val removedLines: Int get() = uncommitted.sumOf { it.change.removed }
    val codeDirtyCount: Int get() = uncommitted.count { it.hint == FileImportanceHint.CODE }
    val noiseDirtyCount: Int get() = uncommitted.count { it.hint == FileImportanceHint.CONFIG_OR_NOISE }
    val hasOnlyNoise: Boolean get() = uncommitted.isNotEmpty() && codeDirtyCount == 0
}

/**
 * Full inventory record for one linked git worktree. Main checkouts are never represented here.
 * [nested]: other worktrees of the repository lying inside it, which removing it would take along.
 * [detailsLoaded] is false while the fast phase-1 listing is shown and phase-2 git/disk checks are still running.
 */
data class WorktreeItem(
    val mainRoot: Path,
    val tree: Worktree,
    val created: Instant?,
    val isDefaultBranch: Boolean,
    val openIdeProject: Path?,
    val sessions: SessionSummary,
    val details: WorktreeGitDetails? = null,
    val detailsLoaded: Boolean = false,
    val nested: List<Path> = emptyList(),
) {
    val path: Path get() = tree.path
    val name: String get() = (tree.path.fileName ?: tree.path).toString()
    val projectName: String get() = (mainRoot.fileName ?: mainRoot).toString()
    val branch: String? get() = tree.branch
    val isPrunable: Boolean get() = tree.prunableReason != null
    val isDirty: Boolean get() = details != null && details.uncommitted.isNotEmpty()
    val isMerged: Boolean get() = details?.fate?.merged != null && !isDefaultBranch
    val commitsAhead: Int? get() = details?.commitsAhead
    val unpushedCommits: Int get() = details?.fate?.unpushed ?: 0
    /** Commits of [branch] its base lacks; the branch keeps them when the worktree goes. */
    val unmergedCommits: Int get() = if (isMerged) 0 else commitsAhead ?: 0
    val diskSizeBytes: Long? get() = details?.diskSizeBytes

    /** Hard blockers that prevent any removal (including force/stash removal). */
    val hardBlockReasons: List<BlockReason>
        get() = buildList {
            if (tree.locked) add(BlockReason.Locked)
            if (openIdeProject != null) add(BlockReason.OpenIdeProject(openIdeProject))
            for (s in sessions.sessions) {
                if (s.isLiveProcess) {
                    val statusTag = s.liveStatus?.name?.lowercase()?.replace('_', ' ') ?: "running"
                    add(BlockReason.LiveSession("Running session ($statusTag): ${s.title}"))
                } else if (s.isOpenTab) {
                    add(BlockReason.LiveSession("Open tab: ${s.title}"))
                } else if (s.isDetached) {
                    add(BlockReason.LiveSession("Detached session: ${s.title}"))
                }
            }
            for (extra in sessions.extraLiveLabels) {
                add(BlockReason.LiveSession(extra))
            }
            if (nested.isNotEmpty()) add(BlockReason.ContainsWorktrees(nested))
            details?.gitError?.let { add(BlockReason.GitError(it)) }
        }

    val isHardBlocked: Boolean get() = hardBlockReasons.isNotEmpty()

    /** Soft review reasons: removal is possible, but user should verify first. */
    val reviewReasons: List<String>
        get() = buildList {
            val d = details
            if (d != null && d.uncommitted.isNotEmpty()) {
                val note = if (d.hasOnlyNoise) " (config/noise only)" else ""
                add(counted(d.uncommitted.size, "uncommitted file") + note)
            }
            if (d != null) addAll(d.losses.copy(uncommitted = emptyList()).describe())
            if (sessions.pinnedCount > 0) {
                add("${sessions.pinnedCount} pinned session${if (sessions.pinnedCount == 1) "" else "s"}")
            }
            if (sessions.unsettledCount > 0) {
                add("${sessions.unsettledCount} unsettled session${if (sessions.unsettledCount == 1) "" else "s"}")
            }
            if (unmergedCommits > 0) add(counted(unmergedCommits, "unmerged commit"))
            if (d != null && d.stashCount > 0) {
                add("${d.stashCount} stash${if (d.stashCount == 1) "" else "es"} on branch")
            }
        }

    val verdict: SafetyVerdict
        get() {
            if (isHardBlocked) return SafetyVerdict.ACTIVE
            if (!detailsLoaded) return SafetyVerdict.REVIEW
            if (isDirty || details?.losses?.isEmpty != true) return SafetyVerdict.REVIEW
            if (sessions.hasUnsettledOrPinned) return SafetyVerdict.REVIEW
            val gitSafe = isPrunable || isMerged || branch == null || commitsAhead == 0
            return if (gitSafe) SafetyVerdict.SAFE else SafetyVerdict.REVIEW
        }

    /** True when the worktree can be removed without discarding uncommitted changes; what else only it holds is asked about first. */
    val canRemoveCleanly: Boolean
        get() = !isHardBlocked && detailsLoaded && !isDirty

    /** True when the worktree has dirty files and no hard blockers, so Stash & Remove or Force Remove is offered. */
    val canStashOrForceRemove: Boolean
        get() = !isHardBlocked && detailsLoaded && isDirty && !isPrunable

    /** True when deleting the local branch via `Git.deleteMergedBranch` is safe after removing the worktree. */
    val canDeleteLocalBranch: Boolean
        get() = !isHardBlocked && detailsLoaded && branch != null && !isDefaultBranch &&
            (isMerged || details?.isZeroAheadAncestor == true)

    /** Stable signature of the current uncommitted state, used to cache Haiku assessments. */
    val dirtySignature: String
        get() = details?.uncommitted.orEmpty()
            .joinToString("|") { "${it.change.kind}:${it.change.path}:${it.change.added}:${it.change.removed}" }
}

/** Classifies an uncommitted file path as likely code vs config/generated noise. */
fun classifyFileHint(relativePath: String, includedFiles: Set<String> = emptySet()): FileImportanceHint {
    val norm = relativePath.replace('\\', '/')
    if (norm in includedFiles) return FileImportanceHint.CONFIG_OR_NOISE
    val fileName = norm.substringAfterLast('/')
    if (norm == ".claude/settings.local.json" || norm.startsWith(".claude/")) return FileImportanceHint.CONFIG_OR_NOISE
    if (norm.startsWith(".idea/") && !norm.endsWith(".xml")) return FileImportanceHint.CONFIG_OR_NOISE
    if (fileName.endsWith(".log") || fileName.endsWith(".tmp") || fileName.endsWith(".bak") || fileName == ".DS_Store") {
        return FileImportanceHint.CONFIG_OR_NOISE
    }
    return FileImportanceHint.CODE
}

/** Filters [items] by optional [projectRoot], [filter], and case-insensitive [query]. */
fun filterWorktreeItems(
    items: List<WorktreeItem>,
    projectRoot: Path?,
    filter: WorktreeFilter,
    query: String,
): List<WorktreeItem> {
    val normalizedProject = projectRoot?.toAbsolutePath()?.normalize()
    val words = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return items.filter { item ->
        if (normalizedProject != null && item.mainRoot.toAbsolutePath().normalize() != normalizedProject) {
            return@filter false
        }
        val matchesFilter = when (filter) {
            WorktreeFilter.ALL -> true
            WorktreeFilter.SAFE -> item.verdict == SafetyVerdict.SAFE
            WorktreeFilter.REVIEW -> item.verdict == SafetyVerdict.REVIEW
            WorktreeFilter.ACTIVE -> item.verdict == SafetyVerdict.ACTIVE
            WorktreeFilter.DIRTY -> item.isDirty
            WorktreeFilter.NO_SESSIONS -> !item.sessions.hasAnyNonSettled
        }
        if (!matchesFilter) return@filter false
        if (words.isEmpty()) return@filter true
        val searchable = buildList {
            add(item.name)
            add(item.projectName)
            add(item.path.toString())
            item.branch?.let(::add)
            item.sessions.sessions.forEach { add(it.title) }
        }
        words.all { word -> searchable.any { it.contains(word, ignoreCase = true) } }
    }
}

/** Sorts [items] according to [sort]. */
fun sortWorktreeItems(items: List<WorktreeItem>, sort: WorktreeSort): List<WorktreeItem> = when (sort) {
    WorktreeSort.SAFETY -> items.sortedWith(
        compareBy<WorktreeItem> { it.verdict.ordinal }
            .thenByDescending { it.isMerged }
            .thenBy { it.created ?: Instant.MAX }
            .thenBy { it.name.lowercase() },
    )
    WorktreeSort.AGE_OLDEST -> items.sortedWith(
        compareBy<WorktreeItem> { it.created ?: Instant.MAX }.thenBy { it.name.lowercase() },
    )
    WorktreeSort.AGE_NEWEST -> items.sortedWith(
        compareByDescending<WorktreeItem> { it.created ?: Instant.EPOCH }.thenBy { it.name.lowercase() },
    )
    WorktreeSort.DISK_SIZE -> items.sortedWith(
        compareByDescending<WorktreeItem> { it.diskSizeBytes ?: -1L }.thenBy { it.name.lowercase() },
    )
    WorktreeSort.NAME -> items.sortedBy { it.name.lowercase() }
}

/** Human-readable binary byte size (e.g. `12.4 MB`, `1.2 GB`). */
fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(java.util.Locale.US, "%.0f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(java.util.Locale.US, "%.1f MB", mb)
    val gb = mb / 1024.0
    return String.format(java.util.Locale.US, "%.2f GB", gb)
}

/**
 * Walks [root] without following symlinks or Windows junctions (`isOther` checked before `isDirectory` on JBR 25)
 * and sums regular file sizes. Bounded by [maxEntries] to avoid hanging on pathological trees. Off EDT.
 */
fun computeDiskSizeBytes(root: Path, maxEntries: Int = 200_000): Long? {
    if (!Files.isDirectory(root)) return null
    var total = 0L
    var visited = 0
    return runCatching {
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (++visited > maxEntries) return FileVisitResult.TERMINATE
                    // On Windows JBR 25, junctions report both isOther and isDirectory; never descend into them.
                    if (dir != root && (attrs.isSymbolicLink || attrs.isOther)) {
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (++visited > maxEntries) return FileVisitResult.TERMINATE
                    if (!attrs.isSymbolicLink && !attrs.isOther && attrs.isRegularFile) {
                        total += attrs.size()
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: java.io.IOException?): FileVisitResult =
                    FileVisitResult.CONTINUE
            },
        )
        total
    }.getOrNull()
}
