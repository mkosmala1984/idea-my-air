package dev.myair.actions

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import dev.myair.editor.claudeExecutable
import java.nio.file.Path
import java.time.Duration

private val JIRA_ANALYSIS_TIMEOUT: Duration = Duration.ofMinutes(2)

/** All repository and Jira analysis context gathered off the EDT before creating/reusing a worktree. */
data class JiraPreparedContext(
    val repo: GitRepo,
    val remotes: Set<String>,
    val worktrees: List<Worktree>,
    val matchingBranches: List<BranchMatch>,
    val analysis: JiraTicketAnalysis,
    val resolvedBase: String,
    val plan: JiraWorktreePlan,
    val fetchWarning: String? = null,
)

/** Final prepared workspace and launch details ready to open in a new Claude session tab. */
data class JiraLaunchResult(
    val worktreePath: Path,
    val branchName: String,
    val baseBranch: String?,
    val reusedWorktree: Boolean,
    val pullResult: PullResult?,
    val initialPrompt: String,
    val tabTitle: String,
)

/**
 * Fetches `origin`, reads the repository's branches/worktrees, asks Haiku to inspect the Jira ticket via [jiraTools],
 * and computes the deterministic [JiraWorktreePlan]. Runs off the EDT.
 */
fun analyzeJiraTicket(
    dir: Path,
    input: String,
    baseBranchOverride: String?,
    jiraTools: List<String>,
    baseBranchRules: String,
    env: Map<String, String?>,
    onProgress: (String) -> Unit = {},
): JiraPreparedContext {
    val issueKey = checkNotNull(extractJiraKey(input)) { "No Jira issue key found in: $input" }
    val mainRoot = Git.mainRoot(dir)

    onProgress("Fetching remote branches…")
    val fetchWarning = try {
        Git.fetchRemote(mainRoot)
        null
    } catch (e: GitFailure) {
        Logger.getInstance("dev.myair.actions.JiraWorktreeRunner").warn("git fetch failed before Jira ticket analysis", e)
        "Could not fetch from origin (${e.message?.lines()?.lastOrNull { it.isNotBlank() } ?: "offline"}); using local refs."
    }

    onProgress("Reading repository branches and worktrees…")
    val repo = Git.repo(dir)
    val remotes = Git.remotes(repo.mainRoot).toSet()
    val worktrees = Git.worktrees(repo.mainRoot)
    val matchingBranches = findBranches(issueKey, repo.branches, remotes, worktrees)

    onProgress("Analyzing $issueKey with Haiku…")
    val prompt = jiraAnalysisPrompt(
        input = input,
        issueKey = issueKey,
        branches = repo.branches,
        defaultBranch = repo.default,
        baseBranchOverride = baseBranchOverride,
        baseBranchRules = baseBranchRules,
    )
    val args = jiraAnalysisArgs(claudeExecutable().toPath(), jiraTools)
    val stdout = runClaude(args, dir, prompt, JIRA_ANALYSIS_TIMEOUT, env)
    val analysis = parseJiraTicketAnalysis(stdout, issueKey)
    val resolvedBase = resolveBaseBranch(analysis.baseBranch, baseBranchOverride, repo.branches, remotes, repo.default)
    val plan = planJiraWorktree(analysis, matchingBranches, resolvedBase)

    return JiraPreparedContext(
        repo = repo,
        remotes = remotes,
        worktrees = worktrees,
        matchingBranches = matchingBranches,
        analysis = analysis,
        resolvedBase = resolvedBase,
        plan = plan,
        fetchWarning = fetchWarning,
    )
}

/**
 * Executes [plan] against [context]'s repository (reusing an existing worktree with safe `git pull --ff-only`,
 * attaching a worktree to an existing ticket branch, or creating a new branch/worktree off the chosen base).
 * Runs off the EDT.
 */
