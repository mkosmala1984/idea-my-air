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
 * A worktree to remove. [accepted]: what the user, asked with [RemovalQuestion], agreed to lose; anything else that only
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

/** One worktree in a [RemovalText]: its name, branch and repository, and below it one line per note. */
data class RemovalRow(val title: String, val notes: List<String>)

/** What a dialog about a removal says: [headline] and [lead] above the list of [rows], [after] below it. */
data class RemovalText(val headline: String, val lead: String?, val rows: List<RemovalRow>, val after: List<String> = emptyList())

/**
 * What to ask before [instructions] run. [going] are removed on a yes; the others stay as they are, each for the reason
 * its row names. Losses are named to be agreed to when [acceptLosses], else they keep the worktree. The rows of
 * worktrees that lose something come first, then those of the ones that stay, as a long list may be read only so far.
 */
class RemovalQuestion(instructions: List<WorktreeRemovalInstruction>, acceptLosses: Boolean) {
    val going: List<WorktreeRemovalInstruction>
    /** Whether a yes destroys anything. */
    val loses: Boolean
    val text: RemovalText

    init {
        val reasons = instructions.associateWith { staysBecause(it, acceptLosses) }
        going = instructions.filter { reasons.getValue(it) == null }
        val staying = instructions - going.toSet()
        val (losing, plain) = going.partition { !it.lost.isEmpty }
        loses = losing.isNotEmpty()
        val trees = counted(going.size, "worktree")
        val branches = going.filter { it.deleteBranch && it.item.canDeleteLocalBranch }.map { it.item.branch }
        val settled = going.filter { it.settleSessions }.sumOf { it.item.sessions.unsettledIds.size }
        val bytes = going.sumOf { it.item.diskSizeBytes ?: 0L }
        text = RemovalText(
            headline = when {
                going.isEmpty() -> "Nothing to remove: ${counted(staying.size, "worktree")} must stay"
                instructions.first().mode == RemovalMode.SAFE -> "Remove $trees?"
                instructions.first().mode == RemovalMode.STASH_AND_REMOVE -> "Stash the uncommitted changes of $trees, then remove?"
                else -> "Remove $trees, discarding what is kept nowhere else?"
            },
            lead = listOfNotNull(
                "${losing.size} of ${going.size} will lose what is kept nowhere else.".takeIf { loses },
                "${staying.size} of the ${instructions.size} chosen will stay.".takeIf { staying.isNotEmpty() && going.isNotEmpty() },
            ).joinToString(" ").ifEmpty { null },
            rows = (losing + staying + plain).map { instruction ->
                val item = instruction.item
                val reason = reasons.getValue(instruction)
                RemovalRow(
                    removalTitle(item),
                    if (reason != null) listOf("Stays: $reason.") else buildList {
                        instruction.lost.describe(names = 10).forEach { add("Lost for good: $it.") }
                        if (item.unmergedCommits > 0) add("Branch ${item.branch} stays, with ${counted(item.unmergedCommits, "unmerged commit")}.")
                    },
                )
            },
            after = buildList {
                if (branches.isNotEmpty()) add("Merged branches deleted: ${branches.joinToString()}.")
                if (settled > 0) add("${counted(settled, "session")} settled.")
                if (bytes > 0) add("About ${formatBytes(bytes)} freed.")
            },
        )
    }

    private fun staysBecause(instruction: WorktreeRemovalInstruction, acceptLosses: Boolean): String? {
        val item = instruction.item
        return when {
            item.isHardBlocked -> item.hardBlockReasons.joinToString("; ") { describeBlockReason(it) }
            instruction.mode == RemovalMode.SAFE && item.isDirty -> counted(item.details!!.uncommitted.size, "uncommitted file")
            !acceptLosses && !instruction.lost.isEmpty -> instruction.lost.describe(names = 10).joinToString("; ")
            else -> null
        }
    }
}

private fun removalTitle(item: WorktreeItem) = "${item.name} (${item.branch ?: "detached"}) in ${item.projectName}"

/** What went wrong in [report]; null when nothing did. */
fun removalProblems(report: WorktreeRemovalReport): RemovalText? = if (!report.hasErrors) null else RemovalText(
    headline = report.summaryLine(),
    lead = null,
    rows = report.failedWorktrees.map { RemovalRow(removalTitle(it.item), listOf("Not removed: ${it.worktreeError}")) } +
        report.failedBranches.map { RemovalRow(removalTitle(it.item), listOf("Removed, but its branch was kept: ${it.branchError}")) },
)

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
