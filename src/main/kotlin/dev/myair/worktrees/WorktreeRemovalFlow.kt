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
 * ([rereadWorktrees]), asked about ([RemovalQuestion]) and those that need not stay run ([executeWorktreeRemovals]). With
 * [acceptLosses] a yes agrees to the losses the question names; without it a worktree with any stays. With [alwaysAsk]
 * false one that loses nothing and has no unmerged commits goes without a question. [done] gets the report on the EDT,
 * its problems shown already; it is not called after a no or when git or a session registry could not be read, which
 * shows its message and removes nothing. [stale] is called last when a worktree had to stay, so that what the caller
 * lists is behind what is on disk. EDT.
 */
fun removeWorktreesAsking(
    project: Project, instructions: List<WorktreeRemovalInstruction>, acceptLosses: Boolean, alwaysAsk: Boolean,
    stale: () -> Unit, done: (WorktreeRemovalReport) -> Unit,
) {
    if (instructions.isEmpty()) return
    background(project, "Checking worktrees", { instructions.zip(rereadWorktrees(instructions.map { it.item })) { instruction, item -> instruction.copy(item = item) } }) { read ->
        val question = RemovalQuestion(read, acceptLosses)
        val someStay = question.going.size < read.size
        if (alwaysAsk || question.loses || someStay || read.any { it.item.unmergedCommits > 0 }) {
            val yes = when (read.first().mode) {
                RemovalMode.SAFE -> "Remove"
                RemovalMode.STASH_AND_REMOVE -> "Stash and Remove"
                RemovalMode.FORCE_DISCARD -> "Discard and Remove"
            }
            val icon = if (question.loses) Messages.getWarningIcon() else Messages.getQuestionIcon()
            val agreed = RemovalDialog(project, "Remove Worktrees", icon, question.text, yes.takeIf { question.going.isNotEmpty() }).showAndGet()
            if (!agreed) {
                if (someStay) stale()
                return@background
            }
        }
        val agreed = if (acceptLosses) question.going.map { it.copy(accepted = it.lost) } else question.going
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
        }) { report ->
            removalProblems(report)?.let { RemovalDialog(project, "Worktree Removal Report", Messages.getWarningIcon(), it, yes = null).show() }
            done(report)
            if (someStay || report.failedWorktrees.isNotEmpty()) stale()
        }
    }
}
