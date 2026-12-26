package dev.myair.editor

import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.fileEditor.impl.FileEditorOpenOptions
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import dev.myair.MyAirSettings
import dev.myair.bots.BotService
import dev.myair.bots.managedBotFolder
import dev.myair.botview.BotOpener
import dev.myair.botview.BotTabs
import dev.myair.canvas.CanvasService
import dev.myair.canvas.managedCanvasFolder
import dev.myair.canvasview.CanvasOpener
import dev.myair.canvasview.CanvasTabs
import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.folders.ChangeSource
import dev.myair.planview.PlanFiles
import dev.myair.planview.PlanOpener
import dev.myair.planview.managedPlanFolder
import dev.myair.review.ReviewService
import dev.myair.review.managedReviewFolder
import dev.myair.reviewview.ReviewOpener
import dev.myair.reviewview.ReviewTabs
import dev.myair.service.ClaudeSessionsService
import dev.myair.service.NEW_SESSION_TITLE
import dev.myair.sessionview.SessionStart
import dev.myair.store.Profile
import dev.myair.store.ProfileStore
import dev.myair.tabs.HostWindow
import dev.myair.tabs.SessionHosts
import dev.myair.tabs.TabsSync
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.isDirectory

fun projectBase(project: Project): Path = Path.of(checkNotNull(project.basePath) { "project ${project.name} has no base path" })

/**
 * A session [live] runs with no tab in any IDE running this plugin: in an IDE without it, Claude Desktop, a terminal, or
 * a part of this IDE that is not an editor tab. [host] is that program's window when it is not this IDE.
 */
class RunningElsewhere(title: String, live: LiveSession, cwd: Path) {
    val host: HostWindow? = SessionHosts.hostWindow(live.pid, cwd)?.takeIf { it.pid != ProcessHandle.current().pid() }
    val message = "\"$title\" is already running ${host?.let { "in ${it.executable} (\"${it.title}\")" } ?: "outside an editor tab of this IDE"}: " +
        "claude pid ${live.pid}, started from ${live.entrypoint}.\nOpening it here starts a second process that writes to the same transcript."
}

/** Walks up from [path] until an existing directory is found, or returns null when none exists. */
internal fun nearestExistingAncestor(path: Path, isDirectory: (Path) -> Boolean = { it.isDirectory() }): Path? {
    var current: Path? = path
    while (current != null) {
        if (isDirectory(current)) return current
        current = current.parent
    }
    return null
}

/** Initial directory for the "Open in Another Directory" chooser: [preferred] if it exists, else nearest ancestor of [fallback], else [projectBase]. */
internal fun initialSessionDirectory(
    preferred: Path?,
    fallback: Path?,
    projectBase: Path?,
    isDirectory: (Path) -> Boolean = { it.isDirectory() },
): Path? = preferred?.takeIf(isDirectory)
    ?: fallback?.let { nearestExistingAncestor(it, isDirectory) }
    ?: projectBase?.takeIf(isDirectory)

/** Lets the user choose an existing directory to open a session in. */
fun chooseSessionDirectory(project: Project, preferred: Path? = null, fallback: Path? = null): Path? {
    val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor()
        .withTitle("Open Session in Directory")
        .withDescription("Choose an existing directory to resume the Claude session in.")
    val startDir = initialSessionDirectory(preferred, fallback, project.basePath?.let(Path::of))
    val toSelect = startDir?.let { LocalFileSystem.getInstance().findFileByNioFile(it) }
    return FileChooser.chooseFile(descriptor, project, toSelect)?.toNioPath()
}

/** Opening a session goes where it already runs, since two `claude` processes on one id would append to one transcript. */
object ClaudeSessionOpener {
    /** [switchToWindow]: a session running outside every IDE tab gets its window brought to the front without asking. */
    fun open(project: Project, session: ClaudeSession, switchToWindow: Boolean = false, cwdOverride: Path? = null) {
        val tab = SessionHosts.findTab(session.id)
        if (tab != null) return SessionHosts.focus(tab)
        if (TabsSync.getInstance().focusElsewhere(session.id)) return
        if (openManaged(project, session, cwdOverride)) return
        val live = ClaudeSessionsService.getInstance().live[session.id]
        var openAnyway = false
        // A background job runs without a window of its own; the tab attaches to it rather than starting a second process.
        if (live != null && live.job == null) {
            val running = RunningElsewhere(session.title, live, session.cwd)
            if (switchToWindow && running.host != null) return SessionHosts.bringToFront(running.host)
            if (!confirm(project, running)) return
            openAnyway = true
        }
        val cwd = cwdOverride ?: session.cwd.takeIf { it.isDirectory() } ?: chooseMissingDirectory(project, session) ?: return
        if (!cwd.isDirectory()) {
            Messages.showErrorDialog(project, "Session directory no longer exists:\n$cwd", "Cannot Resume Session")
            return
        }
        openResumed(project, session, cwd, openAnyway)
    }

    /**
     * Shows [session], which the caller made sure no process runs, where a process of it starts or can be started again, and
     * asks nothing: its tab here, else the tab of the folder it manages, else a new one. A session tab that has not started
     * is replaced, as it may show why it did not.
     */
    fun openFinished(project: Project, session: ClaudeSession) {
        val tab = SessionHosts.findTab(session.id)
        val file = tab?.file as? ClaudeSessionVirtualFile
        if (tab != null && (file == null || SessionTerminals.getInstance().runs(file))) return SessionHosts.focus(tab)
        if (tab != null) FileEditorManager.getInstance(tab.project).closeFile(tab.file)
        val target = tab?.project ?: project
        if (!openManaged(target, session, null)) openResumed(target, session, session.cwd, openAnyway = false)
    }

