package dev.myair.worktrees

import dev.myair.actions.ActiveWorktreeRef
import dev.myair.actions.FileChange
import dev.myair.actions.Git
import dev.myair.actions.Worktree
import dev.myair.actions.WorktreeLosses
import dev.myair.actions.isPathAtOrUnder
import dev.myair.actions.mapParallel
import dev.myair.actions.worktreeLosses
import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.service.gitWorktrees
import dev.myair.store.Pins
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.isDirectory

/** Snapshot of IDE/session state collected on the EDT before scanning worktrees off the EDT. */
data class WorktreeScanInputs(
    val mainRoots: Set<Path>,
    val sessions: List<ClaudeSession>,
    val pins: Pins,
    val live: Map<String, LiveSession>,
    val unread: Set<String>,
    val openTabSessionIds: Set<String>,
    val detachedSessionIds: Set<String>,
    val activeRefs: Collection<ActiveWorktreeRef>,
    val openProjectDirs: Collection<Path>,
)

/** Result of phase-1 fast worktree listing (before git status/fate/disk checks). */
data class WorktreeListingResult(
    val mainRoots: Set<Path>,
    val items: List<WorktreeItem>,
    val errors: List<String>,
)

/**
 * Phase 1 (fast, off EDT): lists all linked worktrees across [inputs.mainRoots], those whose directory is gone too, and
 * attaches session summaries, open IDE project info, and creation timestamps.
 */
fun listWorktreesFast(inputs: WorktreeScanInputs): WorktreeListingResult {
    val normalizedRoots = inputs.mainRoots.mapTo(LinkedHashSet()) { it.toAbsolutePath().normalize() }
    val items = ArrayList<WorktreeItem>()
    val errors = ArrayList<String>()

    for (mainRoot in normalizedRoots) {
        val allTrees = runCatching { Git.listWorktrees(mainRoot) }.getOrElse { e ->
            errors += "Failed to list worktrees for $mainRoot: ${e.message ?: e}"
            continue
        }
        val repoInfo = runCatching { Git.repo(mainRoot) }.getOrNull()
        val remotes = runCatching { Git.remotes(mainRoot) }.getOrDefault(emptyList())
        val defaultLocal = repoInfo?.default?.let { def ->
            remotes.firstOrNull { def.startsWith("$it/") }?.let { def.removePrefix("$it/") } ?: def
        }
        val createdByPath = runCatching { gitWorktrees(mainRoot) }.getOrDefault(emptyList())
            .associate { it.path.toAbsolutePath().normalize() to it.created }

        // allTrees.first() is always the main checkout and must never be included.
        for (rawTree in allTrees.drop(1)) {
            val treePath = rawTree.path.toAbsolutePath().normalize()
            val missingOnDisk = rawTree.prunableReason != null || !treePath.isDirectory()
            val tree = if (missingOnDisk && rawTree.prunableReason == null) {
                rawTree.copy(path = treePath, prunableReason = "Directory missing on disk")
            } else {
                rawTree.copy(path = treePath)
            }
            items += worktreeItem(mainRoot, tree, inputs).copy(
                created = createdByPath[treePath],
                isDefaultBranch = tree.branch != null && tree.branch == defaultLocal,
                nested = nestedIn(tree, allTrees),
            )
        }
    }

    return WorktreeListingResult(normalizedRoots, items, errors)
}

/** The record of [tree] of [mainRoot] with what [inputs] say of its sessions and windows, before git is asked. */
fun worktreeItem(mainRoot: Path, tree: Worktree, inputs: WorktreeScanInputs) = WorktreeItem(
    mainRoot = mainRoot,
    tree = tree,
    created = null,
    isDefaultBranch = false,
    openIdeProject = inputs.openProjectDirs.map { it.toAbsolutePath().normalize() }.firstOrNull { isPathAtOrUnder(it, tree.path) },
    sessions = buildSessionSummary(tree.path.toAbsolutePath().normalize(), inputs),
)

private fun nestedIn(tree: Worktree, all: List<Worktree>) =
    all.map { it.path }.filter { isPathAtOrUnder(it, tree.path) && !isPathAtOrUnder(tree.path, it) }

