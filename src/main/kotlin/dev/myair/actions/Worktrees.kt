package dev.myair.actions

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

const val MAX_RECENT_BASES = 5

/** Popup content: [items] in display order, separators above [recentStart] and [restStart], [selected] preselected. */
data class BaseChoices(val items: List<String>, val recentStart: Int, val restStart: Int, val selected: Int)

/** The default branch first, then the recent bases that still exist, then every other branch. */
fun baseChoices(branches: List<String>, default: String, recent: List<String>): BaseChoices {
    check(default in branches) { "default branch $default is not among the branches $branches" }
    val shownRecent = recent.filter { it != default && it in branches }
    val rest = branches - (shownRecent + default).toSet()
    val selected = if (recent.firstOrNull { it in branches }.let { it == null || it == default }) 0 else 1
    return BaseChoices(listOf(default) + shownRecent + rest, 1, 1 + shownRecent.size, selected)
}

/** [chosen] becomes the newest recent base; bases no longer among [branches] are dropped. */
fun pushRecent(recent: List<String>, chosen: String, branches: List<String>): List<String> =
    (listOf(chosen) + recent.filter { it != chosen && it in branches }).take(MAX_RECENT_BASES)

/**
 * The branch `origin/HEAD` points at ([originHead], e.g. `origin/main`); a repository without `origin` has no such
 * pointer, so its default is whichever one of `main` and `master` exists locally.
 */
fun defaultBranch(remotes: List<String>, originHead: String?, local: List<String>): String {
    if ("origin" in remotes) return checkNotNull(originHead) { "origin/HEAD is not set; run: git remote set-head origin -a" }
    val candidates = local.filter { it == "main" || it == "master" }
    check(candidates.size == 1) { "no origin remote and the local branches main/master found are $candidates: cannot tell the default branch" }
    return candidates.single()
}

/** `<base>-<date>-<first 4 of session [id]>`, the base reduced to letters and digits: it names both the worktree directory and its branch. */
fun worktreeName(base: String, date: LocalDate, id: String): String = "${dirName(base)}-$date-${id.take(4)}"

/** [branch] reduced to letters, digits and hyphens: the directory of a worktree on it. */
fun dirName(branch: String): String {
    val slug = branch.replace(Regex("[^A-Za-z0-9]+"), "-").trim('-')
    check(slug.isNotEmpty()) { "branch '$branch' has no letters or digits" }
    return slug
}

/** A relative [setting] resolves against [mainRoot]; [Path.resolve] returns an absolute one unchanged. */
fun worktreePath(mainRoot: Path, setting: String, name: String): Path = mainRoot.resolve(setting).resolve(name)

/** `for-each-ref --format=%(refname)` output to short names, without the `<remote>/HEAD` pointers. */
fun parseBranches(refs: String): List<String> = refs.lines().filter { it.isNotEmpty() && !(it.startsWith("refs/remotes/") && it.endsWith("/HEAD")) }
    .map { it.removePrefix("refs/heads/").removePrefix("refs/remotes/") }

/**
 * The branches of [refs], lines `<refname> <ahead> <behind>` of `%(ahead-behind:HEAD)` newest first, without [branch]
 * and its copies on remotes, nearest first: fewest commits of HEAD they lack (a fork point closer to HEAD), then fewest
 * of their own. A base that moved on since the fork lacks no more than it did, so it stays near the top. Without
 * [keepContaining], refs that lack no commit of HEAD are left out too: as the base of a review they leave nothing to review.
 */
fun nearestBases(refs: String, branch: String, keepContaining: Boolean): List<String> = parseBranches(
    refs.lines().filter { it.isNotEmpty() }.map { line ->
        val fields = line.split(' ')
        check(fields.size == 3) { "unexpected git for-each-ref line: $line" }
        Triple(fields[0], fields[2].toInt(), fields[1].toInt())
    }.filterNot { (ref) -> ref == "refs/heads/$branch" || ref.startsWith("refs/remotes/") && ref.removePrefix("refs/remotes/").substringAfter('/') == branch }
        .filter { keepContaining || it.second > 0 }
        .sortedWith(compareBy({ it.second }, { it.third }))
        .joinToString("\n") { it.first },
)

/**
 * An entry of `git worktree list --porcelain`; [branch] is null on a detached HEAD, [prunableReason] is non-null when git
 * marks the directory missing, [head] is the commit checked out, null for one not read from git.
 */