    /** Opens the tab of the folder [session] manages, which shows it: a manager has no tab of its own. False when it manages none. */
    private fun openManaged(project: Project, session: ClaudeSession, cwdOverride: Path?): Boolean {
        val service = ClaudeSessionsService.getInstance()
        val planFolder = managedPlanFolder(PlanFiles.getInstance().store.read(), service.folders, session.id)
        if (planFolder != null) {
            if (cwdOverride != null) PlanFiles.getInstance().updateManagerCwd(planFolder, cwdOverride)
            PlanOpener.open(project, planFolder)
            return true
        }
        val reviewFolder = managedReviewFolder(ReviewService.getInstance().reviews, session.id)
        if (reviewFolder != null) {
            if (cwdOverride != null) ReviewTabs.getInstance().updateManagerCwd(reviewFolder, cwdOverride)
            ReviewOpener.open(project, reviewFolder)
            return true
        }
        val canvasFolder = managedCanvasFolder(CanvasService.getInstance().canvases, session.id)
        if (canvasFolder != null) {
            if (cwdOverride != null) CanvasTabs.getInstance().updateManagerCwd(canvasFolder, cwdOverride)
            CanvasOpener.open(project, canvasFolder)
            return true
        }
        val botFolder = managedBotFolder(BotService.getInstance().bots, session.id)
        if (botFolder != null) {
            if (cwdOverride != null) BotTabs.getInstance().updateManagerCwd(botFolder, cwdOverride)
            BotOpener.open(project, botFolder)
            return true
        }
        return false
    }

    private fun openResumed(project: Project, session: ClaudeSession, cwd: Path, openAnyway: Boolean) {
        val profile = ProfileStore.getInstance().byName(session.profile)
        openTab(
            project,
            ClaudeSessionVirtualFile(
                session.id, cwd, session.project, profile, session.title, listOf("--resume", session.id),
                look = MyAirSettings.getInstance().sessionLook, openAnyway = openAnyway,
            ),
        )
    }

    /** Prompts the user to pick an existing directory and opens [session] there. */
    fun openInAnotherDirectory(project: Project, session: ClaudeSession) {
        val dir = chooseSessionDirectory(project, preferred = session.project, fallback = session.cwd) ?: return
        open(project, session, cwdOverride = dir)
    }

    /** Offers choosing another directory when [session]'s directory no longer exists; null if cancelled. */
    private fun chooseMissingDirectory(project: Project, session: ClaudeSession): Path? {
        val options = arrayOf("Open in Another Directory...", "Cancel")
        val choice = Messages.showDialog(
            project,
            "Session directory no longer exists:\n${session.cwd}",
            "Cannot Resume Session",
            options,
            0,
            Messages.getErrorIcon(),
        )
        if (choice != 0) return null
        return chooseSessionDirectory(project, preferred = session.project, fallback = session.cwd)
    }

    /** Offers the window of the program [running] the session, when there is one; returns whether to open a second process. */
    private fun confirm(project: Project, running: RunningElsewhere): Boolean {
        val options = listOfNotNull(if (running.host != null) "Switch to Window" else null, "Open Anyway", "Cancel")
        // Escape closes the dialog with -1, which means Cancel.
        return when (options.getOrNull(Messages.showDialog(project, running.message, "Session Already Running", options.toTypedArray(), 0, Messages.getWarningIcon()))) {
            "Switch to Window" -> false.also { SessionHosts.bringToFront(checkNotNull(running.host)) }
            "Open Anyway" -> true
            else -> false
        }
    }

    /**
     * Starts `claude` with [args] in [cwd], which is [sessionProject] or one of its worktrees; the tab opens in [project].
     * It is filed in [folderId] first (by default [plan]'s folder), so it shows there; with [plan] its tab adds the plan
     * to its prompt.
     */
    fun startNew(
        project: Project,
        sessionProject: Path = projectBase(project),
        cwd: Path = sessionProject,
        id: String = UUID.randomUUID().toString(),
        args: List<String> = emptyList(),
        plan: PlanStart? = null,
        folderId: String? = plan?.folderId,
        profile: Profile = ProfileStore.getInstance().default,
        disabledMcpServers: List<String> = emptyList(),
        title: String = NEW_SESSION_TITLE,
        focus: Boolean = true,
        startImmediately: Boolean = false,
        look: SessionLook = MyAirSettings.getInstance().sessionLook,
        start: SessionStart = SessionStart.New(id),
    ) {
        require(start.sessionId == id) { "session $id to start as ${start.sessionId}" }
        folderId?.let { ClaudeSessionsService.getInstance().updateFolders(ChangeSource.UI) { folders -> folders.assign(id, it) } }
        val file = ClaudeSessionVirtualFile(
            id, cwd, sessionProject, profile, title, start.args + args,
            planStart = plan, disabledMcpServers = disabledMcpServers, startImmediately = startImmediately,
            look = look,
        )
        openTab(project, file, focus)
        val mgr = FileEditorManagerEx.getInstanceEx(project)
        val window = mgr.currentWindow?.takeIf { it.isFileOpen(file) } ?: mgr.windows.firstOrNull { it.isFileOpen(file) }
        checkNotNull(window) { "session $id opened outside any editor window" }
        window.setFilePinned(file, true)
    }

    private fun openTab(project: Project, file: ClaudeSessionVirtualFile, focus: Boolean = true) {
        ClaudeSessionsService.getInstance() // starts tracking which session each tab shows
        val manager = FileEditorManagerEx.getInstanceEx(project)
        manager.openFile(file, manager.currentWindow, FileEditorOpenOptions(requestFocus = focus))
    }
}
