package dev.myair.actions

import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.service.gitWorktrees
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.io.path.exists
import kotlin.io.path.isDirectory

/** Cleanup status group of a linked worktree in the cleanup preview. */
enum class CleanupCategory {
    /** Branch is merged into its base (or has 0 unique commits and is an ancestor of base), clean, unlocked, and unused. */
    MERGED_CLEAN,
    /** Clean, unlocked, and unused, but not merged (e.g. detached, 0 commits ahead, missing/prunable directory, or stale). */
    EMPTY_OR_STALE,
    /** Protected from removal right now: locked, live session/tab, open IDEA project, uncommitted files, or git error. */
    BLOCKED,
}

/** Why a linked worktree is blocked from safe removal. */
sealed interface BlockReason {
    data object Locked : BlockReason
    data class LiveSession(val label: String) : BlockReason
    data class OpenIdeProject(val projectPath: Path) : BlockReason
    data class Dirty(val fileCount: Int, val samplePaths: List<String>) : BlockReason
    data class GitError(val message: String) : BlockReason
}

/** An active reference (running session, open tab, detached terminal) holding a directory in use. */
data class ActiveWorktreeRef(val dir: Path, val label: String)

/** A linked worktree evaluated for cleanup; main checkouts are never included. */
data class CleanupCandidate(
    val mainRoot: Path,
    val tree: Worktree,
    val category: CleanupCategory,
    val base: String?,
    val created: Instant?,
    val fate: BranchFate?,
    val commitsAhead: Int?,
    val associatedSessions: List<String>,
    val unsettledSessions: List<String>,
    val blockReasons: List<BlockReason>,
    val dirtyPaths: Set<Path> = emptySet(),
    val recommendedRemove: Boolean,
    val canDeleteLocalBranch: Boolean,
) {
    val isPrunable: Boolean get() = tree.prunableReason != null
    val isBlocked: Boolean get() = category == CleanupCategory.BLOCKED
    val name: String get() = (tree.path.fileName ?: tree.path).toString()
}

/** Aggregated result of scanning one or more repositories for worktree cleanup candidates. */
data class CleanupScanResult(
    val mainRoots: Set<Path>,
    val candidates: List<CleanupCandidate>,
    val errors: List<String>,
) {
    val mergedClean: List<CleanupCandidate> get() = candidates.filter { it.category == CleanupCategory.MERGED_CLEAN }
    val emptyOrStale: List<CleanupCandidate> get() = candidates.filter { it.category == CleanupCategory.EMPTY_OR_STALE }
    val blocked: List<CleanupCandidate> get() = candidates.filter { it.category == CleanupCategory.BLOCKED }
}

/** User-confirmed cleanup instruction for one worktree candidate. */
data class CleanupPlanItem(
    val candidate: CleanupCandidate,
    val deleteBranch: Boolean,
    val settleSessions: Boolean,
)

/** Execution result for a single [CleanupPlanItem]. */
data class CleanupItemOutcome(
    val candidate: CleanupCandidate,
    val worktreeRemoved: Boolean,
    val branchDeleted: Boolean,
    val branchError: String?,
    val worktreeError: String?,
    val settledSessionIds: List<String>,
) {
    val hasError: Boolean get() = worktreeError != null || branchError != null
}

/** Summary report produced by [executeWorktreeCleanup]. */
data class CleanupReport(val outcomes: List<CleanupItemOutcome>) {
    val removedCount: Int get() = outcomes.count { it.worktreeRemoved }
    val branchesDeletedCount: Int get() = outcomes.count { it.branchDeleted }
    val settledSessionIds: List<String> get() = outcomes.flatMap { it.settledSessionIds }.distinct()
    val failedWorktrees: List<CleanupItemOutcome> get() = outcomes.filter { it.worktreeError != null }
    val failedBranches: List<CleanupItemOutcome> get() = outcomes.filter { it.worktreeRemoved && it.branchError != null }
    val hasErrors: Boolean get() = failedWorktrees.isNotEmpty() || failedBranches.isNotEmpty()

