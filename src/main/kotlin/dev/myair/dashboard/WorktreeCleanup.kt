package dev.myair.dashboard

import dev.myair.actions.Git
import dev.myair.actions.Worktree
import dev.myair.actions.mapParallel
import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import java.nio.file.Path
import kotlin.io.path.isDirectory

/** Result of scanning main repositories for session worktree status and orphaned linked worktrees. */
data class WorktreeScan(
    val sessionWorktrees: Map<String, WorktreeStatus>,
    val orphaned: List<OrphanedWorktree>,
    val errors: List<String>,
) {
    /** Returns a copy of this scan with any worktrees matching [removedPaths] pruned out immediately. */
    fun withoutWorktrees(removedPaths: Collection<Path>): WorktreeScan {
        if (removedPaths.isEmpty()) return this
        val normalized = removedPaths.mapTo(HashSet()) { it.toAbsolutePath().normalize() }
        return copy(
            sessionWorktrees = sessionWorktrees.filterValues { it.path.toAbsolutePath().normalize() !in normalized },
            orphaned = orphaned.filter { it.path.toAbsolutePath().normalize() !in normalized },
        )
    }
}

/** A validated removal target grouping one eligible linked worktree with its associated cleanup session ids. */
data class RemovalTarget(
    val mainRoot: Path,
    val tree: Worktree,
    val sessionIds: List<String>,
)

/** Per-target result from [removeWorktreesBatch]; [error] is null when removal succeeded. */
data class RemovalOutcome(
    val target: RemovalTarget,
    val error: String?,
)

/** Segment-safe check of whether [path] equals or lies within [root] after normalizing both to absolute paths. */
fun isPathUnder(path: Path, root: Path): Boolean =
    path.toAbsolutePath().normalize().startsWith(root.toAbsolutePath().normalize())

/**
 * Discovers deduplicated, normalized main git checkout roots from [candidateDirs].
 * Missing, non-git, unreadable, or broken-`.git` directories are skipped safely. Off EDT.
 */
fun collectMainRoots(candidateDirs: Collection<Path>): Set<Path> {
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

/**
 * Scans linked worktrees across [mainRoots], mapping non-settled [sessions] whose `workDir` or `cwd` lies under a
 * linked worktree to its [WorktreeStatus], and collecting [OrphanedWorktree]s used by no non-settled session or
 * active directory ([runningDirs] / [live]). Off EDT.
 */
fun scanWorktrees(
    mainRoots: Set<Path>,
    sessions: List<ClaudeSession>,
    settled: Set<String>,
    live: Map<String, LiveSession>,
    runningDirs: Collection<Path>,
): WorktreeScan {
    val sessionWorktrees = LinkedHashMap<String, WorktreeStatus>()
    // Prefer a match on workDir over cwd, and deeper nested worktrees over outer ones.
    val sessionMatchPriority = HashMap<String, Pair<Boolean, Int>>()
    val orphaned = ArrayList<OrphanedWorktree>()
    val errors = ArrayList<String>()

    val nonSettledSessions = sessions.filter { it.id !in settled }
    val activeRunningDirs = runningDirs + live.values.map { it.cwd }
    val normalizedRoots = mainRoots.mapTo(LinkedHashSet()) { it.toAbsolutePath().normalize() }

    for (mainRoot in normalizedRoots) {
        val allTrees = runCatching { Git.worktrees(mainRoot) }.getOrElse { e ->
            errors += "Failed to list worktrees for $mainRoot: ${e.message ?: e}"
            continue
        }
        // allTrees.first() is the main checkout and is never removable or orphaned.
        val linkedTrees = allTrees.drop(1)
        val cleanChecks = mapParallel(linkedTrees) { tree ->
            tree to runCatching { Git.uncommitted(tree.path).isEmpty() }
        }
        for ((tree, cleanResult) in cleanChecks) {
            val isClean = cleanResult.getOrDefault(false)
            val uncleanReason = cleanResult.exceptionOrNull()?.let { it.message ?: it.toString() }
                ?: "Worktree has uncommitted changes"
            val inUse = activeRunningDirs.any { isPathUnder(it, tree.path) }

            val eligibility = when {
                tree.locked -> WorktreeEligibility.Ineligible("Worktree is locked")
                inUse -> WorktreeEligibility.Ineligible("A session is running in this worktree")
                !isClean -> WorktreeEligibility.Ineligible(uncleanReason)
                else -> WorktreeEligibility.Eligible
            }
            val status = WorktreeStatus(tree.path, tree.branch, mainRoot, eligibility)

            var hasSession = false
            val treeDepth = tree.path.toAbsolutePath().normalize().nameCount
            for (session in nonSettledSessions) {
                val underWorkDir = isPathUnder(session.workDir, tree.path)
                val underCwd = isPathUnder(session.cwd, tree.path)
                if (!underWorkDir && !underCwd) continue
                hasSession = true

                val candidatePriority = underWorkDir to treeDepth
                val existingPriority = sessionMatchPriority[session.id]
                if (existingPriority == null ||
                    (!existingPriority.first && candidatePriority.first) ||
                    (existingPriority.first == candidatePriority.first && candidatePriority.second > existingPriority.second)
                ) {
                    sessionWorktrees[session.id] = status
                    sessionMatchPriority[session.id] = candidatePriority
                }
            }

            if (!hasSession && !inUse) {
                orphaned += OrphanedWorktree(
                    mainRoot = mainRoot,
                    path = tree.path,
                    branch = tree.branch,
                    clean = isClean,
                    locked = tree.locked,
                )
            }
        }
    }

    return WorktreeScan(sessionWorktrees, orphaned, errors)
}

/**
 * Groups cleanable [rows] whose linked worktree is [WorktreeEligibility.Eligible] by normalized worktree path,
 * excluding any worktree still referenced by [protectedSessionDirs] (e.g. active Pulse or Open Work sessions).
 */
fun batchRemovalTargets(
    rows: List<CleanupRow>,
    protectedSessionDirs: Collection<Path>,
): List<RemovalTarget> =
    rows.asSequence()
        .mapNotNull { row ->
            val wt = row.worktree ?: return@mapNotNull null
            if (wt.eligibility !is WorktreeEligibility.Eligible) return@mapNotNull null
            row.row.session.id to wt
        }
        .groupBy { (_, wt) -> wt.path.toAbsolutePath().normalize() }
        .mapNotNull { (treePath, entries) ->
            if (protectedSessionDirs.any { isPathUnder(it, treePath) }) return@mapNotNull null
            val wt = entries.first().second
            RemovalTarget(
                mainRoot = wt.mainRoot.toAbsolutePath().normalize(),
                tree = Worktree(treePath, wt.branch, locked = false),
                sessionIds = entries.map { it.first }.distinct(),
            )
        }

/**
 * Executes [Git.removeWorktree] for each target in [targets], never aborting remaining removals on failure. Off EDT.
 * When [force] is true, uncommitted/untracked files in unlocked, unused linked worktrees are discarded.
 */
fun removeWorktreesBatch(
    targets: List<RemovalTarget>,
    force: Boolean = false,
    inUse: (Path) -> Boolean,
): List<RemovalOutcome> =
    targets.map { target ->
        val error = runCatching {
            if (force) Git.forceRemoveWorktree(target.mainRoot, target.tree, inUse)
            else Git.removeWorktree(target.mainRoot, target.tree, inUse)
        }.exceptionOrNull()?.let { it.message ?: it.toString() }
        RemovalOutcome(target, error)
    }
