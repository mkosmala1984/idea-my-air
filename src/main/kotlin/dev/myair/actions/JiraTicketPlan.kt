package dev.myair.actions

import com.google.gson.JsonParser
import java.nio.file.Path

/** High-level work category derived from a Jira issue type, controlling the new session's starting prompt. */
enum class JiraCategory(val label: String) {
    BUG("Bug"),
    FEATURE("Feature"),
    TASK("Task"),
}

/** Structured result returned by Haiku after reading a Jira ticket via MCP tools. */
data class JiraTicketAnalysis(
    val issueKey: String,
    val summary: String,
    val issueType: String,
    val category: JiraCategory,
    val fixVersions: List<String>,
    val branchSlug: String,
    val baseBranch: String?,
    val baseBranchReason: String?,
)

/** Deterministic git/worktree operation selected for a Jira ticket. */
sealed interface JiraWorktreePlan {
    val branchName: String

    /** An existing worktree already has a matching branch for this ticket: reuse it and pull. */
    data class ReuseWorktree(val match: BranchMatch) : JiraWorktreePlan {
        override val branchName: String get() = match.name
    }

    /** A matching branch exists (local or remote-only) without a worktree: attach a worktree to it and pull/ff. */
    data class AttachBranch(val match: BranchMatch, val baseBranch: String) : JiraWorktreePlan {
        override val branchName: String get() = match.name
    }

    /** No matching branch exists: create [branchName] off [baseBranch] in a new worktree. */
    data class CreateBranch(override val branchName: String, val baseBranch: String) : JiraWorktreePlan
}

/** JSON schema enforced via `claude -p --json-schema` for [JiraTicketAnalysis]. */
const val JIRA_ANALYSIS_SCHEMA =
    """{"type":"object","properties":{"issue_key":{"type":"string"},"summary":{"type":"string"},"issue_type":{"type":"string"},"category":{"type":"string","enum":["bug","feature","task"]},"fix_versions":{"type":"array","items":{"type":"string"}},"branch_slug":{"type":"string"},"base_branch":{"type":["string","null"]},"base_branch_reason":{"type":["string","null"]}},"required":["issue_key","summary","issue_type","category","fix_versions","branch_slug","base_branch","base_branch_reason"],"additionalProperties":false}"""

private val URL_REGEX = Regex("""https?://\S+""")
private val SLUG_SANITIZE = Regex("[^a-z0-9]+")

/** Extracts the first Jira issue key from a Jira URL or plain text (e.g. `https://.../browse/ABC-1234` -> `ABC-1234`). */
fun extractJiraKey(input: String): String? = ticketKey(input)

/** Extracts the first HTTP(S) URL from [input], or null when none is present. */
fun extractJiraUrl(input: String): String? = URL_REGEX.find(input.trim())?.value?.trimEnd(')', ']', '.', ',')

/**
 * Returns trimmed [clipboard] text when it looks like a Jira ticket link or key (single-line and carrying a key),
 * else an empty string so unrelated clipboard contents do not pre-fill the input field.
 */
fun clipboardJiraInput(clipboard: String?): String {
    val trimmed = clipboard?.trim().orEmpty()
    if (trimmed.isEmpty() || '\n' in trimmed || trimmed.length > 300) return ""
    return if (extractJiraKey(trimmed) != null) trimmed else ""
}

/**
 * Selects up to [limit] candidate base branches to show Haiku: [defaultBranch] first, then branches matching common
 * integration/release patterns (`main`, `master`, `develop`, `release/`, `hotfix/`, `highway`), then the rest.
 */
fun candidateBaseBranches(branches: List<String>, defaultBranch: String, limit: Int = 80): List<String> {
    fun isPriority(name: String): Boolean {
        val bare = name.substringAfter('/', name).lowercase()
        val full = name.lowercase()
        return name == defaultBranch ||
            bare in setOf("main", "master", "develop", "dev", "trunk") ||
            full.contains("release/") ||
            full.contains("highway") ||
            full.contains("hotfix/")
    }
    val priority = branches.filter(::isPriority).distinct()
    val rest = branches.filterNot { it in priority.toSet() }
    return (priority + rest).take(limit)
}

