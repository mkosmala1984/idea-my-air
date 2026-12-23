package dev.myair.service

import dev.myair.claude.ClaudeSession
import dev.myair.claude.isAtOrUnder
import dev.myair.store.OnProblem
import dev.myair.store.failOnProblem
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readAttributes
import kotlin.io.path.readText

/**
 * [sessions] with [ClaudeSession.project] set to the main checkout when their cwd is in one of its linked worktrees, as
 * git lists them now for the directories the sessions ran in. A removed worktree is no longer listed, so its sessions
 * keep their own cwd, as do those of a repository whose worktrees cannot be read ([onProblem] is told).
 */
fun inProjects(sessions: List<ClaudeSession>, onProblem: OnProblem = ::failOnProblem): List<ClaudeSession> {
    val worktrees = sessions.map { it.cwd }.distinct().flatMap { root ->
        try {
            gitWorktrees(root).map { it to root }
        } catch (e: Exception) {
            onProblem("Cannot read the worktrees of $root", e)
            emptyList()
        }
    }
    return sessions.map { session -> worktrees.firstOrNull { session.cwd.isAtOrUnder(it.first.path.toString()) }?.let { session.copy(project = it.second) } ?: session }
}

/** A linked worktree at [path], its admin directory made at [created]. */
data class LinkedWorktree(val path: Path, val created: Instant)

/**
 * The linked worktrees of the main checkout [root], as git keeps them, in no order: `.git/worktrees/<name>/gitdir` names
 * the worktree's `.git` file (relative to the admin directory with `--relative-paths`), and the admin directory's creation time is when `git worktree add` made it (git records no
 * date). A directory that is no repository, or is itself a linked worktree (`.git` is a file), has none. An admin
 * directory without `gitdir` (a worktree half removed, or still being added) or with an empty one is none either: `git
 * worktree list` skips it.
 */
fun gitWorktrees(root: Path): List<LinkedWorktree> {
    val admin = root.resolve(".git").resolve("worktrees")
    if (!admin.isDirectory()) return emptyList()
    return admin.listDirectoryEntries().mapNotNull { entry ->
        worktreeOf(entry)?.let { LinkedWorktree(it, entry.readAttributes<BasicFileAttributes>().creationTime().toInstant()) }
    }
}

/** The worktree the admin directory [admin] keeps, from the `.git` file its `gitdir` names; null when it names none. */
private fun worktreeOf(admin: Path): Path? {
    val gitdir = try { admin.resolve("gitdir").readText() } catch (_: NoSuchFileException) { return null }
    // Zeros, which a power loss leaves, end the name for git too.
    return gitdir.substringBefore('\u0000').trim().ifEmpty { null }?.let { admin.resolve(it).normalize().parent }
}