data class Worktree(val path: Path, val branch: String?, val locked: Boolean, val prunableReason: String? = null, val head: String? = null) {
    constructor(path: Path, branch: String?, locked: Boolean) : this(path, branch, locked, null)
}

/** `git worktree list --porcelain` output: blocks separated by an empty line, each opening with `worktree <path>`; the main checkout first. */
fun parseWorktrees(porcelain: String): List<Worktree> = porcelain.trim().split(Regex("\\r?\\n\\r?\\n+")).filter { it.isNotEmpty() }.map { block ->
    val lines = block.lines()
    check(lines.first().startsWith("worktree ")) { "unexpected git worktree list entry: $block" }
    val prunable = lines.firstOrNull { it == "prunable" || it.startsWith("prunable ") }
        ?.removePrefix("prunable")?.trim()?.ifEmpty { "gitdir file points to non-existent location" }
    Worktree(
        Path.of(lines.first().removePrefix("worktree ")),
        lines.firstOrNull { it.startsWith("branch refs/heads/") }?.removePrefix("branch refs/heads/"),
        lines.any { it == "locked" || it.startsWith("locked ") },
        prunable,
        lines.firstOrNull { it.startsWith("HEAD ") }?.removePrefix("HEAD "),
    )
}

/**
 * Why the linked worktree [tree] of [all] (every worktree of its repository, the main checkout first) must stay whatever
 * its user accepts to lose, null when nothing is in the way. [inUse] says whether a session has a directory at or under a path.
 */
fun removalBlock(all: List<Worktree>, tree: Worktree, inUse: (Path) -> Boolean): String? {
    val nested = all.filter { it != tree && it.path.normalize().startsWith(tree.path.normalize()) }
    return when {
        tree == all.first() -> "${tree.path} is the main checkout."
        tree.locked -> "${tree.path} is locked."
        inUse(tree.path) -> "A session is running in ${tree.path}, or a tab of one is open."
        nested.isNotEmpty() -> "${tree.path} contains ${nested.joinToString { it.path.toString() }}, which would go with it."
        else -> null
    }
}

/**
 * Answers "Continue without using this MCP server" for [worktree] in advance: `claude` reads `.mcp.json` from its cwd
 * and every directory above, and asks about each server not yet in `enabledMcpjsonServers` or `disabledMcpjsonServers`
 * of the cwd's `.claude/settings.local.json`, which a new worktree lacks (gitignored) or has as copied by
 * `.worktreeinclude`. Every such undecided server is added to `disabledMcpjsonServers`; decided ones stay as they are.
 */
fun declineProjectMcpServers(worktree: Path) {
    val servers = discoverProjectMcpServers(worktree).toSet()
    val file = worktree.resolve(".claude/settings.local.json")
    val settings = if (file.exists()) JsonParser.parseString(file.readText()).asJsonObject else JsonObject()
    fun names(key: String) = settings.getAsJsonArray(key)?.map { it.asString }.orEmpty()
    val undecided = servers - (names("enabledMcpjsonServers") + names("disabledMcpjsonServers")).toSet()
    if (undecided.isEmpty()) return
    settings.add("disabledMcpjsonServers", JsonArray().apply { (names("disabledMcpjsonServers") + undecided.sorted()).forEach(::add) })
    file.parent.createDirectories()
    file.writeText(GsonBuilder().setPrettyPrinting().create().toJson(settings))
}

/** Sorted MCP server names declared in `.mcp.json` files at or above [dir]. */
fun discoverProjectMcpServers(dir: Path): List<String> = generateSequence(dir.toAbsolutePath()) { it.parent }
    .map { it.resolve(".mcp.json") }
    .filter { it.exists() }
    .flatMap { file ->
        runCatching { JsonParser.parseString(file.readText()).asJsonObject.getAsJsonObject("mcpServers")?.keySet().orEmpty() }
            .getOrDefault(emptySet())
    }
    .distinct()
    .sorted()
    .toList()

/** The branch a session [id] works on that was asked to stay apart from [base] and given no name: with one of its own no commit of it moves [base]. */
fun ownBranch(base: String, date: LocalDate, id: String): String = "worktree-" + worktreeName(base, date, id)

/** Copies [files], relative to [mainRoot], to the same relative paths in [worktree]. */
fun copyIncluded(mainRoot: Path, worktree: Path, files: List<String>) {
    for (file in files) {
        val target = worktree.resolve(file)
        target.parent.createDirectories()
        Files.copy(mainRoot.resolve(file), target, StandardCopyOption.COPY_ATTRIBUTES)
    }
}