    /** Concise single-line summary for notifications and dialog headers. */
    fun summaryLine(): String = buildList {
        add("Removed $removedCount worktree${if (removedCount == 1) "" else "s"}")
        if (branchesDeletedCount > 0) add("deleted $branchesDeletedCount branch${if (branchesDeletedCount == 1) "" else "es"}")
        val settledCount = settledSessionIds.size
        if (settledCount > 0) add("settled $settledCount session${if (settledCount == 1) "" else "s"}")
        val failures = failedWorktrees.size + failedBranches.size
        if (failures > 0) add("$failures issue${if (failures == 1) "" else "s"}")
    }.joinToString(", ")
}

/** Segment-safe check of whether [path] equals or lies within [root] after normalizing both to absolute paths. */
fun isPathAtOrUnder(path: Path, root: Path): Boolean =
    path.toAbsolutePath().normalize().startsWith(root.toAbsolutePath().normalize())

/**
 * Discovers deduplicated, normalized main git checkout roots from [candidateDirs].
 * Missing, non-git, unreadable, or broken-`.git` directories are skipped safely. Off EDT.
 */
fun discoverMainRoots(candidateDirs: Collection<Path>): Set<Path> {
    val roots = LinkedHashSet<Path>()
    for (dir in candidateDirs) {
        val mainRoot = runCatching {
            if (!dir.isDirectory()) return@runCatching null
            val worktreeRoot = Git.head(dir)?.root ?: return@runCatching null
            Git.mainCheckout(worktreeRoot).toAbsolutePath().normalize().takeIf { it.isDirectory() }
        }.getOrNull()
        if (mainRoot != null) roots.add(mainRoot)
    }
    return roots
}

/** Human-readable description of a [BlockReason]. */
fun describeBlockReason(reason: BlockReason): String = when (reason) {
    BlockReason.Locked -> "Worktree is locked"
    is BlockReason.LiveSession -> reason.label
    is BlockReason.OpenIdeProject -> "Open in an IntelliJ window (${reason.projectPath.fileName ?: reason.projectPath})"
    is BlockReason.Dirty -> "${reason.fileCount} uncommitted file${if (reason.fileCount == 1) "" else "s"}"
    is BlockReason.GitError -> "Git error: ${reason.message}"
}

/**
 * Scans all linked worktrees across [mainRoots] without mutating git state (`prune = false`) and classifies each into
 * [CleanupCategory.MERGED_CLEAN], [CleanupCategory.EMPTY_OR_STALE], or [CleanupCategory.BLOCKED].
 * Main checkouts are never included. Off EDT.
 */
