package dev.myair.worktrees

import com.google.gson.JsonParser
import dev.myair.actions.Git
import dev.myair.actions.runClaude
import dev.myair.editor.claudeExecutable
import dev.myair.store.Homes
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories

/** Haiku assessment of uncommitted changes in a linked worktree. */
enum class DiffImportance(val label: String) {
    DISPOSABLE("Likely Disposable"),
    UNCERTAIN("Review Recommended"),
    IMPORTANT("Important Changes"),
}

/** Cached assessment result for a worktree's uncommitted state. */
data class DiffAssessment(
    val importance: DiffImportance,
    val summary: String,
    val signature: String,
    val assessedAt: Instant,
)

/** JSON schema enforced via `claude --json-schema`. */
const val DIFF_ASSESSMENT_SCHEMA =
    """{"type":"object","properties":{"importance":{"type":"string","enum":["disposable","uncertain","important"]},"summary":{"type":"string"}},"required":["importance","summary"],"additionalProperties":false}"""

/** Builds the prompt sent to Haiku via stdin for assessing uncommitted changes in a worktree. */
fun diffAssessmentPrompt(
    worktreeName: String,
    branch: String?,
    merged: Boolean,
    commitsAhead: Int?,
    diffExcerpt: String,
): String = buildString {
    appendLine("You are helping a developer decide whether uncommitted changes in a git worktree are safe to discard before deleting the worktree.")
    appendLine("Classify the uncommitted changes as:")
    appendLine("- \"disposable\": clearly temporary/throwaway (debug logs, scratch notes, formatting noise, local IDE/tool config, generated artifacts, or redundant with an already merged branch).")
    appendLine("- \"important\": real unfinished feature work, bug fixes, tests, or meaningful code/docs that would be painful to lose.")
    appendLine("- \"uncertain\": ambiguous or not enough context to be confident.")
    appendLine("In \"summary\", explain in 1-2 concise sentences what the uncommitted changes appear to be.")
    appendLine()
    appendLine("Worktree: $worktreeName")
    appendLine("Branch: ${branch ?: "detached"}")
    appendLine("Branch merged into base: $merged")
    if (commitsAhead != null) appendLine("Commits ahead of base: $commitsAhead")
    appendLine()
    appendLine(diffExcerpt)
}

/** Arguments for invoking Haiku without tools, MCP servers, or transcript persistence. */
fun diffAssessmentArgs(claude: Path): List<String> = listOf(
    claude.toString(),
    "-p",
    "--model", "haiku",
    "--no-session-persistence",
    "--output-format", "json",
    "--json-schema", DIFF_ASSESSMENT_SCHEMA.replace("\"", "\\\""),
    "--tools", "",
    "--strict-mcp-config",
    "--setting-sources", "project",
)

/** Parses `claude -p --output-format json` stdout into a [DiffAssessment]. */
fun parseDiffAssessment(stdout: String, signature: String, now: Instant = Instant.now()): DiffAssessment {
    val envelope = JsonParser.parseString(stdout).asJsonObject
    check(envelope["is_error"]?.asBoolean != true) { "claude failed: ${envelope["result"]?.asString}" }
    val reply = envelope["structured_output"]?.takeIf { it.isJsonObject }?.asJsonObject
    checkNotNull(reply) { "claude gave no structured output: $stdout" }
    val rawImportance = reply["importance"]?.takeIf { it.isJsonPrimitive }?.asString
    val summary = reply["summary"]?.takeIf { it.isJsonPrimitive }?.asString?.trim()
    val importance = when (rawImportance) {
        "disposable" -> DiffImportance.DISPOSABLE
        "uncertain" -> DiffImportance.UNCERTAIN
        "important" -> DiffImportance.IMPORTANT
        else -> null
    }
    check(importance != null && !summary.isNullOrBlank()) { "claude answered off the schema: $stdout" }
    return DiffAssessment(importance, summary, signature, now)
}

/** Reads uncommitted diff excerpt from [item] and asks Haiku to assess its importance. Off EDT. */
fun assessWorktreeDiff(
    item: WorktreeItem,
    claude: Path = claudeExecutable().toPath(),
    timeout: Duration = Duration.ofMinutes(2),
): DiffAssessment {
    val excerpt = Git.uncommittedDiffExcerpt(item.path)
    check(excerpt.isNotBlank()) { "No uncommitted changes found in ${item.path}." }
    val prompt = diffAssessmentPrompt(
        worktreeName = item.name,
        branch = item.branch,
        merged = item.isMerged,
        commitsAhead = item.commitsAhead,
        diffExcerpt = excerpt,
    )
    val workDir = Homes.myAir.resolve("analysis").createDirectories()
    val stdout = runClaude(diffAssessmentArgs(claude), workDir, prompt, timeout)
    return parseDiffAssessment(stdout, item.dirtySignature)
}
