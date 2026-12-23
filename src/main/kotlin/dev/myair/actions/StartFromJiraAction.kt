package dev.myair.actions

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import dev.myair.MyAirSettings
import dev.myair.editor.ClaudeSessionOpener
import dev.myair.editor.projectBase
import dev.myair.prompt.JiraStartRequest
import dev.myair.prompt.showJiraReviewPopup
import dev.myair.prompt.showStartFromJiraPopup
import dev.myair.store.Preset
import dev.myair.store.Profile
import dev.myair.store.ProfileStore
import dev.myair.store.profileEnv
import java.awt.datatransfer.DataFlavor
import java.nio.file.Path
import java.util.UUID

/**
 * Starts a Claude session from a Jira ticket URL or key: Haiku reads the ticket via Jira MCP tools, selects a base
 * branch from Fix Version rules (unless overridden), reuses or creates the ticket's branch/worktree, safely pulls,
 * and opens a new session with the chosen model/effort and a ticket-type-aware starting prompt.
 */
class StartFromJiraAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project?.basePath != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project!!
        val dir = projectBase(project)
        val clipboard = CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor)
        showStartFromJiraPopup(project, dir, clipboard) { request ->
            runJiraAnalysis(project, dir, request)
        }
    }
}

private fun runJiraAnalysis(project: Project, dir: Path, request: JiraStartRequest) {
    val profile = ProfileStore.getInstance().find(request.profile) ?: run {
        Messages.showErrorDialog(project, "Profile ${request.profile} is no longer listed in My Air's settings.", "Start from Jira Ticket")
        return
    }
    val settings = MyAirSettings.getInstance()
    val jiraTools = settings.jiraTools
    val baseBranchRules = settings.jiraBaseBranchRules
    val env = profileEnv(profile)

    object : Task.Backgroundable(project, "Analyzing Jira Ticket", true) {
        @Volatile
        private var worker: Thread? = null
        private var prepared: JiraPreparedContext? = null

        override fun run(indicator: ProgressIndicator) {
            indicator.isIndeterminate = true
            worker = Thread.currentThread()
            try {
                prepared = analyzeJiraTicket(
                    dir = dir,
                    input = request.input,
                    baseBranchOverride = request.baseBranchOverride,
                    jiraTools = jiraTools,
                    baseBranchRules = baseBranchRules,
                    env = env,
                    onProgress = { indicator.text = it },
                )
            } catch (e: InterruptedException) {
                throw ProcessCanceledException(e)
            } finally {
                worker = null
                Thread.interrupted()
            }
        }

        override fun onCancel() {
            worker?.interrupt()
        }

        override fun onSuccess() {
            val context = prepared ?: return
            if (request.reviewBeforeStart) {
                showJiraReviewPopup(project, context, request) { confirmed ->
                    launchJiraSession(project, dir, context, confirmed.plan, confirmed.analysis, request, profile)
                }
            } else {
                launchJiraSession(project, dir, context, context.plan, context.analysis, request, profile)
            }
        }

        override fun onThrowable(error: Throwable) {
            if (error is ProcessCanceledException) return
            Messages.showErrorDialog(project, error.message ?: error.toString(), "Start from Jira Ticket")
        }
    }.queue()
}

private fun launchJiraSession(
    project: Project,
    dir: Path,
    context: JiraPreparedContext,
    plan: JiraWorktreePlan,
    analysis: JiraTicketAnalysis,
    request: JiraStartRequest,
    profile: Profile,
) {
    val sessionId = UUID.randomUUID().toString()
    val running = runningDirs()
    val preset = Preset(
        name = analysis.issueKey,
        model = request.model,
        effort = request.effort,
        worktree = true,
        profile = profile.name,
    )

    object : Task.Backgroundable(project, "Preparing Jira Worktree", true) {
        @Volatile
        private var worker: Thread? = null
        private var launch: JiraLaunchResult? = null

        override fun run(indicator: ProgressIndicator) {
            indicator.isIndeterminate = true
            worker = Thread.currentThread()
            try {
                launch = executeJiraWorktreePlan(
                    context = context,
                    plan = plan,
                    analysis = analysis,
                    ticketInput = request.input,
                    sessionId = sessionId,
                    running = running,
                    onProgress = { indicator.text = it },
                )
            } catch (e: InterruptedException) {
                throw ProcessCanceledException(e)
            } finally {
                worker = null
                Thread.interrupted()
            }
        }

        override fun onCancel() {
            worker?.interrupt()
        }

        override fun onSuccess() {
            val result = launch ?: return
            if (plan is JiraWorktreePlan.CreateBranch) {
                rememberBase(context.repo, plan.baseBranch)
            }
            notifyJiraWarnings(project, context.fetchWarning, result.pullResult)
            ClaudeSessionOpener.startNew(
                project = project,
                sessionProject = dir,
                cwd = result.worktreePath,
                id = sessionId,
                args = preset.claudeArgs(result.initialPrompt),
                profile = profile,
                title = result.tabTitle,
            )
        }

        override fun onThrowable(error: Throwable) {
            if (error is ProcessCanceledException) return
            Messages.showErrorDialog(project, error.message ?: error.toString(), "Start from Jira Ticket")
        }
    }.queue()
}
