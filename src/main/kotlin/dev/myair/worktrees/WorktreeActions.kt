package dev.myair.worktrees

import dev.myair.actions.Git
import dev.myair.actions.mapParallel
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.DosFileAttributeView
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.io.path.exists

/** Removal strategy for one linked worktree. */
enum class RemovalMode {
    /** Standard safe removal (`git worktree remove` or `git worktree prune` for missing dirs). Refuses dirty trees. */
    SAFE,
    /** Stashes modified/untracked files first (`git stash push --include-untracked`), then removes cleanly. */
    STASH_AND_REMOVE,
    /** Force-removes via `git worktree remove --force`, discarding uncommitted/untracked files. */
    FORCE_DISCARD,
}

/** User-confirmed removal instruction for one worktree. */
data class WorktreeRemovalInstruction(
    val item: WorktreeItem,
    val mode: RemovalMode = RemovalMode.SAFE,
    val deleteBranch: Boolean = true,
    val settleSessions: Boolean = true,
)

/** Per-worktree outcome from [executeWorktreeRemovals]. */
data class WorktreeRemovalOutcome(
    val item: WorktreeItem,
    val mode: RemovalMode,
    val stashed: Boolean,
    val worktreeRemoved: Boolean,
    val branchDeleted: Boolean,
    val worktreeError: String?,
    val branchError: String?,
    val settledSessionIds: List<String>,
) {
    val hasError: Boolean get() = worktreeError != null || branchError != null
}

/** Aggregated summary of a batch of worktree removals. */
data class WorktreeRemovalReport(val outcomes: List<WorktreeRemovalOutcome>) {
    val removedCount: Int get() = outcomes.count { it.worktreeRemoved }
    val stashedCount: Int get() = outcomes.count { it.stashed }
    val branchesDeletedCount: Int get() = outcomes.count { it.branchDeleted }
    val settledSessionIds: List<String> get() = outcomes.flatMap { it.settledSessionIds }.distinct()
    val failedWorktrees: List<WorktreeRemovalOutcome> get() = outcomes.filter { it.worktreeError != null }
    val failedBranches: List<WorktreeRemovalOutcome> get() = outcomes.filter { it.worktreeRemoved && it.branchError != null }
    val hasErrors: Boolean get() = failedWorktrees.isNotEmpty() || failedBranches.isNotEmpty()
    val removedPaths: List<Path> get() = outcomes.filter { it.worktreeRemoved }.map { it.item.path }

    fun summaryLine(): String = buildList {
        add("Removed $removedCount worktree${if (removedCount == 1) "" else "s"}")
        if (stashedCount > 0) add("stashed $stashedCount")
        if (branchesDeletedCount > 0) add("deleted $branchesDeletedCount branch${if (branchesDeletedCount == 1) "" else "es"}")
        val settled = settledSessionIds.size
        if (settled > 0) add("settled $settled session${if (settled == 1) "" else "s"}")
        val failures = failedWorktrees.size + failedBranches.size
        if (failures > 0) add("$failures issue${if (failures == 1) "" else "s"}")
    }.joinToString(", ")
}

private const val TRASH_DIR_NAME = ".myair-trash"

/** Dedicated low-priority background pool that deletes moved worktree directories without blocking the UI. */
private val trashDeleteExecutor = Executors.newFixedThreadPool(2) { r ->
    Thread(r, "myair-worktree-trash-delete").apply {
        isDaemon = true
        priority = Thread.MIN_PRIORITY
    }
}

/** Schedules [dir] for background deletion, removing its `.myair-trash` parent afterward if empty. */
fun deleteMovedWorktreeAsync(dir: Path) {
    trashDeleteExecutor.execute {
        deleteTreeSafely(dir)
        val parent = dir.parent
        if (parent != null && parent.fileName?.toString() == TRASH_DIR_NAME) {
            runCatching { Files.deleteIfExists(parent) }
        }
    }
}

/**
 * Deletes [root] recursively without following symlinks or Windows junctions (`isOther` checked before `isDirectory`
 * on JBR 25). Clears read-only DOS attributes when needed (common inside git objects/packfiles on Windows).
 */
