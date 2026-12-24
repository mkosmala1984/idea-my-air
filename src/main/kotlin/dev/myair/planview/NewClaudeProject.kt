package dev.myair.planview

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.util.concurrency.ThreadingAssertions
import dev.myair.editor.ClaudeSessionVirtualFile
import dev.myair.editor.SessionTerminals
import dev.myair.editor.projectBase
import dev.myair.folders.ChangeSource
import dev.myair.folders.Plan
import dev.myair.folders.SessionFolders
import dev.myair.projects.ProjectsService
import dev.myair.projects.coordinatorMessage
import dev.myair.service.ClaudeSessionsService
import dev.myair.store.ClaudeProject
import dev.myair.toolwindow.folderNameProblem
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

/** The parent folder's id and the name of a new folder at [path], refused with the reason when none can be made there. */
fun newFolderPlace(folders: SessionFolders, path: String): Pair<String?, String> {
    val name = path.substringAfterLast('/')
    val parentPath = path.substringBeforeLast('/', "")
    val parent = if ('/' !in path) null else requireNotNull(folders.findByPath(parentPath)) { "no folder at '$parentPath'" }
    folderNameProblem(folders, parent?.id, name, null)?.let { throw IllegalArgumentException("$it: '$path'") }
    return parent?.id to name.trim()
}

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
    coordinatorInTheWay(folderId)?.let { return Messages.showErrorDialog(project, it, "Coordinate Threads") }
    val terminals = SessionTerminals.getInstance()
    val running = PlanFiles.getInstance().tabs.running(folderId)
    val note = when {
        running == null -> null
        terminals.wouldInterrupt(running) -> "The plan's manager works now. It is started again to take its new role, which interrupts its turn; its conversation goes on."
        else -> "The plan's manager is started again to take its new role; its conversation goes on."
    }
    val settings = ProjectSettingsDialog(project, "Coordinate Threads", ClaudeProject(), "Coordinate", note).ask() ?: return
    // It may have moved or ended while the dialog was open.
    coordinatorInTheWay(folderId)?.let { return Messages.showErrorDialog(project, it, "Coordinate Threads") }
    ProjectsService.getInstance().create(folderId, settings)
    restartAsCoordinator(project, folderId)
}

/** Starts the coordinator of the project of [folderId] again, as one that runs without the hook for reports needs ([ProjectsService.deaf]). EDT. */
fun restartCoordinator(project: Project, folderId: String) {
    ThreadingAssertions.assertEventDispatchThread()
    coordinatorInTheWay(folderId)?.let { return Messages.showErrorDialog(project, it, "Restart Coordinator") }
    val running = PlanFiles.getInstance().tabs.running(folderId)
    if (running != null && SessionTerminals.getInstance().wouldInterrupt(running)) {
        val answer = Messages.showOkCancelDialog(project, "The coordinator works now. Starting it again interrupts its turn.", "Restart Coordinator", "Restart", "Cancel", Messages.getWarningIcon())
        if (answer != Messages.OK) return
    }
    restartAsCoordinator(project, folderId)
}

/** Why the manager of the plan of [folderId] cannot be started again from here, null when it can or none runs. */
private fun coordinatorInTheWay(folderId: String): String? {
    val files = PlanFiles.getInstance()
    val manager = files.store.read().byFolder[folderId] ?: return null
    return restartProblem("The plan's manager", manager.session, files.tabs.running(folderId))
}

/** Why [session], called [who], cannot be ended and started again from here, null when it can; [running]: the file of its process in this IDE. EDT. */
fun restartProblem(who: String, session: String, running: ClaudeSessionVirtualFile?): String? {
    val live = ClaudeSessionsService.getInstance().live[session]
    return when {
        live?.job != null -> "$who runs as the background job ${live.job}. Stop it first."
        running == null -> live?.let { "$who runs outside this IDE, as pid ${it.pid}. End it there first." }
        SessionTerminals.getInstance().starting(running) -> "$who is still starting. Try again in a few seconds."
        else -> null
    }
}

/**
 * Tells the manager of the plan of [folderId], which just became a Claude project through an agent, its new role at its next
 * start, when it does not run now. One that runs goes on: it may be the agent that asked ([ProjectsService.deaf]). EDT.
 */
fun briefCoordinatorAtStart(folderId: String) {
    ThreadingAssertions.assertEventDispatchThread()
    val files = PlanFiles.getInstance()
    val manager = files.store.read().byFolder[folderId] ?: return
    if (files.tabs.running(folderId) != null || manager.session in ClaudeSessionsService.getInstance().live) return
    files.tabs.adopt(folderId, manager, null, listOf("--", coordinatorMessage(checkNotNull(ProjectsService.getInstance().coordinatorPrompt(folderId)))))
    PlanOpener.editors(folderId).forEach(PlanEditor::showManager)
}

private const val END_LIMIT_SECONDS = 20L

/** Ends the manager of the plan of [folderId], a Claude project, and starts it again under its session, with the hook for reports and [message]. EDT. */
internal fun restartAsCoordinator(
    project: Project, folderId: String,
    message: () -> String = { coordinatorMessage(checkNotNull(ProjectsService.getInstance().coordinatorPrompt(folderId))) },
) {
    val files = PlanFiles.getInstance()
    // Without a manager the tab starts a new one, which reads its role from its system prompt.
    val manager = files.store.read().byFolder[folderId] ?: return PlanOpener.open(project, folderId)
    val running = files.tabs.running(folderId)
    val process = running?.pid?.let { ProcessHandle.of(it).orElse(null) }
    fun startAgain() {
        files.tabs.adopt(folderId, manager, null, listOf("--", message()))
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