/**
 * [items] as git and the disk have them now, their disk size left as it was: for the question before a removal, as a list
 * on screen may be old. One git no longer lists keeps the record it had; [executeWorktreeRemovals] refuses it. Off the EDT.
 */
fun rereadWorktrees(items: List<WorktreeItem>): List<WorktreeItem> {
    val listed = items.map { it.mainRoot }.distinct().associateWith { Git.listWorktrees(it) }
    val current = items.map { item ->
        val all = listed.getValue(item.mainRoot)
        val tree = all.firstOrNull { isPathAtOrUnder(it.path, item.path) && isPathAtOrUnder(item.path, it.path) }
        if (tree == null) item else item.copy(tree = tree.copy(path = item.path), nested = nestedIn(tree, all))
    }
    return enrichWorktreesProgressive(current, measureDiskSize = false)
        .zip(items) { now, before -> now.copy(details = now.details?.copy(diskSizeBytes = before.diskSizeBytes)) }
}

/**
 * Phase 2 (off EDT): enriches a single [WorktreeItem] with full git details (always reading `branchFate` and
 * `commitsAhead`, even for dirty/active worktrees), uncommitted files + noise hints, branch stash count, and disk size.
 */
fun inspectWorktreeDetails(
    item: WorktreeItem,
    defaultBranch: String?,
    includedFiles: Set<String>,
    measureDiskSize: Boolean = true,
): WorktreeItem {
    val treePath = item.path
    val mainRoot = item.mainRoot
    val branch = item.branch

    var gitError: String? = null
    val uncommitted: List<DirtyFileInfo> = if (item.isPrunable || !treePath.isDirectory()) {
        emptyList()
    } else {
        runCatching {
            val state = Git.state(treePath)
            if (state?.uncommitted != null) {
                state.uncommitted.map { fc ->
                    DirtyFileInfo(fc, classifyFileHint(fc.path, includedFiles))
                }
            } else {
                // Fallback if base resolution had a problem: still read uncommitted paths directly.
                Git.uncommitted(treePath).map { abs ->
                    val rel = runCatching { treePath.relativize(abs).toString().replace('\\', '/') }.getOrElse { abs.toString() }
                    val change = FileChange(rel, FileChange.Kind.MODIFIED, 0, 0, FileChange.Stage.UNCOMMITTED)
                    DirtyFileInfo(change, classifyFileHint(rel, includedFiles))
                }
            }
        }.getOrElse { err ->
            gitError = err.message ?: err.toString()
            emptyList()
        }
    }
    val losses = runCatching { worktreeLosses(mainRoot, item.tree) }.getOrElse { err ->
        gitError = err.message ?: err.toString()
        WorktreeLosses()
    }
    // Repositories lying untracked in the worktree and changes in submodules, which the diff above leaves out.
    val changed = uncommitted + (losses.uncommitted - uncommitted.mapTo(HashSet()) { it.change.path }).map { path ->
        DirtyFileInfo(FileChange(path, FileChange.Kind.UNTRACKED, 0, 0, FileChange.Stage.UNCOMMITTED), classifyFileHint(path, includedFiles))
    }

    // Always evaluate branch fate & commits ahead so dirty/active worktrees still show merged status.
    val base = if (branch != null) {
        runCatching { Git.storedBase(mainRoot, branch) ?: defaultBranch }.getOrNull()
    } else null
    val fate = if (branch != null) {
        runCatching { Git.branchFate(mainRoot, branch) }.getOrNull()
    } else null
    val commitsAhead = if (branch != null && base != null) {
        runCatching { Git.commitsAhead(mainRoot, branch, base) }.getOrNull()
    } else null
    val isMerged = branch != null && !item.isDefaultBranch && fate?.merged != null
    val isZeroAheadAncestor = branch != null && !item.isDefaultBranch && !isMerged &&
        commitsAhead == 0 && base != null &&
        runCatching { Git.isAncestorRef(mainRoot, "refs/heads/$branch", base) }.getOrDefault(false)
    val stashCount = if (branch != null) {
        runCatching { Git.stashCount(mainRoot, branch) }.getOrDefault(0)
    } else 0
    val diskSize = if (measureDiskSize && !item.isPrunable && treePath.isDirectory()) {
        computeDiskSizeBytes(treePath)
    } else null

    val details = WorktreeGitDetails(
        base = base,
        fate = fate,
        commitsAhead = commitsAhead,
        isZeroAheadAncestor = isZeroAheadAncestor,
        uncommitted = changed,
        stashCount = stashCount,
        diskSizeBytes = diskSize,
        losses = losses,
        gitError = gitError,
    )
    return item.copy(details = details, detailsLoaded = true)
}

