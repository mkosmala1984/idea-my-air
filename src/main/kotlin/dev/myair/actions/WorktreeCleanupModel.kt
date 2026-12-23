package dev.myair.actions

import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.io.path.isDirectory

/** Why a linked worktree is blocked from safe removal. */
sealed interface BlockReason {
    data object Locked : BlockReason
    data class LiveSession(val label: String) : BlockReason
    data class OpenIdeProject(val projectPath: Path) : BlockReason
    data class ContainsWorktrees(val paths: List<Path>) : BlockReason
    data class GitError(val message: String) : BlockReason
}

/** An active reference (running session, open tab, detached terminal) holding a directory in use. */
data class ActiveWorktreeRef(val dir: Path, val label: String)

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
    is BlockReason.ContainsWorktrees -> "Contains ${reason.paths.joinToString { (it.fileName ?: it).toString() }}: remove what lies inside first"
    is BlockReason.GitError -> "Git error: ${reason.message}"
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