fun deleteTreeSafely(root: Path) {
    if (!Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
    runCatching {
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    // Never descend into symlinks or Windows junctions; remove the link entry itself.
                    if (dir != root && (attrs.isSymbolicLink || attrs.isOther)) {
                        forceDeleteSingle(dir)
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    forceDeleteSingle(file)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException?): FileVisitResult {
                    forceDeleteSingle(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    forceDeleteSingle(dir)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }
}

private fun forceDeleteSingle(path: Path) {
    try {
        Files.deleteIfExists(path)
    } catch (_: DirectoryNotEmptyException) {
        // Best effort; ignore if a child could not be removed.
    } catch (_: IOException) {
        runCatching {
            Files.getFileAttributeView(path, DosFileAttributeView::class.java)?.setReadOnly(false)
            Files.deleteIfExists(path)
        }
    }
}

/**
 * Executes [instructions] off the EDT without aborting remaining targets on a failure.
 *
 * Performance: groups targets per `mainRoot`, runs `isClean` checks in parallel, atomically renames each eligible
 * worktree directory into a sibling `.myair-trash/` folder (O(1) on NTFS), runs a single `git worktree prune` per
 * repository, deletes merged branches with cached repo/worktree metadata, and deletes the moved directories
 * asynchronously via [backgroundDelete].
 *
 * Re-validates [inUse] and [isOpenProject] at execution time to guard against TOCTOU races.
 */
fun executeWorktreeRemovals(
    instructions: List<WorktreeRemovalInstruction>,
    inUse: (Path) -> Boolean,
    isOpenProject: (Path) -> Boolean = { false },
    backgroundDelete: (Path) -> Unit = ::deleteMovedWorktreeAsync,
): WorktreeRemovalReport {
    if (instructions.isEmpty()) return WorktreeRemovalReport(emptyList())

    val outcomesByIndex = arrayOfNulls<WorktreeRemovalOutcome>(instructions.size)
    val indexedByRoot = instructions.withIndex().groupBy { it.value.item.mainRoot.toAbsolutePath().normalize() }

    for ((mainRoot, group) in indexedByRoot) {
        val allTrees = runCatching { Git.listWorktrees(mainRoot, prune = false) }.getOrElse { err ->
            val msg = "Failed to list worktrees for $mainRoot: ${err.message ?: err}"
            for ((idx, inst) in group) {
                outcomesByIndex[idx] = failedOutcome(inst, stashed = false, error = msg)
            }
            continue
        }
        val mainCheckout = allTrees.firstOrNull()?.path?.toAbsolutePath()?.normalize()
        val liveTreeByPath = allTrees.associateBy { it.path.toAbsolutePath().normalize() }

        // Run clean checks in parallel for SAFE items that exist on disk.
        val safeCheckTargets = group.filter { (_, inst) ->
            val p = inst.item.path.toAbsolutePath().normalize()
            inst.mode == RemovalMode.SAFE &&
                !inst.item.isPrunable &&
                p.exists() &&
                !isOpenProject(p) &&
                !inUse(p) &&
                p != mainCheckout &&
                liveTreeByPath[p]?.locked == false
        }
        val cleanResults: Map<Path, Result<Boolean>> = mapParallel(safeCheckTargets) { (_, inst) ->
            val p = inst.item.path.toAbsolutePath().normalize()
            p to runCatching { Git.isClean(p) }
        }.toMap()

        data class MovedEntry(
            val index: Int,
            val instruction: WorktreeRemovalInstruction,
            val treePath: Path,
            val stashed: Boolean,
            val trashTarget: Path?,
        )

        val movedEntries = ArrayList<MovedEntry>()
        var needsPrune = false

        for ((idx, inst) in group) {
            val item = inst.item
            val treePath = item.path.toAbsolutePath().normalize()

            if (isOpenProject(treePath)) {
                outcomesByIndex[idx] = failedOutcome(inst, stashed = false, error = "Worktree is open in an IntelliJ window: $treePath.")
                continue
            }
            if (inUse(treePath)) {
                outcomesByIndex[idx] = failedOutcome(inst, stashed = false, error = "A session is running in $treePath.")
                continue
            }

            if (item.isPrunable || !treePath.exists()) {
                needsPrune = true
                movedEntries += MovedEntry(idx, inst, treePath, stashed = false, trashTarget = null)
                continue
            }

            val currentTree = liveTreeByPath[treePath]
            if (currentTree == null) {
                outcomesByIndex[idx] = failedOutcome(inst, stashed = false, error = "$treePath is not a worktree of $mainRoot.")
                continue
            }
            if (treePath == mainCheckout) {
                outcomesByIndex[idx] = failedOutcome(inst, stashed = false, error = "$treePath is the main checkout.")
                continue
            }
            if (currentTree.locked) {
                outcomesByIndex[idx] = failedOutcome(inst, stashed = false, error = "$treePath is locked.")
                continue
            }

            var stashed = false
            if (inst.mode == RemovalMode.SAFE) {
                val cleanRes = cleanResults[treePath] ?: runCatching { Git.isClean(treePath) }
                val cleanErr = cleanRes.exceptionOrNull()
                if (cleanErr != null) {
                    outcomesByIndex[idx] = failedOutcome(inst, stashed = false, error = cleanErr.message ?: cleanErr.toString())
                    continue
                }
                if (cleanRes.getOrDefault(false).not()) {
                    outcomesByIndex[idx] = failedOutcome(inst, stashed = false, error = "$treePath has uncommitted changes.")
                    continue
                }
            } else if (inst.mode == RemovalMode.STASH_AND_REMOVE) {
                val stashErr = runCatching {
                    val branchLabel = item.branch ?: "detached"
                    Git.stashWorktree(treePath, "my-air: ${item.name} ($branchLabel)")
                }.exceptionOrNull()
                if (stashErr != null) {
                    outcomesByIndex[idx] = failedOutcome(inst, stashed = false, error = stashErr.message ?: stashErr.toString())
                    continue
                }
                stashed = true
            }

            // Instant O(1) atomic rename into sibling `.myair-trash/<name>-<rand>`, then prune git metadata.
            val parent = treePath.parent
            var movedTarget: Path? = null
            var fellBackToGitRemove = false
            val moveError = runCatching {
                if (parent == null) throw AtomicMoveNotSupportedException(treePath.toString(), null, "No parent directory")
                val trashRoot = parent.resolve(TRASH_DIR_NAME)
                Files.createDirectories(trashRoot)
                val target = trashRoot.resolve("${treePath.fileName}-${UUID.randomUUID().toString().take(8)}")
                Files.move(treePath, target, StandardCopyOption.ATOMIC_MOVE)
                movedTarget = target
            }.exceptionOrNull()

            if (moveError is AtomicMoveNotSupportedException) {
                // Fallback for unusual filesystems where atomic rename is unsupported.
                val fallbackErr = runCatching {
                    val cleanTree = currentTree.copy(path = treePath, prunableReason = null)
                    if (inst.mode == RemovalMode.FORCE_DISCARD) {
                        Git.forceRemoveWorktree(mainRoot, cleanTree, inUse)
                    } else {
                        Git.removeWorktree(mainRoot, cleanTree, inUse)
                    }
                    fellBackToGitRemove = true
                }.exceptionOrNull()
                if (fallbackErr != null) {
                    outcomesByIndex[idx] = failedOutcome(inst, stashed = stashed, error = fallbackErr.message ?: fallbackErr.toString())
                    continue
                }
            } else if (moveError != null) {
                outcomesByIndex[idx] = failedOutcome(
                    inst,
                    stashed = stashed,
                    error = "Could not move worktree for removal (a file or directory inside may be open in another process): ${moveError.message ?: moveError}",
                )
                continue
            }

            if (!fellBackToGitRemove) needsPrune = true
            movedEntries += MovedEntry(idx, inst, treePath, stashed = stashed, trashTarget = movedTarget)
        }

        // Single `git worktree prune` for all moved/prunable worktrees in this repo.
        var pruneError: String? = null
        if (needsPrune) {
            pruneError = runCatching { Git.pruneWorktrees(mainRoot) }.exceptionOrNull()?.let { it.message ?: it.toString() }
        }

        val afterTrees = if (movedEntries.isNotEmpty()) {
            runCatching { Git.listWorktrees(mainRoot, prune = false) }.getOrNull()
        } else null
        val remainingPaths = afterTrees?.mapTo(HashSet()) { it.path.toAbsolutePath().normalize() }

        val anyBranchDelete = movedEntries.any { it.instruction.deleteBranch && it.instruction.item.canDeleteLocalBranch }
        val defaultLocal = if (anyBranchDelete) {
            runCatching {
                val def = Git.repo(mainRoot).default
                val remotes = Git.remotes(mainRoot)
                remotes.firstOrNull { def.startsWith("$it/") }?.let { def.removePrefix("$it/") } ?: def
            }.getOrNull()
        } else null

        for (entry in movedEntries) {
            val inst = entry.instruction
            val item = inst.item
            if (pruneError != null && entry.trashTarget == null) {
                outcomesByIndex[entry.index] = failedOutcome(inst, stashed = entry.stashed, error = pruneError)
                continue
            }
            if (remainingPaths != null && entry.treePath in remainingPaths) {
                outcomesByIndex[entry.index] = failedOutcome(
                    inst,
                    stashed = entry.stashed,
                    error = pruneError ?: "Worktree ${entry.treePath} could not be pruned.",
                )
                continue
            }

            // Kick off async background deletion of the moved directory now that git has pruned it.
            entry.trashTarget?.let(backgroundDelete)

            var branchDeleted = false
            var branchError: String? = null
            val branch = item.branch
            if (inst.deleteBranch && branch != null && item.canDeleteLocalBranch) {
                runCatching {
                    Git.deleteMergedBranch(
                        mainRoot = mainRoot,
                        branch = branch,
                        base = item.details?.base,
                        protectedBranches = emptySet(),
                        knownDefaultLocal = defaultLocal,
                        knownWorktrees = afterTrees,
                    )
                }.fold(
                    onSuccess = { branchDeleted = true },
                    onFailure = { err -> branchError = err.message ?: err.toString() },
                )
            }

            outcomesByIndex[entry.index] = WorktreeRemovalOutcome(
                item = item,
                mode = inst.mode,
                stashed = entry.stashed,
                worktreeRemoved = true,
                branchDeleted = branchDeleted,
                worktreeError = null,
                branchError = branchError,
                settledSessionIds = if (inst.settleSessions) item.sessions.unsettledIds else emptyList(),
            )
        }
    }

    return WorktreeRemovalReport(outcomesByIndex.filterNotNull())
}

private fun failedOutcome(
    instruction: WorktreeRemovalInstruction,
    stashed: Boolean,
    error: String,
) = WorktreeRemovalOutcome(
    item = instruction.item,
    mode = instruction.mode,
    stashed = stashed,
    worktreeRemoved = false,
    branchDeleted = false,
    worktreeError = error,
    branchError = null,
    settledSessionIds = emptyList(),
)