fun scanWorktreesForCleanup(
    mainRoots: Set<Path>,
    sessions: List<ClaudeSession>,
    settled: Set<String>,
    live: Map<String, LiveSession>,
    activeRefs: Collection<ActiveWorktreeRef>,
    openProjectDirs: Collection<Path> = emptyList(),
): CleanupScanResult {
    val normalizedRoots = mainRoots.mapTo(LinkedHashSet()) { it.toAbsolutePath().normalize() }
    val candidates = ArrayList<CleanupCandidate>()
    val errors = ArrayList<String>()
    val sessionsById = sessions.associateBy { it.id }

    for (mainRoot in normalizedRoots) {
        val allTrees = runCatching { Git.listWorktrees(mainRoot, prune = false) }.getOrElse { e ->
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

        // allTrees.first() is always the main checkout and must never be a cleanup candidate.
        val linkedTrees = allTrees.drop(1)
        val inspectOne: (Worktree) -> CleanupCandidate = { rawTree ->
            val treePath = rawTree.path.toAbsolutePath().normalize()
            val missingOnDisk = rawTree.prunableReason != null || !treePath.isDirectory()
            val tree = if (missingOnDisk && rawTree.prunableReason == null) {
                rawTree.copy(path = treePath, prunableReason = "Directory missing on disk")
            } else {
                rawTree.copy(path = treePath)
            }
            val created = createdByPath[treePath]

            val matchingSessions = sessions.filter { s ->
                isPathAtOrUnder(s.workDir, treePath) || isPathAtOrUnder(s.cwd, treePath)
            }
            val associatedIds = matchingSessions.map { it.id }.distinct()
            val unsettledIds = associatedIds.filter { it !in settled }

            val reasons = ArrayList<BlockReason>()
            if (tree.locked) reasons += BlockReason.Locked

            for (proj in openProjectDirs) {
                if (isPathAtOrUnder(proj, treePath)) {
                    reasons += BlockReason.OpenIdeProject(proj.toAbsolutePath().normalize())
                }
            }

            val liveLabels = LinkedHashSet<String>()
            for (ref in activeRefs) {
                if (isPathAtOrUnder(ref.dir, treePath)) liveLabels += ref.label
            }
            for ((sid, entry) in live) {
                val session = sessionsById[sid]
                val matchesLive = isPathAtOrUnder(entry.cwd, treePath) ||
                    (session != null && (isPathAtOrUnder(session.workDir, treePath) || isPathAtOrUnder(session.cwd, treePath)))
                if (matchesLive) {
                    val label = session?.title?.let { "Running session: $it" } ?: "Running claude session (pid ${entry.pid})"
                    liveLabels += label
                }
            }
            liveLabels.forEach { reasons += BlockReason.LiveSession(it) }

            var dirtyPaths: Set<Path> = emptySet()
            if (!missingOnDisk) {
                val uncommittedResult = runCatching { Git.uncommitted(treePath) }
                uncommittedResult.fold(
                    onSuccess = { dirty ->
                        dirtyPaths = dirty
                        if (dirty.isNotEmpty()) {
                            val samples = dirty.take(5).map { p ->
                                runCatching { treePath.relativize(p).toString() }.getOrElse { p.toString() }
                            }
                            reasons += BlockReason.Dirty(dirty.size, samples)
                        }
                    },
                    onFailure = { err ->
                        reasons += BlockReason.GitError(err.message ?: err.toString())
                    },
                )
            }

            // Blocked candidates cannot be removed or have branches deleted, so skip expensive branch-fate git calls.
            val branch = tree.branch
            val isBlocked = reasons.isNotEmpty()
            val base = if (!isBlocked && branch != null) {
                runCatching { Git.storedBase(mainRoot, branch) ?: repoInfo?.default }.getOrNull()
            } else null
            val fate = if (!isBlocked && branch != null) {
                runCatching { Git.branchFate(mainRoot, branch) }.getOrNull()
            } else null
            val commitsAhead = if (!isBlocked && branch != null && base != null) {
                runCatching { Git.commitsAhead(mainRoot, branch, base) }.getOrNull()
            } else null

            val isDefaultBranch = branch != null && branch == defaultLocal
            val isMergedByCommit = !isBlocked && branch != null && !isDefaultBranch && fate?.merged != null
            val isZeroAheadAncestor = !isBlocked && branch != null && !isDefaultBranch && !isMergedByCommit &&
                commitsAhead == 0 && base != null &&
                runCatching { Git.isAncestorRef(mainRoot, "refs/heads/$branch", base) }.getOrDefault(false)

            val category = when {
                isBlocked -> CleanupCategory.BLOCKED
                !missingOnDisk && isMergedByCommit -> CleanupCategory.MERGED_CLEAN
                else -> CleanupCategory.EMPTY_OR_STALE
            }

            val recommended = when (category) {
                CleanupCategory.MERGED_CLEAN -> true
                CleanupCategory.BLOCKED -> false
                CleanupCategory.EMPTY_OR_STALE -> missingOnDisk || branch == null || commitsAhead == 0
            }

            val canDeleteBranch = category != CleanupCategory.BLOCKED && (isMergedByCommit || isZeroAheadAncestor) && !isDefaultBranch

            CleanupCandidate(
                mainRoot = mainRoot,
                tree = tree,
                category = category,
                base = base,
                created = created,
                fate = fate,
                commitsAhead = commitsAhead,
                associatedSessions = associatedIds,
                unsettledSessions = unsettledIds,
                blockReasons = reasons,
                dirtyPaths = dirtyPaths,
                recommendedRemove = recommended,
                canDeleteLocalBranch = canDeleteBranch,
            )
        }
        candidates += mapParallel(linkedTrees, inspectOne)
    }

    val sorted = candidates.sortedWith(
        compareBy<CleanupCandidate> { it.category.ordinal }
            .thenByDescending { it.recommendedRemove }
            .thenByDescending { it.created ?: Instant.EPOCH }
            .thenBy { it.name.lowercase() },
    )
    return CleanupScanResult(normalizedRoots, sorted, errors)
}

/**
 * Executes confirmed cleanup [items] off the EDT without aborting remaining targets on a failure.
 * Re-validates [inUse], [isOpenProject], and [Git.removeWorktree] safety checks at execution time to guard against
 * state changes between scan and confirmation.
 */
fun executeWorktreeCleanup(
    items: List<CleanupPlanItem>,
    inUse: (Path) -> Boolean,
    isOpenProject: (Path) -> Boolean = { false },
): CleanupReport {
    val outcomes = ArrayList<CleanupItemOutcome>(items.size)
    val prunedRoots = HashSet<Path>()

    for (item in items) {
        val candidate = item.candidate
        val mainRoot = candidate.mainRoot.toAbsolutePath().normalize()
        val treePath = candidate.tree.path.toAbsolutePath().normalize()

        if (isOpenProject(treePath)) {
            outcomes += CleanupItemOutcome(
                candidate = candidate,
                worktreeRemoved = false,
                branchDeleted = false,
                branchError = null,
                worktreeError = "Worktree is open in an IntelliJ window: $treePath.",
                settledSessionIds = emptyList(),
            )
            continue
        }
        if (inUse(treePath)) {
            outcomes += CleanupItemOutcome(
                candidate = candidate,
                worktreeRemoved = false,
                branchDeleted = false,
                branchError = null,
                worktreeError = "A session is running in $treePath.",
                settledSessionIds = emptyList(),
            )
            continue
        }

        val removeError = runCatching {
            if (candidate.isPrunable || !treePath.exists()) {
                if (prunedRoots.add(mainRoot)) {
                    Git.pruneWorktrees(mainRoot)
                }
                val stillListed = Git.listWorktrees(mainRoot, prune = false)
                    .any { it.path.toAbsolutePath().normalize() == treePath }
                check(!stillListed) { "Worktree $treePath could not be pruned." }
            } else {
                Git.removeWorktree(mainRoot, candidate.tree.copy(path = treePath, prunableReason = null), inUse)
            }
        }.exceptionOrNull()?.let { it.message ?: it.toString() }

        if (removeError != null) {
            outcomes += CleanupItemOutcome(
                candidate = candidate,
                worktreeRemoved = false,
                branchDeleted = false,
                branchError = null,
                worktreeError = removeError,
                settledSessionIds = emptyList(),
            )
            continue
        }

        var branchDeleted = false
        var branchError: String? = null
        val branch = candidate.tree.branch
        if (item.deleteBranch && branch != null && candidate.canDeleteLocalBranch) {
            runCatching {
                Git.deleteMergedBranch(mainRoot, branch, candidate.base)
            }.fold(
                onSuccess = { branchDeleted = true },
                onFailure = { err -> branchError = err.message ?: err.toString() },
            )
        }

        outcomes += CleanupItemOutcome(
            candidate = candidate,
            worktreeRemoved = true,
            branchDeleted = branchDeleted,
            branchError = branchError,
            worktreeError = null,
            settledSessionIds = if (item.settleSessions) candidate.unsettledSessions else emptyList(),
        )
    }

    return CleanupReport(outcomes)
}

/** Runs [transform] over [items] using a bounded daemon thread pool while preserving input order. */
internal fun <T, R> mapParallel(items: List<T>, transform: (T) -> R): List<R> {
    if (items.size <= 1) return items.map(transform)
    val threads = minOf(items.size, Runtime.getRuntime().availableProcessors().coerceIn(2, 8))
    val pool = Executors.newFixedThreadPool(threads) { r ->
        Thread(r, "myair-worktree-scan").apply { isDaemon = true }
    }
    return try {
        val futures = items.map { item -> pool.submit(Callable { transform(item) }) }
        futures.map { it.get() }
    } finally {
        pool.shutdownNow()
    }
}