fun executeJiraWorktreePlan(
    context: JiraPreparedContext,
    plan: JiraWorktreePlan,
    analysis: JiraTicketAnalysis,
    ticketInput: String,
    sessionId: String,
    running: List<Path>,
    onProgress: (String) -> Unit = {},
): JiraLaunchResult {
    val mainRoot = context.repo.mainRoot
    val tabTitle = buildString {
        append(analysis.issueKey)
        if (analysis.summary.isNotBlank()) {
            append(' ')
            append(analysis.summary.take(60))
        }
    }

    return when (plan) {
        is JiraWorktreePlan.ReuseWorktree -> {
            val wtPath = checkNotNull(plan.match.worktree) { "ReuseWorktree has no worktree" }.path
            onProgress("Pulling latest changes in ${plan.branchName}…")
            val pullResult = Git.pullFastForward(wtPath)
            val base = Git.storedBase(mainRoot, plan.branchName) ?: context.resolvedBase
            val prompt = jiraSessionPrompt(ticketInput, analysis, plan.branchName, base, reusedWorktree = true, pullResult = pullResult)
            JiraLaunchResult(wtPath, plan.branchName, base, reusedWorktree = true, pullResult = pullResult, initialPrompt = prompt, tabTitle = tabTitle)
        }
        is JiraWorktreePlan.AttachBranch -> {
            onProgress("Attaching worktree to ${plan.branchName}…")
            if (!plan.match.remoteOnly) {
                val remoteRef = context.remotes.sorted().firstNotNullOfOrNull { r ->
                    "$r/${plan.branchName}".takeIf { it in context.repo.branches }
                }
                if (remoteRef != null) {
                    Git.fastForwardIfUnused(mainRoot, plan.branchName, remoteRef)
                }
            }
            val wtPath = createWorktree(context.repo, plan.match.ref, null, sessionId, running)
            if (Git.storedBase(mainRoot, plan.branchName) == null) {
                Git.setBase(mainRoot, plan.branchName, plan.baseBranch)
            }
            onProgress("Pulling latest changes in ${plan.branchName}…")
            val pullResult = Git.pullFastForward(wtPath)
            val prompt = jiraSessionPrompt(ticketInput, analysis, plan.branchName, plan.baseBranch, reusedWorktree = false, pullResult = pullResult)
            JiraLaunchResult(wtPath, plan.branchName, plan.baseBranch, reusedWorktree = false, pullResult = pullResult, initialPrompt = prompt, tabTitle = tabTitle)
        }
        is JiraWorktreePlan.CreateBranch -> {
            check(Git.isValidBranchName(mainRoot, plan.branchName)) { "Invalid git branch name: ${plan.branchName}" }
            onProgress("Creating branch ${plan.branchName} off ${plan.baseBranch}…")
            if (context.remotes.none { plan.baseBranch.startsWith("$it/") }) {
                val remoteRef = context.remotes.sorted().firstNotNullOfOrNull { r ->
                    "$r/${plan.baseBranch}".takeIf { it in context.repo.branches }
                }
                if (remoteRef != null) {
                    Git.fastForwardIfUnused(mainRoot, plan.baseBranch, remoteRef)
                }
            }
            val wtPath = createWorktree(context.repo, plan.baseBranch, plan.branchName, sessionId, running)
            val prompt = jiraSessionPrompt(ticketInput, analysis, plan.branchName, plan.baseBranch, reusedWorktree = false, pullResult = null)
            JiraLaunchResult(wtPath, plan.branchName, plan.baseBranch, reusedWorktree = false, pullResult = null, initialPrompt = prompt, tabTitle = tabTitle)
        }
    }
}

/** Shows a non-blocking balloon warning when `fetch` or `pull --ff-only` was skipped or failed. */
fun notifyJiraWarnings(project: Project, fetchWarning: String?, pullResult: PullResult?) {
    val warnings = buildList {
        fetchWarning?.let(::add)
        when (pullResult?.outcome) {
            PullOutcome.SKIPPED_DIRTY -> add("Skipped git pull: existing worktree has uncommitted changes.")
            PullOutcome.FAILED_DIVERGED -> add("git pull --ff-only failed (${pullResult.detail ?: "branch diverged"}). Check git status.")
            else -> Unit
        }
    }
    if (warnings.isEmpty()) return
    NotificationGroupManager.getInstance()
        .getNotificationGroup("My Air")
        .createNotification("Start from Jira Ticket", warnings.joinToString("\n"), NotificationType.WARNING)
        .notify(project)
}
