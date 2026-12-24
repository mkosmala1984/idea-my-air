package dev.myair.claude

import com.google.gson.JsonParser
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * What trusting a session's directory means, as `claude` decides it: trust of any of [accepted] covers the directory, and
 * a yes given there is recorded for [folder], the whole repository or, outside one, the directory alone.
 */
data class TrustScope(val folder: Path, val accepted: List<Path>)

/**
 * Inside a repository trust reaches from the folders between [dir] and the top of its work tree, and for a linked worktree
 * from the main checkout, but never from above the repository; outside one from every folder above. Reads files, runs no git.
 */
fun trustScope(dir: Path): TrustScope {
    val real = dir.toRealPath()
    val top = generateSequence(real) { it.parent }.firstOrNull { it.resolve(".git").exists() }
        ?: return TrustScope(real, generateSequence(real) { it.parent }.toList())
    val main = mainCheckoutOf(top)
    return TrustScope(main ?: top, generateSequence(real) { it.parent }.takeWhile { it.startsWith(top) }.toList() + listOfNotNull(main))
}

/**
 * The checkout the linked worktree [top] belongs to, null when it is none. A `.git` file can name any repository, so a
 * folder counts as a worktree only when that repository names it too; else it could borrow the trust of another one.
 */
private fun mainCheckoutOf(top: Path): Path? {
    val dotGit = top.resolve(".git").takeIf { it.isRegularFile() } ?: return null
    val gitDir = top.resolve(dotGit.readText().trim().removePrefix("gitdir: ")).normalize()
    val common = gitDir.parent?.parent ?: return null
    if (gitDir.parent.name != "worktrees" || common.name != ".git" || !common.isDirectory()) return null
    val back = gitDir.resolve("gitdir").takeIf { it.isRegularFile() }?.let { gitDir.resolve(it.readText().trim()).normalize() }
    if (back == null || !back.exists() || back.toRealPath() != dotGit.toRealPath()) return null
    return common.toRealPath().parent
}

/** Whether [scope] is trusted by the record `claude` keeps in [claudeJson] (`~/.claude.json`, or `.claude.json` of a profile's directory). */
fun trustedByClaude(claudeJson: Path, scope: TrustScope): Boolean {
    if (!claudeJson.exists()) return false
    val projects = JsonParser.parseString(claudeJson.readText()).asJsonObject["projects"]?.asJsonObject ?: return false
    return scope.accepted.any { projects[it.invariantSeparatorsPathString]?.asJsonObject?.get("hasTrustDialogAccepted")?.asBoolean == true }
}