/** Prompt instructing Haiku to read the Jira issue via MCP tools and return a [JiraTicketAnalysis] JSON object. */
fun jiraAnalysisPrompt(
    input: String,
    issueKey: String,
    branches: List<String>,
    defaultBranch: String,
    baseBranchOverride: String?,
    baseBranchRules: String,
): String = buildString {
    appendLine("Read Jira issue $issueKey (input: $input) using the Jira tools and fill the JSON schema strictly.")
    appendLine()
    appendLine("Requirements:")
    appendLine("- issue_key: exact Jira issue key (e.g. $issueKey).")
    appendLine("- summary: concise ticket title from Jira.")
    appendLine("- issue_type: exact Jira issue type name (e.g. Bug, Story, Task, Improvement, Sub-task).")
    appendLine("- category: \"bug\" for bugs/defects/incidents, \"feature\" for stories/features/improvements/enhancements/epics, \"task\" for tasks/sub-tasks/chores/spikes.")
    appendLine("- fix_versions: list of Fix Version names on the issue (empty array if none).")
    appendLine("- branch_slug: 2 to 6 lowercase English words joined by hyphens describing the issue, WITHOUT the issue key (e.g. fix-login-timeout).")
    if (baseBranchOverride != null) {
        appendLine("- base_branch: \"$baseBranchOverride\" (already chosen by the user).")
        appendLine("- base_branch_reason: \"Selected by user\".")
    } else {
        appendLine("- base_branch: pick the best base branch from the repository's available branches below, using the issue's Fix Versions and the base branch rules. Prefer a remote-tracking ref (e.g. origin/...) when available. Fall back to \"$defaultBranch\" if no rule applies.")
        appendLine("- base_branch_reason: one short sentence explaining why that base branch was chosen (e.g. which Fix Version matched).")
        if (baseBranchRules.isNotBlank()) {
            appendLine()
            appendLine("Base branch rules:")
            appendLine(baseBranchRules.trim())
        }
        appendLine()
        appendLine("Default branch: $defaultBranch")
        appendLine("Available branches:")
        candidateBaseBranches(branches, defaultBranch).forEach { appendLine("- $it") }
    }
}.trim()

/** CLI arguments invoking Haiku with Jira MCP tools enabled and structured JSON output, leaving no saved transcript. */
fun jiraAnalysisArgs(claude: Path, jiraTools: List<String>): List<String> = listOf(
    claude.toString(), "-p", "--model", "haiku", "--no-session-persistence", "--output-format", "json",
    "--json-schema", JIRA_ANALYSIS_SCHEMA.replace("\"", "\\\""),
) + (if (jiraTools.isEmpty()) emptyList() else listOf("--allowedTools") + jiraTools)

/** Parses `claude -p --output-format json`'s envelope into a [JiraTicketAnalysis]. */
fun parseJiraTicketAnalysis(stdout: String, fallbackKey: String): JiraTicketAnalysis {
    val envelope = JsonParser.parseString(stdout).asJsonObject
    check(envelope["is_error"]?.asBoolean != true) { "Haiku failed: ${envelope["result"]?.asString}" }
    val reply = envelope["structured_output"]?.takeIf { it.isJsonObject }?.asJsonObject
    checkNotNull(reply) { "Haiku gave no structured output: $stdout" }

    fun reqString(key: String): String {
        val el = reply[key]
        check(el != null && el.isJsonPrimitive && el.asJsonPrimitive.isString) { "missing string '$key' in Haiku output: $stdout" }
        return el.asString.trim()
    }
    fun optString(key: String): String? {
        val el = reply[key] ?: return null
        if (el.isJsonNull) return null
        check(el.isJsonPrimitive && el.asJsonPrimitive.isString) { "non-string '$key' in Haiku output: $stdout" }
        return el.asString.trim().ifEmpty { null }
    }
    fun reqStringList(key: String): List<String> {
        val el = reply[key]
        check(el != null && el.isJsonArray) { "missing array '$key' in Haiku output: $stdout" }
        return el.asJsonArray.map { item ->
            check(item.isJsonPrimitive && item.asJsonPrimitive.isString) { "non-string item in '$key': $stdout" }
            item.asString.trim()
        }.filter { it.isNotEmpty() }
    }

    val issueKey = reqString("issue_key").ifEmpty { fallbackKey }
    val summary = reqString("summary")
    val issueType = reqString("issue_type").ifEmpty { "Task" }
    val category = when (reqString("category").lowercase()) {
        "bug" -> JiraCategory.BUG
        "feature" -> JiraCategory.FEATURE
        "task" -> JiraCategory.TASK
        else -> error("unexpected category '${reply["category"]}' in Haiku output: $stdout")
    }
    val fixVersions = reqStringList("fix_versions")
    val rawSlug = reqString("branch_slug")
    val cleanSlug = sanitizeSlug(rawSlug, issueKey)
    check(cleanSlug.isNotEmpty()) { "Haiku answered with an empty branch slug: $rawSlug" }

    return JiraTicketAnalysis(
        issueKey = issueKey,
        summary = summary,
        issueType = issueType,
        category = category,
        fixVersions = fixVersions,
        branchSlug = cleanSlug,
        baseBranch = optString("base_branch"),
        baseBranchReason = optString("base_branch_reason"),
    )
}

/** Normalizes a model-provided slug into lowercase hyphenated words, stripping a leading [issueKey] if echoed. */
internal fun sanitizeSlug(raw: String, issueKey: String): String {
    val lower = raw.trim().lowercase()
    val withoutKey = lower.removePrefix(issueKey.lowercase()).trimStart('-', '_', ' ')
    return SLUG_SANITIZE.replace(withoutKey, "-").trim('-')
}

