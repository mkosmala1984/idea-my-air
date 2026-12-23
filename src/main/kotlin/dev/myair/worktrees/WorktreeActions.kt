package dev.myair.worktrees

import dev.myair.actions.Git
import dev.myair.actions.Worktree
import dev.myair.actions.WorktreeLosses
import dev.myair.actions.counted
import dev.myair.actions.describeBlockReason
import dev.myair.actions.mapParallel
import dev.myair.actions.removalBlock
import dev.myair.actions.worktreeLosses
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

/** What becomes of the uncommitted changes of a worktree to remove. */
enum class RemovalMode {
    /** They stop the removal. */
    SAFE,
    /** Modified, staged and untracked files are stashed first (`git stash push --include-untracked`). */
    STASH_AND_REMOVE,
    /** They go with the worktree. */
    FORCE_DISCARD,
}

/**
 * A worktree to remove. [accepted]: what the user, asked with [removalQuestion], agreed to lose; anything else that only
 * the worktree holds stops its removal.
 */
data class WorktreeRemovalInstruction(
    val item: WorktreeItem,
    val mode: RemovalMode = RemovalMode.SAFE,
    val deleteBranch: Boolean = true,
    val settleSessions: Boolean = true,
    val accepted: WorktreeLosses = WorktreeLosses(),
) {
    /** What removing [item] as it was last read destroys: all that only it holds, but for changes that are stashed or stop the removal. */
    val lost: WorktreeLosses
        get() = (item.details?.losses ?: WorktreeLosses()).let { if (mode == RemovalMode.FORCE_DISCARD) it else it.copy(uncommitted = emptyList()) }
}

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
 * What to ask before [instructions] run: each worktree by name, branch and repository, and under it what is lost with it,
 * what outlives it, or why it stays. Losses are named to be agreed to when [acceptLosses], else they keep the worktree.
 */
fun removalQuestion(instructions: List<WorktreeRemovalInstruction>, acceptLosses: Boolean): String = buildString {
    val trees = counted(instructions.size, "worktree")
    appendLine(
        when (instructions.first().mode) {
            RemovalMode.SAFE -> "Remove $trees?"
            RemovalMode.STASH_AND_REMOVE -> "Stash the uncommitted changes of $trees, then remove?"
            RemovalMode.FORCE_DISCARD -> "Remove $trees, discarding what is kept nowhere else?"
        },
    )
    for (instruction in instructions) {
        val item = instruction.item
        appendLine()
        appendLine("• ${item.name} (${item.branch ?: "detached"}) in ${item.projectName}")
        val lost = instruction.lost.describe(names = 10)
        when {
            item.isHardBlocked -> appendLine("    Stays: ${item.hardBlockReasons.joinToString("; ") { describeBlockReason(it) }}.")
            instruction.mode == RemovalMode.SAFE && item.isDirty -> appendLine("    Stays: ${counted(item.details!!.uncommitted.size, "uncommitted file")}.")
            lost.isNotEmpty() && !acceptLosses -> appendLine("    Stays: ${lost.joinToString("; ")}.")
            else -> lost.forEach { appendLine("    Lost for good: $it.") }
        }
        if (item.unmergedCommits > 0) appendLine("    Branch ${item.branch} stays, with ${counted(item.unmergedCommits, "unmerged commit")}.")
    }
    val branches = instructions.filter { it.deleteBranch && it.item.canDeleteLocalBranch }.map { it.item.branch }
    val settled = instructions.filter { it.settleSessions }.sumOf { it.item.sessions.unsettledIds.size }
    val bytes = instructions.sumOf { it.item.diskSizeBytes ?: 0L }
    if (branches.isNotEmpty() || settled > 0 || bytes > 0) appendLine()
    if (branches.isNotEmpty()) appendLine("Merged branches deleted: ${branches.joinToString()}.")
    if (settled > 0) appendLine("${counted(settled, "session")} settled.")
    if (bytes > 0) appendLine("About ${formatBytes(bytes)} freed.")
}.trim()

/** One of the instructions under way: what was done, and [error] once a step failed, after which the rest is skipped. */
private class Attempt(val instruction: WorktreeRemovalInstruction) {
    val path: Path = instruction.item.path.toAbsolutePath().normalize()

    /** As git lists it now. */
    lateinit var tree: Worktree
    var stashed = false
    var error: String? = null
    var branchDeleted = false
    var branchError: String? = null

    /** The directory it was moved to; null for one that was gone already or that git deleted. */
    var trash: Path? = null

    fun step(action: () -> Unit) {
        if (error == null) runCatching(action).onFailure { error = it.message ?: it.toString() }
    }

    fun outcome() = WorktreeRemovalOutcome(
        item = instruction.item,
        mode = instruction.mode,
        stashed = stashed,
        worktreeRemoved = error == null,
        branchDeleted = branchDeleted,
        worktreeError = error,
        branchError = branchError,
        settledSessionIds = if (error == null && instruction.settleSessions) instruction.item.sessions.unsettledIds else emptyList(),
    )
}

