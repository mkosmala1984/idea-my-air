package dev.myair.editor

import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.ProfileStore
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import dev.myair.actions.distillAndContinue
import dev.myair.actions.showContinueMenu
import dev.myair.claude.ClaudeSession
import dev.myair.service.ClaudeSessionsService
import dev.myair.toolwindow.TURN_INTO_PLAN_TOOLTIP
import dev.myair.toolwindow.canTurnIntoPlan
import dev.myair.toolwindow.turnIntoPlan
import java.awt.BorderLayout
import java.beans.PropertyChangeListener
import javax.swing.JComponent
import javax.swing.JPanel
import kotlin.io.path.isDirectory

class ClaudeSessionEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is ClaudeSessionVirtualFile
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = ClaudeSessionEditor(project, file as ClaudeSessionVirtualFile)
    override fun getEditorTypeId() = "claude-session"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/** A session tab: a header naming its session above its [SessionPane], which a tab restored on startup checks before starting. */
class ClaudeSessionEditor(project: Project, private val file: ClaudeSessionVirtualFile) : UserDataHolderBase(), FileEditor, SessionPaneHost {
    override val pane = SessionPane(project, file, checkFirst = file.restored).also { Disposer.register(this, it) }
    private val header = SessionHeader(
        listOf(
            SessionFontHeaderAction(),
            ToggleRepliesHeaderAction(pane),
            TurnIntoPlanHeaderAction(project, file),
            DistillContinueHeaderAction(project, file),
            NewSessionHereAction(project, file),
        ),
    ) { updateHeader() }
    private val root = JPanel(BorderLayout()).apply {
        add(header, BorderLayout.NORTH)
        add(pane.component, BorderLayout.CENTER)
    }

    init {
        ClaudeSessionsService.getInstance().subscribe(this, ::updateHeader)
        updateHeader()
    }

    /** The session the tab shows now ([ClaudeSessionVirtualFile.sessionId] follows `/clear`); before the first scan only the file's title. */
    private fun updateHeader() {
        val service = ClaudeSessionsService.getInstance()
        val session = service.listed.firstOrNull { it.id == file.sessionId }
        header.show(if (session == null) HeaderText(file.title, file.project, null, null, null, file.profile.name.takeIf { it != DEFAULT_PROFILE }) else headerText(session, service.branchOf(session)))
    }

    override fun getComponent(): JComponent = root
    override fun getPreferredFocusedComponent(): JComponent = pane.preferredFocusedComponent
    override fun getName() = "Claude"
    override fun getFile(): VirtualFile = file
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = true
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun dispose() {}
}

/**
 * In a session tab's header: creates a new plan folder where this session shows and hands management of it to this session
 * ([turnIntoPlan]); disabled while the session is not listed yet, lies in a plan, review or canvas folder, or already manages one.
 */
private class TurnIntoPlanHeaderAction(private val project: Project, private val file: ClaudeSessionVirtualFile) :
    DumbAwareAction("Turn into Plan...", TURN_INTO_PLAN_TOOLTIP, AllIcons.Nodes.Target) {
    private fun session() = ClaudeSessionsService.getInstance().listed.firstOrNull { it.id == file.sessionId }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun update(e: AnActionEvent) {
        val session = session()
        e.presentation.isEnabled = session != null && canTurnIntoPlan(session)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val session = session() ?: return
        turnIntoPlan(project, session)
    }
}

/**
 * In a session tab's header: distills the current session into a compact Haiku handoff and continues in a fresh session
 * (or offers immediate start / raw transcript pointer via popup).
 */
private class DistillContinueHeaderAction(private val project: Project, private val file: ClaudeSessionVirtualFile) :
    DumbAwareAction("Distill & Continue...", "Generate a compact Haiku handoff and continue in a fresh session", CONTINUE_SESSION_ICON) {
    private fun session() = ClaudeSessionsService.getInstance().sessions.firstOrNull { it.id == file.sessionId }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun update(e: AnActionEvent) {
        val session = session()
        e.presentation.isEnabled = session != null && session.transcript != null && session.workDir.isDirectory()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val session = session() ?: return
        val comp = e.inputEvent?.component as? JComponent
        if (comp != null) showContinueMenu(project, session, session.workDir, comp)
        else distillAndContinue(project, session, session.workDir, openInComposer = true)
    }
}

/**
 * In a session tab's header: a new session, of the same project, in the folder the tab's session works in now (its `workDir`,
 * which follows `cd` and `EnterWorktree`; a session no scan has seen yet works in the tab's `cwd`), filed in the folder of
 * the tree it shows in (`placeOf`; in a plan the plan's folder, so it goes to `no task`; unscanned: the folder it was filed in);
 * disabled once that folder is gone.
 */
private class NewSessionHereAction(private val project: Project, private val file: ClaudeSessionVirtualFile) :
    DumbAwareAction("New Session Here", NEW_SESSION_HERE_TOOLTIP, NEW_SESSION_HERE_ICON) {
    private fun session() = ClaudeSessionsService.getInstance().listed.firstOrNull { it.id == file.sessionId }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = (session()?.workDir ?: file.cwd).isDirectory()
    }
    override fun actionPerformed(e: AnActionEvent) {
        val session = session()
        if (session != null) newSessionHere(project, session)
        else ClaudeSessionOpener.startNew(project, file.project, file.cwd, folderId = ClaudeSessionsService.getInstance().folders.folderOf(file.sessionId), profile = file.profile)
    }
}

const val NEW_SESSION_HERE_TOOLTIP = "A new Claude session in the folder this session works in, filed where it is"

/** A new session of [session]'s project in the folder it works in now (`workDir`), filed in the folder it shows in (`placeOf`). */
fun newSessionHere(project: Project, session: ClaudeSession) =
    ClaudeSessionOpener.startNew(project, session.project, session.workDir, folderId = ClaudeSessionsService.getInstance().folders.placeOf(session), profile = ProfileStore.getInstance().byName(session.profile))

/** Header toggle button for showing or hiding the replies side panel of a session tab. */
private class ToggleRepliesHeaderAction(private val pane: SessionPane) :
    DumbAwareToggleAction("Show Replies Panel", "Show or hide the list of replies beside the terminal", AllIcons.Actions.PreviewDetails) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun isSelected(e: AnActionEvent) = pane.repliesVisible
    override fun setSelected(e: AnActionEvent, state: Boolean) {
        pane.repliesVisible = state
    }
}

/** Show Replies Panel on any session, plan, review or canvas tab's menu and in ToolsMenu (with shortcut). */
class ToggleRepliesPanelAction :
    DumbAwareToggleAction("Show Replies Panel", "Show or hide the list of replies beside the terminal", AllIcons.Actions.PreviewDetails) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        super.update(e)
        e.presentation.isEnabledAndVisible = sessionPaneOf(e) != null
    }

    override fun isSelected(e: AnActionEvent) = sessionPaneOf(e)?.repliesVisible ?: false

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        sessionPaneOf(e)?.repliesVisible = state
    }
}

internal fun sessionPaneOf(e: AnActionEvent): SessionPane? {
    val project = e.project ?: return null
    val manager = FileEditorManager.getInstance(project)
    val fromFile = e.getData(CommonDataKeys.VIRTUAL_FILE)?.let { file ->
        manager.getEditors(file).filterIsInstance<SessionPaneHost>().firstOrNull()?.pane
    }
    return fromFile ?: (manager.selectedEditor as? SessionPaneHost)?.pane
}
