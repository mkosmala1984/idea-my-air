package dev.myair.review

import dev.myair.actions.RangeSize
import dev.myair.actions.windowsArgument
import dev.myair.store.BranchReview
import dev.myair.store.Reviewer

/** The reviewer's system prompt, one line: a Windows command line passes it whole. It names the folder by id, which a rename keeps. */
fun reviewerPrompt(folderId: String, run: String, review: BranchReview, mergeBase: String, head: String, range: String, size: RangeSize) =
    "You are a code reviewer in My Air review folder $folderId, run $run, of branch ${review.branch} against ${review.base} (merge base $mergeBase, head $head). " +
        "Review only the changes in the git range $range (${size.commits} commits, ${size.files} files; git diff $range) and read the surrounding code as needed. " +
        "If git diff $range is empty, call my_air_review_report with no findings and one question saying so, and stop. " +
        "At the end call my_air_review_report exactly once with folder '$folderId', run '$run', commit '${range.substringAfter("..")}' (the end of the range), " +
        "your findings and your questions; report no findings as an empty list. Do not change any file."

/** The review manager's system prompt, one line. It names the folder by id, which a rename keeps. */
fun reviewManagerPrompt(folderId: String, review: BranchReview) =
    "You manage the review of branch ${review.branch} against ${review.base} (work tree ${review.dir}, ${review.pr?.let { "PR #$it" } ?: "no PR"}) in My Air review folder $folderId. " +
        "Read it with my_air_review_get and change it only with my_air_review_apply, passing folder '$folderId'. " +
        "The review's base is the folder's base, ${review.base}; it wins over branch.${review.branch}.myAirBase. Its range is " +
        "merge base..HEAD; my_air_review_get gives the current merge_base, range, commits and files. " +
        "Fill the summary and the chapters (File Lenses, with optional line ranges when a long file spans chapters) of the review with my_air_review_apply, aiming for zero uncategorized files. " +
        "Start no reviewer yourself: the user runs them. " +
        "Reviewer profiles (~/.my-air/review-profiles.json) can be read with my_air_review_profiles_get and updated with my_air_review_profiles_set only when the user asks. " +
        "Publish findings to the pull request only when the user asks. " +
        "Change the state of a finding only on the user's word."

/** The first message of a review's manager, sent once, when its session starts with no transcript. */
const val REVIEW_MANAGER_FIRST_MESSAGE =
    "Read the review with my_air_review_get and the branch's changes against its base, then fill the review's summary and " +
        "its chapters (File Lenses, adding optional ranges when one file belongs to multiple chapters), aiming for zero uncategorized files, with my_air_review_apply. Then tell me in a few lines what the branch does and where to look first."

/** A `{{name}}` placeholder a reviewer prompt may use, expanded from the review and run before `claude --bg` starts. */
data class ReviewerPromptVar(val name: String, val description: String) {
    val placeholder: String get() = "{{$name}}"
}

/** Variables expanded in a reviewer's `prompt` template when a review run starts. */
val REVIEWER_PROMPT_VARS: List<ReviewerPromptVar> = listOf(
    ReviewerPromptVar("range", "Git range to review (start..head)"),
    ReviewerPromptVar("branch", "Reviewed branch name"),
    ReviewerPromptVar("base", "Base branch or ref"),
    ReviewerPromptVar("mergeBase", "Merge base commit SHA"),
    ReviewerPromptVar("head", "HEAD commit SHA"),
    ReviewerPromptVar("pr", "Pull request number (empty if none)"),
    ReviewerPromptVar("dir", "Review worktree directory"),
    ReviewerPromptVar("folderId", "Review folder id for my_air_review_report"),
    ReviewerPromptVar("run", "Reviewer run id (e.g. W1)"),
    ReviewerPromptVar("commits", "Number of commits in the range"),
    ReviewerPromptVar("files", "Number of changed files in the range"),
)

fun reviewerPromptVars(
    folderId: String,
    run: String,
    review: BranchReview,
    mergeBase: String,
    head: String,
    range: String,
    size: RangeSize,
): Map<String, String> = mapOf(
    "range" to range,
    "branch" to review.branch,
    "base" to review.base,
    "mergeBase" to mergeBase,
    "head" to head,
    "pr" to (review.pr?.toString().orEmpty()),
    "dir" to review.dir.toString(),
    "folderId" to folderId,
    "run" to run,
    "commits" to size.commits.toString(),
    "files" to size.files.toString(),
)

private val TEMPLATE_VAR = Regex("\\{\\{([a-zA-Z0-9_]+)}}")

/** Replaces known `{{var}}` placeholders in [template] with values from [vars]; unknown placeholders stay as written. */
fun expandReviewerPrompt(template: String, vars: Map<String, String>): String =
    TEMPLATE_VAR.replace(template) { m -> vars[m.groupValues[1]] ?: m.value }

/** `claude --bg` ignores `--session-id`, so none is passed; the prompt follows `--`. */
fun reviewerArgs(reviewer: Reviewer, prompt: String, vars: Map<String, String> = emptyMap()): List<String> = buildList {
    add("--bg")
    reviewer.model?.let { addAll(listOf("--model", it)) }
    reviewer.effort?.let { addAll(listOf("--effort", it)) }
    val firstMessage = if (vars.isEmpty()) reviewer.prompt else expandReviewerPrompt(reviewer.prompt, vars)
    addAll(listOf("--append-system-prompt", windowsArgument(prompt), "--", windowsArgument(firstMessage)))
}

private val BACKGROUNDED = Regex("^backgrounded · ([0-9a-f]{8})(?: · .*)?$")

/** The job id in what `claude --bg` printed: on a line of its own, with the session's name when it has one, after any notes and warnings. */
fun parseJobId(stdout: String): String =
    stdout.lineSequence().firstNotNullOfOrNull { BACKGROUNDED.find(it.trimEnd()) }?.groupValues?.get(1) ?: error("claude --bg printed no job id:\n$stdout")

/**
 * The commits a run reviews: after the last reviewed commit when [newOnly] and there is one, else from [mergeBase]. A
 * range starting at [head] (a report may name it abbreviated) is empty and throws: no run is recorded for it.
 */
fun rangeFor(review: BranchReview, mergeBase: String, head: String, newOnly: Boolean): String {
    val start = (if (newOnly) reviewedCommit(review) else null) ?: mergeBase
    require(!head.startsWith(start)) { "empty range: $start..$head" }
    return "$start..$head"
}

/**
 * Why a run of [git]'s review cannot start, null when it can: git not read, its error, the state's problem (a base
 * holding HEAD among them), or for [newOnly] no commit since the [reviewed] one.
 */
fun runProblem(git: ReviewGit?, reviewed: String?, newOnly: Boolean): String? = when {
    git == null -> "Git not read yet"
    git.error != null -> git.error
    git.state?.problem != null -> git.state.problem
    newOnly && git.sinceReviewed == 0 -> "No commits since ${checkNotNull(reviewed).take(7)}"
    else -> null
}
