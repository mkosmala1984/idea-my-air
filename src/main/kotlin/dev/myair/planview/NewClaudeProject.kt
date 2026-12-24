package dev.myair.planview

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.util.concurrency.ThreadingAssertions
import dev.myair.editor.SessionTerminals
import dev.myair.editor.projectBase
import dev.myair.folders.ChangeSource
import dev.myair.folders.Plan
import dev.myair.folders.SessionFolders
import dev.myair.projects.ProjectsService
import dev.myair.projects.coordinatorMessage
import dev.myair.service.ClaudeSessionsService
import dev.myair.store.ClaudeProject
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

/** [structure] with the plan folder [id] of [asked] under [parentId]; it names the directory only when it would start sessions elsewhere. */
fun withClaudeProject(structure: SessionFolders, parentId: String?, id: String, asked: NewClaudeProject): SessionFolders {
    val created = structure.createFolder(parentId, id, asked.name, plan = Plan(description = asked.goal))
    return if (created.startFolder(id)?.startDir?.let(Path::of) == asked.dir) created else created.setWorkdir(id, asked.dir.toString())
}

/** Asks for a Claude project, makes its plan folder under [parentId] and opens its tab, which starts the coordinator. EDT. */
fun newClaudeProject(project: Project, parentId: String?) {
    ThreadingAssertions.assertEventDispatchThread()
    val service = ClaudeSessionsService.getInstance()
    val dir = parentId?.let { service.folders.startFolder(it)?.startDir }?.let(Path::of) ?: projectBase(project)
    val asked = NewClaudeProjectDialog(project, parentId, dir).ask() ?: return
    val folderId = UUID.randomUUID().toString()
    // Before the folder: a failed write of the folders then leaves a file nobody reads, not a plan without its project.
    ProjectsService.getInstance().create(folderId, ClaudeProject(start = asked.start))
    service.updateFolders(ChangeSource.UI) { withClaudeProject(it, parentId, folderId, asked) }
    PlanOpener.open(project, folderId)
}

/** Whether the plan of [folderId] can be made a Claude project: it is none yet. */
fun canCoordinate(folderId: String) = ClaudeSessionsService.getInstance().folders.find(folderId)?.plan != null && folderId !in ProjectsService.getInstance().projects

/**
 * Makes the plan of [folderId] a Claude project with the settings asked for. claude reads hooks when it starts and keeps the
 * system prompt of a resumed conversation, so a manager with one is started again under its session, told its new role in a
 * message. EDT.
 */
fun coordinateThreads(project: Project, folderId: String) {
    ThreadingAssertions.assertEventDispatchThread()
    managerInTheWay(folderId)?.let { return Messages.showErrorDialog(project, it, "Coordinate Threads") }
    val terminals = SessionTerminals.getInstance()
    val running = PlanFiles.getInstance().tabs.running(folderId)
    val note = when {
        running == null -> null
        terminals.wouldInterrupt(running) -> "The plan's manager works now. It is started again to take its new role, which interrupts its turn; its conversation goes on."
        else -> "The plan's manager is started again to take its new role; its conversation goes on."
    }
    val settings = ProjectSettingsDialog(project, "Coordinate Threads", ClaudeProject(), "Coordinate", note).ask() ?: return
    // It may have moved or ended while the dialog was open.
    managerInTheWay(folderId)?.let { return Messages.showErrorDialog(project, it, "Coordinate Threads") }
    ProjectsService.getInstance().create(folderId, settings)
    restartAsCoordinator(project, folderId)
}

/** Starts the coordinator of the project of [folderId] again, as one that runs without the hook for reports needs ([ProjectsService.deaf]). EDT. */
fun restartCoordinator(project: Project, folderId: String) {
    ThreadingAssertions.assertEventDispatchThread()
    managerInTheWay(folderId)?.let { return Messages.showErrorDialog(project, it, "Restart Coordinator") }
    val running = PlanFiles.getInstance().tabs.running(folderId)
    if (running != null && SessionTerminals.getInstance().wouldInterrupt(running)) {
        val answer = Messages.showOkCancelDialog(project, "The coordinator works now. Starting it again interrupts its turn.", "Restart Coordinator", "Restart", "Cancel", Messages.getWarningIcon())
        if (answer != Messages.OK) return
    }
    restartAsCoordinator(project, folderId)
}

/** Why the manager of the plan of [folderId] cannot be started again from here, null when it can or none runs. */
private fun managerInTheWay(folderId: String): String? {
    val files = PlanFiles.getInstance()
    val manager = files.store.read().byFolder[folderId] ?: return null
    val live = ClaudeSessionsService.getInstance().live[manager.session]
    val running = files.tabs.running(folderId)
    return when {
        live?.job != null -> "The plan's manager runs as the background job ${live.job}. Stop it first."
        running == null -> live?.let { "The plan's manager runs outside this IDE, as pid ${it.pid}. End it there first." }
        SessionTerminals.getInstance().starting(running) -> "The plan's manager is still starting. Try again in a few seconds."
        else -> null
    }
}

private const val END_LIMIT_SECONDS = 20L

private fun restartAsCoordinator(project: Project, folderId: String) {
    val files = PlanFiles.getInstance()
    // Without a manager the tab starts a new one, which reads its role from its system prompt.
    val manager = files.store.read().byFolder[folderId] ?: return PlanOpener.open(project, folderId)
    val running = files.tabs.running(folderId)
    val process = running?.pid?.let { ProcessHandle.of(it).orElse(null) }
    fun startAgain() {
        val projects = ProjectsService.getInstance()
        files.tabs.adopt(folderId, manager, null, listOf("--", coordinatorMessage(checkNotNull(projects.coordinatorPrompt(folderId)))))
        PlanOpener.editors(folderId).forEach(PlanEditor::showManager)
        PlanOpener.open(project, folderId)
    }
    running?.let(SessionTerminals.getInstance()::close)
    if (process == null) return startAgain()
    // Two processes on one session would both write its transcript, so the old one has to be gone.
    process.onExit().orTimeout(END_LIMIT_SECONDS, TimeUnit.SECONDS).whenComplete { _, e ->
        ApplicationManager.getApplication().invokeLater({
            if (e == null) startAgain()
            else Messages.showErrorDialog(project, "The plan's manager (pid ${process.pid()}) did not end within $END_LIMIT_SECONDS s. Open the plan again once it has.", "Coordinate Threads")
        }, project.disposed)
    }
}
