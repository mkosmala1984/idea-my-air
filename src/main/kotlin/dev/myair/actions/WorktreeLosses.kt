package dev.myair.actions

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * What a linked worktree holds that is kept nowhere else, so that removing it destroys it. [uncommitted]: modified, staged
 * and untracked files. [stranded]: commits of a detached HEAD on no branch, remote branch or tag. [ignored]: files git
 * ignores, and so never mentions when it removes a worktree, that the main checkout lacks or has with other content; what
 * tools make again is left out ([isRegenerated]). [submodules]: submodules checked out in it, whose own branches and
 * stashes lie in its git dir. Paths are relative to the worktree with `/`; one ending with `/` stands for a whole folder.
 */
data class WorktreeLosses(
    val uncommitted: List<String> = emptyList(),
    val stranded: Int = 0,
    val ignored: List<String> = emptyList(),
    val submodules: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = uncommitted.isEmpty() && stranded == 0 && ignored.isEmpty() && submodules.isEmpty()

    /** What is lost beyond [accepted]. */
    operator fun minus(accepted: WorktreeLosses) = WorktreeLosses(
        uncommitted - accepted.uncommitted.toSet(),
        (stranded - accepted.stranded).coerceAtLeast(0),
        ignored - accepted.ignored.toSet(),
        submodules - accepted.submodules.toSet(),
    )

    /** One phrase per kind of loss, each naming up to [names] of its files: `2 ignored files missing or different in the main checkout (.env, notes.md)`. */
    fun describe(names: Int = 5): List<String> = buildList {
        fun named(all: List<String>) = all.take(names).joinToString() + if (all.size > names) " and ${all.size - names} more" else ""
        if (uncommitted.isNotEmpty()) add("${counted(uncommitted.size, "uncommitted file")} (${named(uncommitted)})")
        if (stranded > 0) add("${counted(stranded, "commit")} on no branch")
        if (ignored.isNotEmpty()) add("${counted(ignored.size, "ignored file")} missing or different in the main checkout (${named(ignored)})")
        if (submodules.isNotEmpty()) add("${counted(submodules.size, "submodule")} with its own history (${named(submodules)})")
    }
}

/** `1 file`, `2 files`. */
fun counted(count: Int, noun: String): String = "$count $noun" + if (count == 1) "" else "s"

/** Reads [WorktreeLosses] of [tree], as [Git.listWorktrees] of [mainRoot] gave it; of one whose directory is gone only its commits. Off the EDT. */
fun worktreeLosses(mainRoot: Path, tree: Worktree): WorktreeLosses {
    val stranded = if (tree.branch != null) 0 else Git.strandedCommits(mainRoot, checkNotNull(tree.head) { "no commit read for ${tree.path}" })
    if (!tree.path.isDirectory()) return WorktreeLosses(stranded = stranded)
    val status = Git.status(tree.path)
    return WorktreeLosses(status.changed, stranded, status.ignored.flatMap { ignoredOnlyIn(tree.path, mainRoot, it) }, Git.submodules(tree.path))
}

/** Folders that build tools, package managers and caches fill and can fill again. */
private val REGENERATED_FOLDERS = setOf(
    "node_modules", "bower_components", "vendor", "build", "target", "out", "dist", "bin", "obj", "classes", "generated",
    "logs", "tmp", "temp", "coverage", "test-results", "playwright-report", "allure-results", "allure-report", "storybook-static",
    "__pycache__", "venv", ".venv", ".tox", ".eggs", ".pytest_cache", ".mypy_cache", ".ruff_cache",
    ".gradle", ".kotlin", ".intellijPlatform", ".m2", ".cache", ".parcel-cache", ".sass-cache", ".turbo", ".vite", ".angular",
    ".next", ".nuxt", ".svelte-kit", ".yarn", ".pnpm-store", ".nyc_output", ".terraform", ".vs", ".settings",
    ".stryker-tmp", ".swc", ".forge", ".out",
)

private val REGENERATED_FILES = setOf(
    ".DS_Store", "Thumbs.db", "desktop.ini", ".eslintcache", ".stylelintcache", ".classpath", ".project", "test-report.xml", "junit.xml",
)

/** Surefire leaves one in the module for every test run that was killed. */
private const val SUREFIRE_FILE = ".surefire-"

private val REGENERATED_ENDINGS = listOf(".log", ".tmp", ".lock", ".pid", ".class", ".pyc", ".iml", ".tsbuildinfo")

/**
 * Whether an ignored [path] (relative, with `/`; a folder's ends with it) is nothing a user would miss: what tools make
 * again, the IDE's own files but the changes shelved in it, and the permissions `claude` and My Air keep per worktree.
 */
fun isRegenerated(path: String): Boolean {
    val parts = path.removeSuffix("/").split('/')
    val folders = if (path.endsWith("/")) parts else parts.dropLast(1)
    if (folders.any { it in REGENERATED_FOLDERS }) return true
    val idea = parts.indexOf(".idea")
    if (idea != -1 && idea < parts.lastIndex && parts[idea + 1] != "shelf") return true
    if (path.endsWith("/")) return false
    val name = parts.last()
    return name in REGENERATED_FILES || name.startsWith(SUREFIRE_FILE) || REGENERATED_ENDINGS.any(name::endsWith) ||
        path.endsWith(".claude/settings.local.json")
}

/** A folder with more files than this that only it has is named as a whole; so is one too large to compare. */
private const val MAX_NAMED = 200
private const val MAX_COMPARED = 20_000

/** The files of [entry], one ignored path of [tree] as `git status` names it, that [mainRoot] does not have as they are. */
private fun ignoredOnlyIn(tree: Path, mainRoot: Path, entry: String): List<String> {
    if (isRegenerated(entry)) return emptyList()
    if (!entry.endsWith("/")) return if (isKept(mainRoot.resolve(entry), tree.resolve(entry))) emptyList() else listOf(entry)
    val lost = ArrayList<String>()
    var compared = 0
    val whole = object : SimpleFileVisitor<Path>() {
        var cut = false
        private fun name(path: Path) = tree.relativize(path).invariantSeparatorsPathString

        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            val name = name(dir) + "/"
            // A link or a Windows junction (isOther) goes without what it points at.
            if (attrs.isSymbolicLink || attrs.isOther || isRegenerated(name)) return FileVisitResult.SKIP_SUBTREE
            // A repository of its own, whose commits the comparison below says nothing about.
            if (dir.resolve(".git").exists()) return FileVisitResult.SKIP_SUBTREE.also { lost += name }
            return FileVisitResult.CONTINUE
        }

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            val name = name(file)
            if (!attrs.isRegularFile || isRegenerated(name)) return FileVisitResult.CONTINUE
            if (!isKept(mainRoot.resolve(name), file)) lost += name
            cut = lost.size > MAX_NAMED || ++compared > MAX_COMPARED
            return if (cut) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
        }

        // A file gone since the listing is no loss; one that cannot be read is taken for one.
        override fun visitFileFailed(file: Path, e: IOException): FileVisitResult {
            if (e !is NoSuchFileException) lost += name(file)
            return FileVisitResult.CONTINUE
        }
    }
    Files.walkFileTree(tree.resolve(entry), whole)
    return if (whole.cut) listOf(entry) else lost
}

/** Whether the main checkout's [copy] has the content of [file]; false for a file that cannot be read, true for one gone meanwhile. */
private fun isKept(copy: Path, file: Path): Boolean = try {
    copy.isRegularFile() && copy.fileSize() == file.fileSize() && Files.mismatch(copy, file) == -1L
} catch (_: NoSuchFileException) {
    !file.exists()
} catch (_: IOException) {
    false
}
