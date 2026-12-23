package dev.myair.review

import com.google.gson.GsonBuilder
import dev.myair.actions.Git
import dev.myair.store.PromptFiles
import dev.myair.store.QuickReviewConfig
import dev.myair.store.QuickReviewer
import dev.myair.store.quickReviewerSlug
import java.nio.file.Path

/** Pre-flight git + semantic diff summary prepared off-EDT before launching the Quick Review conductor session. */
data class QuickReviewPreflight(
    val branch: String,
    val base: String,
    val mergeBase: String? = null,
    val head: String? = null,
    val signalFiles: List<String> = emptyList(),
    val noiseFiles: Map<String, Set<DiffNoiseTag>> = emptyMap(),
    val prNumber: Int? = null,
    val context: String? = null,
) {
    val range: String? get() = if (mergeBase != null && head != null) "$mergeBase..$head" else null
}

private val QUICK_REVIEW_NOISE_TAGS = setOf(
    DiffNoiseTag.LOCKFILE,
    DiffNoiseTag.GENERATED,
    DiffNoiseTag.IMPORTS_ONLY,
    DiffNoiseTag.FORMATTING_ONLY,
)

/** Splits changed file paths into signal files (including tests) and deterministic noise files using [classifyFilePath]. */
fun classifyQuickReviewFiles(
    paths: List<String>,
    filterNoise: Boolean = true,
): Pair<List<String>, Map<String, Set<DiffNoiseTag>>> {
    if (!filterNoise) return paths to emptyMap()
    val signal = mutableListOf<String>()
    val noise = linkedMapOf<String, Set<DiffNoiseTag>>()
    for (path in paths) {
        val noiseTags = classifyFilePath(path).tags.filterTo(linkedSetOf()) { it in QUICK_REVIEW_NOISE_TAGS }
        if (noiseTags.isNotEmpty()) noise[path] = noiseTags else signal += path
    }
    return signal to noise
}

/** Reads git diff state off-EDT and runs deterministic noise classification (zero LLM tokens). */
fun buildQuickReviewPreflight(
    dir: Path,
    branch: String,
    base: String,
    prNumber: Int? = null,
    context: String? = null,
    filterNoise: Boolean = true,
): QuickReviewPreflight {
    val head = runCatching { Git.run(dir, "rev-parse", "HEAD").trim().ifEmpty { null } }.getOrNull()
    val mergeBase = runCatching { Git.run(dir, "merge-base", base, "HEAD").trim().ifEmpty { null } }.getOrNull()
    val changedPaths = runCatching { Git.state(dir, base)?.changes.orEmpty().map { it.path } }.getOrElse { emptyList() }
    val (signal, noise) = classifyQuickReviewFiles(changedPaths, filterNoise)
    return QuickReviewPreflight(
        branch = branch,
        base = base,
        mergeBase = mergeBase,
        head = head,
        signalFiles = signal,
        noiseFiles = noise,
        prNumber = prNumber,
        context = context?.trim()?.ifEmpty { null },
    )
}

/**
 * Compact single-line JSON for Claude Code `--agents <json>` defining each enabled reviewer as a custom subagent.
 * Passed via argv to the main conductor session so reviewers run as hidden background subagents.
 */
fun quickReviewAgentsJson(reviewers: List<QuickReviewer>): String {
    val enabled = reviewers.filter { it.enabled }
    require(enabled.isNotEmpty()) { "At least one quick reviewer must be enabled." }
    val map = linkedMapOf<String, Map<String, Any>>()
    for (r in enabled) {
        val entry = linkedMapOf<String, Any>(
            "description" to r.description,
            "prompt" to r.prompt,
        )
        r.model?.let { entry["model"] = it }
        r.effort?.let { entry["effort"] = it }
        map[quickReviewerSlug(r.name)] = entry
    }
    return GsonBuilder().disableHtmlEscaping().create().toJson(map)
}

/**
 * System prompt written to a prompt file (`--append-system-prompt-file`) for the Quick Review conductor session.
 * Instructs the main session to fan out to its enabled reviewers as background subagents, synthesize top evidence-backed
 * findings, and propose deterministic prevention checks.
 */