/**
 * Enriches all [items] in parallel off the EDT, invoking [onItemReady] as each worktree finishes so the UI updates
 * progressively. Stops scheduling new work when [cancelled] becomes true.
 */
fun enrichWorktreesProgressive(
    items: List<WorktreeItem>,
    measureDiskSize: Boolean = true,
    cancelled: AtomicBoolean = AtomicBoolean(false),
    onItemReady: (WorktreeItem) -> Unit = {},
): List<WorktreeItem> {
    if (items.isEmpty()) return emptyList()
    val byRoot = items.map { it.mainRoot }.distinct()
    val defaultByRoot = byRoot.associateWith { root -> runCatching { Git.repo(root).default }.getOrNull() }
    val includedByRoot = byRoot.associateWith { root -> runCatching { Git.includedFiles(root).toSet() }.getOrDefault(emptySet()) }

    return mapParallel(items) { item ->
        if (cancelled.get()) return@mapParallel item
        val enriched = inspectWorktreeDetails(
            item = item,
            defaultBranch = defaultByRoot[item.mainRoot],
            includedFiles = includedByRoot[item.mainRoot].orEmpty(),
            measureDiskSize = measureDiskSize,
        )
        if (!cancelled.get()) onItemReady(enriched)
        enriched
    }
}

/** Builds [SessionSummary] for [treePath] from [inputs], classifying live, open, detached, pinned, unsettled, settled. */
internal fun buildSessionSummary(treePath: Path, inputs: WorktreeScanInputs): SessionSummary {
    val sessionsById = inputs.sessions.associateBy { it.id }
    val matchedSessions = inputs.sessions.filter { s ->
        isPathAtOrUnder(s.workDir, treePath) || isPathAtOrUnder(s.cwd, treePath)
    }
    val matchedIds = matchedSessions.mapTo(LinkedHashSet()) { it.id }

    // Include live sessions whose live cwd is under treePath even if transcript wasn't matched.
    val extraLiveLabels = LinkedHashSet<String>()
    for ((sid, liveEntry) in inputs.live) {
        if (isPathAtOrUnder(liveEntry.cwd, treePath)) {
            val s = sessionsById[sid]
            if (s != null) {
                matchedIds += sid
            } else {
                extraLiveLabels += "Running claude session (pid ${liveEntry.pid})"
            }
        }
    }

    val attached = matchedIds.mapNotNull { sid ->
        val s = sessionsById[sid] ?: return@mapNotNull null
        val liveEntry = inputs.live[sid]
        AttachedSessionInfo(
            id = sid,
            title = s.title,
            lastMessage = s.lastMessage,
            liveStatus = liveEntry?.status,
            isOpenTab = sid in inputs.openTabSessionIds,
            isDetached = sid in inputs.detachedSessionIds,
            isPinned = sid in inputs.pins.sessions,
            isSettled = sid in inputs.pins.settled,
            isUnread = sid in inputs.unread,
            session = s,
        )
    }.sortedWith(
        compareByDescending<AttachedSessionInfo> { it.isLiveProcess }
            .thenByDescending { it.isOpenTab || it.isDetached }
            .thenByDescending { it.isPinned }
            .thenBy { it.isSettled }
            .thenByDescending { it.lastMessage },
    )

    // Any extra active refs (e.g. open tab/detached terminal without a listed session)
    val attachedTitles = attached.mapTo(HashSet()) { it.title }
    for (ref in inputs.activeRefs) {
        if (!isPathAtOrUnder(ref.dir, treePath)) continue
        val alreadyCovered = attached.any { it.isActive && ref.label.endsWith(it.title) }
        if (!alreadyCovered && ref.label !in extraLiveLabels && attachedTitles.none { ref.label.contains(it) }) {
            extraLiveLabels += ref.label
        }
    }

    return SessionSummary(attached, extraLiveLabels.toList())
}
