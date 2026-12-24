package dev.myair.toolwindow

import dev.myair.editor.PLAN_ICON
import dev.myair.editor.PROJECT_ICON
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import dev.myair.claude.ClaudeSession
import dev.myair.folders.ChangeSource
import dev.myair.folders.Plan
import dev.myair.folders.SessionFolders
import dev.myair.planview.PlanFiles
import dev.myair.planview.PlanOpener
import dev.myair.planview.PlanEditor
import dev.myair.editor.planPrompt
import dev.myair.editor.SessionTerminals
import dev.myair.editor.turnIntoPlanMessage
import dev.myair.editor.turnIntoProjectMessage
import dev.myair.planview.TurnIntoProjectDialog
import dev.myair.planview.restartAsCoordinator
import dev.myair.planview.restartProblem
import dev.myair.projects.ProjectsService
import dev.myair.store.ClaudeProject
import dev.myair.MyAirSettings
import dev.myair.review.ReviewService
import dev.myair.folders.inReviewOrCanvas
import dev.myair.review.managedReviewFolder
import dev.myair.bots.BotService
import dev.myair.bots.managedBotFolder
import dev.myair.canvas.CanvasService
import dev.myair.canvas.managedCanvasFolder
import dev.myair.service.ClaudeSessionsService
import dev.myair.store.PlanManager
import dev.myair.planview.sessionTabAndProcess
import java.util.UUID

/**
 * Whether [session] may become a plan's manager where it shows (`placeOf`, the top level when nowhere): not in a plan, as
 * plans do not nest, nor in a review or canvas folder ([inReviewOrCanvas]), and not while it manages a review or a canvas. Only
 * enables the action: [ClaudeSessionsService.updateFolders] refuses a plan in a review or canvas folder whoever writes it.
 */
private fun canTurn(folders: SessionFolders, session: ClaudeSession): Boolean {
    val reviews = ReviewService.getInstance().reviews
    val canvases = CanvasService.getInstance().canvases
    val bots = BotService.getInstance().bots
    val place = folders.placeOf(session)
    return (place == null || folders.planFolderAt(place) == null && !inReviewOrCanvas(folders, reviews.keys, canvases.keys, place, bots.keys)) &&
        managedReviewFolder(reviews, session.id) == null && managedCanvasFolder(canvases, session.id) == null && managedBotFolder(bots, session.id) == null
}

const val TURN_INTO_PLAN_TOOLTIP = "A new plan in this session's folder, managed by this session"

/** Whether [session] may become a new plan's manager: eligible by folder placement ([canTurn]) and not already managing a plan. */
fun canTurnIntoPlan(session: ClaudeSession): Boolean =
    canTurn(ClaudeSessionsService.getInstance().folders, session) &&
        PlanFiles.getInstance().store.read().folderOf(session.id) == null

/**
 * Turns [session] into a new plan folder, named in a dialog (starting with its title), in the folder it shows in, managed by
 * the session. Its process in this IDE moves into the plan tab before the session's tab closes; a session without one is
 * resumed there, its tab here closed.
 */
fun turnIntoPlan(project: Project, session: ClaudeSession) {
    val service = ClaudeSessionsService.getInstance()
    check(canTurn(service.folders, session)) { "session ${session.id} lies in a plan, review or canvas, or manages a review or canvas" }
    val parentId = service.folders.placeOf(session)
    val name = askFolderName(project, "Turn into Plan", session.title, parentId, null) ?: return
    val (tab, running) = sessionTabAndProcess(session.id)
    val folderId = UUID.randomUUID().toString()
    service.updateFolders(ChangeSource.UI) { it.createFolder(parentId, folderId, name, plan = Plan()).assign(session.id, folderId) }
    // A running process keeps the system prompt it started with, and a resumed one keeps the recorded one until it
    // compacts, so the session learns of its plan from a message, which stays in its transcript.
    val folders = service.folders
    val folder = checkNotNull(folders.find(folderId))
    val message = turnIntoPlanMessage(folder, planPrompt(folders, folder, null, MyAirSettings.getInstance().briefs, manager = true))
    val files = PlanFiles.getInstance()
    files.adopt(folderId, PlanManager(session.id, running?.cwd ?: session.cwd, running?.project ?: session.project, running?.profile?.name ?: session.profile), running, listOf("--", message))
    PlanOpener.open(project, folderId)
    if (running != null) {
        val pane = FileEditorManager.getInstance(project).getAllEditors(files.file(folderId)).filterIsInstance<PlanEditor>().single().pane
        check(pane?.send(message) == true) { "the plan tab of $folderId shows no process of session ${session.id}" }
    }
    // The plan tab's pane holds the process now, so closing the session's tab leaves it running; a tab not started yet
    // would start a second one when selected. A detached process has no tab to close.
    tab?.let { FileEditorManager.getInstance(it.project).closeFile(it.file) }
}

