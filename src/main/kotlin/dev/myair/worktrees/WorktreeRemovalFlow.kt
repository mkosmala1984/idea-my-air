package dev.myair.worktrees

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.Messages
import dev.myair.actions.background
import dev.myair.actions.collectActiveWorktreeRefsOnEdt
import dev.myair.actions.collectOpenProjectDirsOnEdt
import dev.myair.actions.isPathAtOrUnder
import dev.myair.actions.liveDirsNow
import dev.myair.editor.SessionTerminals
import dev.myair.planview.sessionFileOf
import dev.myair.service.ClaudeSessionsService
import java.nio.file.Path

/** What the IDE knows of sessions, tabs and windows now, for scanning the worktrees of [mainRoots]. EDT. */
fun worktreeScanInputs(mainRoots: Set<Path> = emptySet()): WorktreeScanInputs {
    val service = ClaudeSessionsService.getInstance()
    val openTabs = ProjectManager.getInstance().openProjects.filterNot { it.isDisposed }
        .flatMap { FileEditorManager.getInstance(it).openFiles.asList() }.mapNotNull { sessionFileOf(it)?.sessionId }
    return WorktreeScanInputs(
        mainRoots = mainRoots,
        sessions = service.listed,
        pins = service.pins,
        live = service.live,
        unread = service.unread,
        openTabSessionIds = openTabs.toSet(),
        detachedSessionIds = SessionTerminals.getInstance().detached().mapTo(HashSet()) { it.second.sessionId },
        activeRefs = collectActiveWorktreeRefsOnEdt(),
        openProjectDirs = collectOpenProjectDirsOnEdt(),
    )
}

/**
 * The one way the user removes worktrees, from the manager and from the dashboard: [instructions] are read anew
 * ([rereadWorktrees]), asked about ([removalQuestion]) and run ([executeWorktreeRemovals]). With [acceptLosses] a yes
 * agrees to the losses the question names; without it a worktree with any stays. With [alwaysAsk] false one that loses
 * nothing and has no unmerged commits goes without a question. [done] gets the report on the EDT; it is not called after
 * a no or when git or a session registry could not be read, which shows its message and removes nothing. EDT.
 */
fun removeWorktreesAsking(
    project: Project, instructions: List<WorktreeRemovalInstruction>, acceptLosses: Boolean, alwaysAsk: Boolean, done: (WorktreeRemovalReport) -> Unit,
) {
    if (instructions.isEmpty()) return
    background(project, "Checking worktrees", { instructions.zip(rereadWorktrees(instructions.map { it.item })) { instruction, item -> instruction.copy(item = item) } }) { read ->
        val loses = read.any { !it.lost.isEmpty }
        if (alwaysAsk || loses || read.any { it.item.unmergedCommits > 0 }) {
            val yes = when (read.first().mode) {
                RemovalMode.SAFE -> "Remove"
                RemovalMode.STASH_AND_REMOVE -> "Stash and Remove"
                RemovalMode.FORCE_DISCARD -> "Discard and Remove"
            }
            val icon = if (acceptLosses && loses) Messages.getWarningIcon() else Messages.getQuestionIcon()
            val answer = Messages.showYesNoDialog(project, removalQuestion(read, acceptLosses), "Remove Worktrees", yes, "Cancel", icon)
            if (answer != Messages.YES) return@background
        }
        val agreed = if (acceptLosses) read.map { it.copy(accepted = it.lost) } else read
        // Collected after the answer: the question may have stood open for long.
        val refs = collectActiveWorktreeRefsOnEdt().map { it.dir }
        val openProjects = collectOpenProjectDirsOnEdt()
        background(project, "Removing worktrees", {
            val inUse = refs + liveDirsNow()
            executeWorktreeRemovals(
                agreed,
                inUse = { tree -> inUse.any { isPathAtOrUnder(it, tree) } },
                isOpenProject = { tree -> openProjects.any { isPathAtOrUnder(it, tree) } },
            )
        }, done)
    }
}

/** What went wrong in [report], for a dialog; null when nothing did. */
fun removalProblems(report: WorktreeRemovalReport): String? {
    if (!report.hasErrors) return null
    return buildString {
        appendLine(report.summaryLine())
        if (report.failedWorktrees.isNotEmpty()) {
            appendLine()
            appendLine("Worktrees not removed:")
            for (o in report.failedWorktrees) appendLine("• ${o.item.name} (${o.item.branch ?: "detached"}): ${o.worktreeError}")
        }
        if (report.failedBranches.isNotEmpty()) {
            appendLine()
            appendLine("Branches kept:")
            for (o in report.failedBranches) appendLine("• ${o.item.branch}: ${o.branchError}")
        }
    }.trim()
}