/**
 * Resolves the concrete base branch in [branches] from an explicit [override] or Haiku's [suggested] branch.
 * When a bare branch name (e.g. `release/highway`) has a remote-tracking counterpart (`origin/release/highway`),
 * the remote ref is preferred so a new branch starts from the latest fetched commit. Falls back to [defaultBranch].
 */
fun resolveBaseBranch(
    suggested: String?,
    override: String?,
    branches: List<String>,
    remotes: Set<String>,
    defaultBranch: String,
): String {
    if (override != null && override in branches) return override
    val candidate = suggested?.trim()?.takeIf { it.isNotEmpty() } ?: return defaultBranch
    val branchSet = branches.toSet()

    // Prefer origin/<candidate> if candidate is a bare branch name and origin/<candidate> exists.
    val hasRemotePrefix = remotes.any { candidate.startsWith("$it/") }
    if (!hasRemotePrefix) {
        if ("origin/$candidate" in branchSet) return "origin/$candidate"
        for (remote in remotes.sorted()) {
            if ("$remote/$candidate" in branchSet) return "$remote/$candidate"
        }
    }
    if (candidate in branchSet) return candidate

    // Case-insensitive match, preferring origin/.
    val lower = candidate.lowercase()
    if (!hasRemotePrefix) {
        branches.firstOrNull { it.equals("origin/$candidate", ignoreCase = true) }?.let { return it }
    }
    branches.firstOrNull { it.lowercase() == lower }?.let { return it }
    return defaultBranch
}

/**
 * Chooses the deterministic worktree action for [analysis]:
 * 1. Reuse an existing worktree already holding a matching branch for the ticket.
 * 2. Attach a new worktree to an existing matching branch (local or remote-only).
 * 3. Create a new branch `<issueKey>-<branchSlug>` off [resolvedBase] in a new worktree.
 */
fun planJiraWorktree(
    analysis: JiraTicketAnalysis,
    matchingBranches: List<BranchMatch>,
    resolvedBase: String,
    customBranchName: String? = null,
): JiraWorktreePlan {
    matchingBranches.firstOrNull { it.worktree != null }?.let { return JiraWorktreePlan.ReuseWorktree(it) }
    matchingBranches.firstOrNull()?.let { return JiraWorktreePlan.AttachBranch(it, resolvedBase) }
    val branch = customBranchName?.trim()?.takeIf { it.isNotEmpty() } ?: branchName(analysis.issueKey, analysis.branchSlug)
    return JiraWorktreePlan.CreateBranch(branch, resolvedBase)
}

/** Builds the initial message sent to the new Claude session based on the ticket's [JiraCategory] and workspace state. */
fun jiraSessionPrompt(
    ticketInput: String,
    analysis: JiraTicketAnalysis,
    branchName: String,
    baseBranch: String?,
    reusedWorktree: Boolean,
    pullResult: PullResult?,
): String = buildString {
    val url = extractJiraUrl(ticketInput)
    appendLine("Jira ticket: ${analysis.issueKey}" + if (analysis.summary.isNotBlank()) " — ${analysis.summary}" else "")
    if (url != null) appendLine("URL: $url")
    appendLine("Type: ${analysis.issueType} (${analysis.category.label})")
    if (analysis.fixVersions.isNotEmpty()) appendLine("Fix versions: ${analysis.fixVersions.joinToString(", ")}")
    appendLine("Branch: $branchName" + (baseBranch?.let { " (base: $it)" } ?: ""))
    if (reusedWorktree) {
        appendLine("Workspace: Reused existing worktree.")
    }
    when (pullResult?.outcome) {
        PullOutcome.UPDATED -> appendLine("Git pull: Fast-forwarded (${pullResult.detail}).")
        PullOutcome.SKIPPED_DIRTY -> appendLine("Note: Skipped git pull because the existing worktree has uncommitted changes.")
        PullOutcome.FAILED_DIVERGED -> appendLine("Note: git pull --ff-only could not fast-forward (${pullResult.detail ?: "branch diverged"}); review git status before continuing.")
        PullOutcome.UP_TO_DATE, PullOutcome.SKIPPED_NO_UPSTREAM, null -> Unit
    }
    appendLine()
    when (analysis.category) {
        JiraCategory.BUG -> append(
            "Read the full Jira ticket ${analysis.issueKey} using the Jira tools (description, comments, reproduction steps, and linked issues). " +
                "Analyze the bug, locate the root cause in this codebase, implement a fix with appropriate tests, and verify it."
        )
        JiraCategory.FEATURE -> append(
            "Read the full Jira ticket ${analysis.issueKey} using the Jira tools (description, acceptance criteria, comments, and linked issues). " +
                "Verify its assumptions, requirements, edge cases, and architectural fit against the current codebase. " +
                "Summarize your findings, highlight any gaps or conflicting assumptions, and propose an implementation plan before making code changes."
        )
        JiraCategory.TASK -> append(
            "Read the full Jira ticket ${analysis.issueKey} using the Jira tools (description, comments, and linked issues). " +
                "Analyze the scope in this codebase, verify any prerequisites or edge cases, and outline your plan before proceeding."
        )
    }
}.trim()