fun quickReviewConductorSystemPrompt(
    preflight: QuickReviewPreflight,
    reviewers: List<QuickReviewer>,
    includePrevention: Boolean = true,
): String {
    val enabled = reviewers.filter { it.enabled }
    require(enabled.isNotEmpty()) { "At least one quick reviewer must be enabled." }
    return buildString {
        append("# My Air Quick Review\n\n")
        append("You are the conductor and synthesizer of a lightweight Quick Review for branch `${preflight.branch}` against `${preflight.base}`")
        preflight.prNumber?.let { append(" (PR #$it)") }
        append(".\n")
        preflight.range?.let { append("- Git range: `$it`\n") }
        preflight.context?.let { append("- Stated goal / PR context: $it\n") }
        append("- Changed files (signal): ${preflight.signalFiles.size}\n")
        if (preflight.signalFiles.isNotEmpty()) {
            preflight.signalFiles.take(60).forEach { append("  - `$it`\n") }
            if (preflight.signalFiles.size > 60) append("  - ... and ${preflight.signalFiles.size - 60} more\n")
        }
        if (preflight.noiseFiles.isNotEmpty()) {
            append("- Filtered noise files (skip unless directly relevant): ${preflight.noiseFiles.size}\n")
            preflight.noiseFiles.entries.take(25).forEach { (path, tags) ->
                append("  - `$path` (${tags.joinToString(", ") { it.label }})\n")
            }
            if (preflight.noiseFiles.size > 25) append("  - ... and ${preflight.noiseFiles.size - 25} more\n")
        }
        append("\n## Workflow\n\n")
        append("1. **Delegate in parallel using background subagents:** Immediately launch the following ${enabled.size} custom subagents in parallel with `run_in_background: true` (so they stay hidden from the session tree and report back to you):\n")
        for (r in enabled) {
            val slug = quickReviewerSlug(r.name)
            val meta = listOfNotNull(r.model?.let { "model: $it" }, r.effort?.let { "effort: $it" }).joinToString(", ")
            append("   - **`$slug`** (${r.name}${if (meta.isNotEmpty()) "; $meta" else ""}): ${r.description}\n")
        }
        append("   Give each subagent the branch (`${preflight.branch}`), base (`${preflight.base}`), git range, PR context, and the signal file list above. Tell each subagent to return concise findings with exact `file:line` and concrete failure scenarios.\n")
        append("2. **Wait for all background subagents** to finish, then synthesize their reports.\n")
        append("3. **Synthesize one concise final report** with these exact sections:\n")
        append("   - **What this change does & Completeness check**: 3-5 line summary of the change, followed by Done / Partial / Missed against the stated goal or PR context.\n")
        append("   - **Top findings (max 7)**: Deduplicate across reviewers, note agreement when multiple reviewers flagged the same issue, and **drop any finding that lacks an exact `file:line` and a concrete failure scenario**. Order by severity (Blocker, Major, Minor).\n")
        if (includePrevention) {
            append("   - **Deterministic prevention**: For each real bug class found, propose how to prevent it deterministically in future PRs using this strict priority: **1) compiler/type check → 2) unit or ArchUnit test/invariant → 3) linter/detekt/CI check → 4) git hook** (only suggest prompt/docs notes as a last resort). Include a concrete rule or test sketch for each.\n")
        }
        append("   - **Ready-to-use next step**: End by offering two compact outputs on demand: a fix prompt for an agent or concise PR comments.\n")
    }
}

/** Single-line first message sent after `--` to kick off the Quick Review conductor immediately. */
fun quickReviewFirstMessage(preflight: QuickReviewPreflight): String {
    val prPart = preflight.prNumber?.let { " (PR #$it)" } ?: ""
    return "Start the Quick Review for branch ${preflight.branch}$prPart against ${preflight.base}: launch all configured background reviewer subagents in parallel, wait for their results, and present the synthesized report."
}

/**
 * Builds the `claude` CLI arguments for a Quick Review conductor session.
 * Writes the Markdown system prompt to [promptDir] (`--append-system-prompt-file`) to avoid Windows command-line quoting issues.
 */
fun quickReviewClaudeArgs(
    config: QuickReviewConfig,
    preflight: QuickReviewPreflight,
    promptDir: Path,
    modelOverride: String? = null,
    effortOverride: String? = null,
    reviewersOverride: List<QuickReviewer>? = null,
    includePreventionOverride: Boolean? = null,
): List<String> {
    val reviewers = (reviewersOverride ?: config.reviewers).filter { it.enabled }
    require(reviewers.isNotEmpty()) { "At least one quick reviewer must be enabled." }
    val model = modelOverride?.trim()?.ifEmpty { null } ?: config.model
    val effort = effortOverride?.trim()?.ifEmpty { null } ?: config.effort
    val includePrevention = includePreventionOverride ?: config.includePrevention
    val promptFile = PromptFiles.write(promptDir, quickReviewConductorSystemPrompt(preflight, reviewers, includePrevention))
    return buildList {
        model?.let { add("--model"); add(it) }
        effort?.let { add("--effort"); add(it) }
        add("--agents")
        add(quickReviewAgentsJson(reviewers))
        add("--append-system-prompt-file")
        add(promptFile.toString())
        add("--")
        add(quickReviewFirstMessage(preflight))
    }
}

/** Tab title for a Quick Review session. */
fun quickReviewTabTitle(branch: String, prNumber: Int? = null): String =
    if (prNumber != null) "Quick Review: PR #$prNumber ($branch)" else "Quick Review: $branch"