/**
 * Runs [instructions] off the EDT, each on its own: one that fails leaves its worktree in place and the others go on.
 *
 * What was read for the list or the question is read again, as minutes may have passed: a worktree stays when it is open
 * as a project ([isOpenProject]), when [removalBlock] names a reason, or when only it holds something that
 * [WorktreeRemovalInstruction.accepted] does not name. Its directory is renamed into a sibling `.myair-trash/` (instant,
 * and refused by Windows while a process works in it) and left to [backgroundDelete], then git's record of it is dropped
 * and its merged branch deleted.
 */
fun executeWorktreeRemovals(
    instructions: List<WorktreeRemovalInstruction>,
    inUse: (Path) -> Boolean,
    isOpenProject: (Path) -> Boolean = { false },
    backgroundDelete: (Path) -> Unit = ::deleteMovedWorktreeAsync,
): WorktreeRemovalReport {
    val attempts = instructions.map(::Attempt)
    for ((mainRoot, group) in attempts.groupBy { it.instruction.item.mainRoot.toAbsolutePath().normalize() }) {
        val listed = runCatching { Git.listWorktrees(mainRoot) }
        for (attempt in group) attempt.step {
            val all = listed.getOrElse { throw IllegalStateException("Failed to list worktrees for $mainRoot: ${it.message ?: it}", it) }
            attempt.tree = checkNotNull(all.firstOrNull { it.path.toAbsolutePath().normalize() == attempt.path }) { "${attempt.path} is not a worktree of $mainRoot." }
            check(!isOpenProject(attempt.path)) { "${attempt.path} is open in an IntelliJ window." }
            removalBlock(all, attempt.tree, inUse)?.let { error(it) }
        }
        mapParallel(group) { attempt ->
            attempt.step {
                val losses = worktreeLosses(mainRoot, attempt.tree)
                val stays = if (attempt.instruction.mode == RemovalMode.STASH_AND_REMOVE) losses.copy(uncommitted = emptyList()) else losses
                val unasked = stays - attempt.instruction.accepted
                check(unasked.isEmpty) { "${attempt.path} was not removed, as this would go with it: ${unasked.describe().joinToString("; ")}." }
            }
        }
        // One after another: a repository keeps the stashes of all its worktrees in one ref.
        for (attempt in group) if (attempt.instruction.mode == RemovalMode.STASH_AND_REMOVE) attempt.step {
            Git.stashWorktree(attempt.path, "my-air: ${attempt.instruction.item.name} (${attempt.instruction.item.branch ?: "detached"})")
            attempt.stashed = true
        }
        for (attempt in group) attempt.step { attempt.trash = removeDirectory(mainRoot, attempt, inUse) }
        val removed = group.filter { it.error == null }
        deleteBranches(mainRoot, removed)
        removed.forEach { it.trash?.let(backgroundDelete) }
    }
    return WorktreeRemovalReport(attempts.map { it.outcome() })
}

/** Takes the worktree of [attempt] from its place and from git's records, both or neither, and returns where its directory lies now ([Attempt.trash]). */
private fun removeDirectory(mainRoot: Path, attempt: Attempt, inUse: (Path) -> Boolean): Path? {
    if (!attempt.path.exists()) {
        Git.forgetWorktree(mainRoot, attempt.tree.path)
        return null
    }
    val trash = attempt.path.resolveSibling(TRASH_DIR_NAME).resolve("${attempt.path.fileName}-${UUID.randomUUID().toString().take(8)}")
    try {
        Files.createDirectories(trash.parent)
        Files.move(attempt.path, trash, StandardCopyOption.ATOMIC_MOVE)
    } catch (_: AtomicMoveNotSupportedException) {
        // A directory that is a volume of its own cannot be renamed into its sibling; git then deletes it in place.
        Git.removeWorktree(mainRoot, attempt.tree, attempt.instruction.accepted, inUse)
        return null
    } catch (e: IOException) {
        throw IllegalStateException("Could not move ${attempt.path} (a file or directory inside may be open in another process): ${e.message ?: e}", e)
    }
    try {
        Git.forgetWorktree(mainRoot, attempt.tree.path)
    } catch (e: Exception) {
        Files.move(trash, attempt.path, StandardCopyOption.ATOMIC_MOVE)
        throw e
    }
    return trash
}

/** Deletes the merged local branches of [removed] worktrees that were to go with them; a refusal is kept as [Attempt.branchError]. */
private fun deleteBranches(mainRoot: Path, removed: List<Attempt>) {
    val doomed = removed.filter { it.instruction.deleteBranch && it.instruction.item.canDeleteLocalBranch }
    if (doomed.isEmpty()) return
    val remaining = runCatching { Git.listWorktrees(mainRoot) }.getOrNull()
    val defaultLocal = runCatching {
        val default = Git.repo(mainRoot).default
        Git.remotes(mainRoot).firstOrNull { default.startsWith("$it/") }?.let { default.removePrefix("$it/") } ?: default
    }.getOrNull()
    for (attempt in doomed) runCatching {
        Git.deleteMergedBranch(
            mainRoot = mainRoot,
            branch = checkNotNull(attempt.instruction.item.branch),
            base = attempt.instruction.item.details?.base,
            protectedBranches = emptySet(),
            knownDefaultLocal = defaultLocal,
            knownWorktrees = remaining,
        )
    }.fold({ attempt.branchDeleted = true }, { attempt.branchError = it.message ?: it.toString() })
}
