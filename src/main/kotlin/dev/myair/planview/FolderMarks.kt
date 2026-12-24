package dev.myair.planview

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.project.ProjectManager
import dev.myair.bots.BotService
import dev.myair.canvas.CanvasService
import dev.myair.claude.ClaudeSession
import dev.myair.claude.SessionStatus
import dev.myair.editor.FolderKind
import dev.myair.editor.SessionState
import dev.myair.editor.folderIcon
import dev.myair.editor.sessionIcon
import dev.myair.editor.sessionState
import dev.myair.folders.Folder
import dev.myair.folders.SessionFolders
import dev.myair.projects.ProjectsService
import dev.myair.review.ReviewService
import dev.myair.service.ClaudeSessionsService
import dev.myair.store.PlanManagers
import javax.swing.Icon

/** The kind of [folder] as its tab and its tree row show it; null for one that only holds sessions. */
fun folderKind(folder: Folder): FolderKind? = when {
    folder.plan != null -> planKind(folder.id)
    // The ids on disk: a row is a folder of the structure already, and they need no filtering per paint.
    folder.id in ReviewService.getInstance().onDiskIds -> FolderKind.REVIEW
    folder.id in CanvasService.getInstance().onDiskIds -> FolderKind.CANVAS
    folder.id in BotService.getInstance().onDiskIds -> FolderKind.BOT
    else -> null
}

/**
 * Whether the plan of folder [folderId] is a Claude project. The platform asks for the icon of a restored tab on a background
 * thread, maybe before there is a [ProjectsService], which only the EDT may make: a plan until then.
 */
fun planKind(folderId: String) =
    if (folderId in ApplicationManager.getApplication().getServiceIfCreated(ProjectsService::class.java)?.onDiskIds.orEmpty()) FolderKind.PROJECT else FolderKind.PLAN

/**
 * The state of every folder of [structure]: the one that matters most among [running], the sessions with a process, that
 * show in it or below it ([SessionFolders.placeOf]) or manage it ([managed], session to folder), wherever those are filed.
 */
fun folderStates(structure: SessionFolders, running: List<Pair<ClaudeSession, SessionState>>, managed: Map<String, String>): Map<String, SessionState> {
    val here = HashMap<String, SessionState>()
    for ((session, state) in running) for (id in listOfNotNull(structure.placeOf(session), managed[session.id])) here.merge(id, state, ::maxOf)
    val states = HashMap<String, SessionState>()
    fun visit(folder: Folder): SessionState =
        (folder.folders.map(::visit) + (here[folder.id] ?: SessionState.OFFLINE)).max().also { states[folder.id] = it }
    structure.folders.forEach(::visit)
    return states
}

/** What the icons of folders, their tabs and their managers say, worked out once per change of the sessions rather than per paint. */
object FolderMarks {
    /** Read off the EDT too, by the providers of tab icons. */
    @Volatile
    private var states: Map<String, SessionState> = emptyMap()

    /** Folder of each manager session. */
    @Volatile
    private var managed: Map<String, String> = emptyMap()

    fun state(folderId: String): SessionState = states[folderId] ?: SessionState.OFFLINE

    fun icon(folder: Folder): Icon? = folderKind(folder)?.let { folderIcon(it, state(folder.id)) }

    /** The folder session [sessionId] manages; null for a plain session. */
    fun folderManagedBy(sessionId: String): String? = managed[sessionId]

    /** Called on the EDT by [service] on every change, before its listeners draw anything; repaints the open tabs whose state changed. */
    fun refresh(service: ClaudeSessionsService, planManagers: PlanManagers) {
        val structure = service.folders
        val before = states
        managed = buildMap {
            BotService.getInstance().bots.forEach { (id, bot) -> bot.getOrNull()?.manager?.let { put(it.session, id) } }
            CanvasService.getInstance().canvases.forEach { (id, canvas) -> canvas.getOrNull()?.manager?.let { put(it.session, id) } }
            ReviewService.getInstance().reviews.forEach { (id, review) -> review.getOrNull()?.manager?.let { put(it.session, id) } }
            planManagers.byFolder.forEach { (id, manager) -> if (hasPlan(structure, id)) put(manager.session, id) }
        }
        val running = service.listed.mapNotNull { s -> service.live[s.id]?.let { s to sessionState(it.status, s.id in service.unread) } }
        states = folderStates(structure, running, managed)
        for (project in ProjectManager.getInstance().openProjects) {
            val editors = FileEditorManagerEx.getInstanceEx(project)
            editors.openFiles.filterIsInstance<FolderTabFile>()
                .filter { (before[it.folderId] ?: SessionState.OFFLINE) != state(it.folderId) }
                .forEach(editors::updateFilePresentation)
        }
    }
}

/** A session's icon in a list: that of the plan, review, canvas or bot it manages, else the asterisk, in the session's own state. */
fun sessionIcon(sessionId: String, status: SessionStatus?, unread: Boolean): Icon =
    FolderMarks.folderManagedBy(sessionId)?.let(ClaudeSessionsService.getInstance().folders::find)?.let(::folderKind)
        ?.let { folderIcon(it, sessionState(status, unread)) } ?: sessionIcon(status, unread)