const val TURN_INTO_PROJECT_TOOLTIP = "A new plan in this session's folder, whose tasks this session hands to threads"

/**
 * Turns [session] into a new Claude project, a plan folder where the session shows, with the session as its coordinator. claude
 * reads hooks only when it starts, so the session is started again in the plan tab; its conversation goes on.
 */
fun turnIntoClaudeProject(project: Project, session: ClaudeSession) {
    val service = ClaudeSessionsService.getInstance()
    check(canTurn(service.folders, session)) { "session ${session.id} lies in a plan, review or canvas, or manages a review or canvas" }
    fun problem() = restartProblem("The session", session.id, sessionTabAndProcess(session.id).second)
    problem()?.let { return Messages.showErrorDialog(project, it, "Turn into Claude Project") }
    val parentId = service.folders.placeOf(session)
    val interrupts = sessionTabAndProcess(session.id).second?.let(SessionTerminals.getInstance()::wouldInterrupt) == true
    val note = "The session becomes the coordinator of a new plan: it hands the plan's tasks to threads, sessions working at the same time. " +
        (if (interrupts) "It works now; it is started again, which interrupts its turn. " else "It is started again. ") + "Its conversation goes on."
    val (name, start) = TurnIntoProjectDialog(project, parentId, session.title, note).ask() ?: return
    // It may have moved or ended while the dialog was open.
    problem()?.let { return Messages.showErrorDialog(project, it, "Turn into Claude Project") }
    val (tab, running) = sessionTabAndProcess(session.id)
    val folderId = UUID.randomUUID().toString()
    val projects = ProjectsService.getInstance()
    projects.create(folderId, ClaudeProject(start = start))
    service.updateFolders(ChangeSource.UI) { it.createFolder(parentId, folderId, name, plan = Plan()).assign(session.id, folderId) }
    val folders = service.folders
    val folder = checkNotNull(folders.find(folderId))
    val message = turnIntoProjectMessage(
        folder, planPrompt(folders, folder, null, MyAirSettings.getInstance().briefs, manager = true), checkNotNull(projects.coordinatorPrompt(folderId)),
    )
    PlanFiles.getInstance().adopt(folderId, PlanManager(session.id, running?.cwd ?: session.cwd, running?.project ?: session.project, running?.profile?.name ?: session.profile), running, emptyList())
    restartAsCoordinator(project, folderId) { message }
    tab?.let { FileEditorManager.getInstance(it.project).closeFile(it.file) }
}

/** On a session's menu, under the same conditions as [TurnIntoPlanAction]: [turnIntoClaudeProject]. */
class TurnIntoClaudeProjectAction(private val selected: () -> List<ClaudeSession>) :
    DumbAwareAction("Turn into Claude Project...", TURN_INTO_PROJECT_TOOLTIP, PROJECT_ICON) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun update(e: AnActionEvent) {
        val session = selected().singleOrNull()
        e.presentation.isVisible = session != null
        e.presentation.isEnabled = session != null && canTurnIntoPlan(session)
    }

    override fun actionPerformed(e: AnActionEvent) = turnIntoClaudeProject(e.project!!, selected().single())
}

/**
 * On a session's menu: a new plan folder, named in a dialog (the session's title to start with), in the folder the session
 * shows in, managed by the session. Its process in this IDE moves into the plan tab, whose pane takes it before the
 * session's tab closes, so it runs on; a session without one is resumed there, its tab here closed. Not for a session managing a plan already.
 */
class TurnIntoPlanAction(private val selected: () -> List<ClaudeSession>) :
    DumbAwareAction("Turn into Plan...", TURN_INTO_PLAN_TOOLTIP, PLAN_ICON) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun update(e: AnActionEvent) {
        val session = selected().singleOrNull()
        e.presentation.isVisible = session != null
        e.presentation.isEnabled = session != null && canTurnIntoPlan(session)
    }

    override fun actionPerformed(e: AnActionEvent) {
        turnIntoPlan(e.project!!, selected().single())
    }
}
