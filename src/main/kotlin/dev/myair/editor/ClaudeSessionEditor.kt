package dev.myair.editor

import com.intellij.util.ui.JBUI
import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.ProfileStore
import com.intellij.icons.AllIcons
import com.intellij.ide.DataManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import dev.myair.actions.distillAndContinue
import dev.myair.actions.showContinueMenu
import dev.myair.claude.ClaudeSession
import dev.myair.claude.SessionStatus
import dev.myair.service.ActiveSession
import dev.myair.service.ClaudeSessionsService
import dev.myair.tabs.SessionHosts
import dev.myair.toolwindow.PIN
import dev.myair.toolwindow.SETTLE
import dev.myair.toolwindow.TURN_INTO_PLAN_TOOLTIP
import dev.myair.toolwindow.canTurnIntoPlan
import dev.myair.toolwindow.turnIntoPlan
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.datatransfer.StringSelection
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
    override val pane = SessionPane(
        project,
        file,
        // A tab closed and opened again finds its own process running, which is no reason to ask.
        checkFirst = file.restored && !SessionTerminals.getInstance().runs(file),
        onCwdChanged = {
            FileEditorManagerEx.getInstanceEx(project).updateFilePresentation(file)
            updateHeader()
        },
        onModelChanged = { updateHeader() },
    ).also { Disposer.register(this, it) }
    private val header = SessionHeader(
        listOf(
            PinSessionHeaderAction(file),
            SettleSessionHeaderAction(file),
            SwitchLookHeaderAction(file),
            SessionFontHeaderAction(pane),
            CopySessionReferenceHeaderAction(file),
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
        // Remembers which session was looked at last, from the first tab on.
        ActiveSession.getInstance(project)
        ClaudeSessionsService.getInstance().subscribe(this, ::updateHeader)
        updateHeader()
    }

    private fun updateHeader() {
        header.showSession(file)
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

/** The session [file] shows now ([ClaudeSessionVirtualFile.sessionId] follows `/clear`); before the first scan the file's title and the directory it started in. */
private fun SessionHeader.showSession(file: ClaudeSessionVirtualFile) {
    val service = ClaudeSessionsService.getInstance()
    val session = service.listed.firstOrNull { it.id == file.sessionId }
    val status = service.live[file.sessionId]?.status
    val text = if (session != null) headerText(session, service.branchOf(session))
    else HeaderText(file.title, file.project, file.cwd, service.heads[file.cwd]?.branch, null, null, file.profile.name.takeIf { it != DEFAULT_PROFILE })
    show(text, sign = session to status)
    val working = status == SessionStatus.WORKING
    val model = SessionTerminals.getInstance().viewModel(file)
    showCache { now -> session?.let { headerCache(it, working, model, now) } }
}

/**
 * [pane] of a folder's manager under the header a session tab has, with the actions that make sense for a manager: what
 * files, settles or hands over a session is the folder's to offer. Whoever shows it calls [update] when the session changes.
 */
class ManagerSession(private val pane: SessionPane) : JPanel(BorderLayout()) {
    private val header: SessionHeader = SessionHeader(
        listOf(SwitchLookHeaderAction(pane.file), SessionFontHeaderAction(pane), CopySessionReferenceHeaderAction(pane.file), ToggleRepliesHeaderAction(pane)),
    ) { update() }

    init {
        add(header, BorderLayout.NORTH)
        add(pane.component, BorderLayout.CENTER)
        update()
    }

    fun update() {
        header.showSession(pane.file)
    }

    /**
     * The splitter keeps both halves at these sizes: a long title in the header must not take the width of the content beside
     * it, nor wide content the width the message field needs for its buttons.
     */
    override fun getMinimumSize() = Dimension(JBUI.scale(340), super.getMinimumSize().height)
}

private const val SWITCH_TO_VIEW = "Open in Session View"
private const val SWITCH_TO_TERMINAL = "Open in Terminal"

/** Shows [presentation] as the switch of [file]'s session to its other look; disabled while the session starts or does not run here. */
private fun updateSwitch(presentation: Presentation, file: ClaudeSessionVirtualFile) {
    val toTerminal = file.look == SessionLook.VIEW
    presentation.text = if (toTerminal) SWITCH_TO_TERMINAL else SWITCH_TO_VIEW
    presentation.description = if (toTerminal) "Go on with this conversation in claude's terminal" else "Go on with this conversation as a rendered thread"
    presentation.icon = if (toTerminal) AllIcons.Debugger.Console else AllIcons.Actions.Preview
    val terminals = SessionTerminals.getInstance()
    presentation.isEnabled = terminals.runs(file) && (!terminals.starting(file) || terminals.waitsForTrust(file))
}

/** In a session's header: goes on with the session in the terminal or in the session view, whichever does not show it now. */
private class SwitchLookHeaderAction(private val file: ClaudeSessionVirtualFile) : DumbAwareAction(SWITCH_TO_VIEW, null, AllIcons.Actions.Preview) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun update(e: AnActionEvent) = updateSwitch(e.presentation, file)
    override fun actionPerformed(e: AnActionEvent) = SessionTerminals.getInstance().switch(file, file.look.other)
}

/** As the header's button, on the menu of a session's or a folder's tab and in ToolsMenu. */
class SwitchSessionLookAction : DumbAwareAction() {
    private fun file(e: AnActionEvent) = sessionPaneOf(e)?.file

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun update(e: AnActionEvent) {
        val file = file(e)
        e.presentation.isEnabledAndVisible = file != null
        if (file != null && e.presentation.isVisible) updateSwitch(e.presentation, file)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val file = file(e) ?: return
        SessionTerminals.getInstance().switch(file, file.look.other)
    }
}

/** In a session tab's header: pins or unpins the current session ([PIN]). */
private class PinSessionHeaderAction(private val file: ClaudeSessionVirtualFile) :
    DumbAwareToggleAction(PIN.text, PIN.description, PIN.icon) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun isSelected(e: AnActionEvent) = file.sessionId in ClaudeSessionsService.getInstance().pins.sessions
    override fun setSelected(e: AnActionEvent, state: Boolean) {
        ClaudeSessionsService.getInstance().updatePins { pins ->
            if (state) pins.pin(listOf(file.sessionId)) else pins.unpin(listOf(file.sessionId))
        }
    }
}

/** In a session tab's header: settles or unsettles the current session ([SETTLE]). */
private class SettleSessionHeaderAction(private val file: ClaudeSessionVirtualFile) :
    DumbAwareToggleAction(SETTLE.text, SETTLE.description, SETTLE.icon) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun isSelected(e: AnActionEvent) = file.sessionId in ClaudeSessionsService.getInstance().pins.settled
    override fun setSelected(e: AnActionEvent, state: Boolean) {
        ClaudeSessionsService.getInstance().updatePins { pins ->
            if (state) pins.settle(listOf(file.sessionId)) else pins.unsettle(listOf(file.sessionId))
        }
    }
}

/**
 * In a session tab's header: creates a new plan folder where this session shows and hands management of it to this session
 * ([turnIntoPlan]); disabled while the session is not listed yet, lies in a plan, review or canvas folder, or already manages one.
 */
private class TurnIntoPlanHeaderAction(private val project: Project, private val file: ClaudeSessionVirtualFile) :
    DumbAwareAction("Turn into Plan...", TURN_INTO_PLAN_TOOLTIP, PLAN_ICON) {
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
        val start: (String?) -> Unit = { effort ->
            val session = session()
            if (session != null) newSessionHere(project, session, effort)
            else ClaudeSessionOpener.startNew(
                project,
                file.project,
                file.cwd,
                args = newSessionHereArgs(effort),
                folderId = ClaudeSessionsService.getInstance().folders.folderOf(file.sessionId),
                profile = file.profile,
            )
        }
        val comp = e.inputEvent?.component as? JComponent
        if (comp != null) showNewSessionHereMenu(comp, start)
        else start(null)
    }
}

const val NEW_SESSION_HERE_TOOLTIP = "A new Claude session in the folder this session works in, filed where it is"

/** Effort levels offered when starting a new session from New Session Here. */
val NEW_SESSION_HERE_EFFORTS = listOf("low", "medium", "high")

/** `claude` flags added by [newSessionHere] for [effort] (null leaves `--effort` out). */
fun newSessionHereArgs(effort: String?): List<String> {
    if (effort == null) return emptyList()
    require(effort in NEW_SESSION_HERE_EFFORTS) { "effort $effort is not one of $NEW_SESSION_HERE_EFFORTS" }
    return listOf("--effort", effort)
}

/** Popup menu under [anchor] letting the user pick the effort for a new session started here. */
fun showNewSessionHereMenu(anchor: JComponent, start: (effort: String?) -> Unit) {
    val group = DefaultActionGroup(
        buildList {
            add(DumbAwareAction.create("Default") { start(null) })
            NEW_SESSION_HERE_EFFORTS.forEach { level ->
                add(DumbAwareAction.create(level.replaceFirstChar(Char::uppercase)) { start(level) })
            }
        },
    )
    JBPopupFactory.getInstance()
        .createActionGroupPopup("New Session Here", group, DataManager.getInstance().getDataContext(anchor), JBPopupFactory.ActionSelectionAid.MNEMONICS, true)
        .showUnderneathOf(anchor)
}

/** A new session of [session]'s project in the folder it works in now (`workDir`), filed in the folder it shows in (`placeOf`), optionally with [effort]. */
fun newSessionHere(project: Project, session: ClaudeSession, effort: String? = null) =
    ClaudeSessionOpener.startNew(
        project,
        session.project,
        session.workDir,
        args = newSessionHereArgs(effort),
        folderId = ClaudeSessionsService.getInstance().folders.placeOf(session),
        profile = ProfileStore.getInstance().byName(session.profile),
    )

const val COPY_SESSION_REF_TOOLTIP = "Copy session name and ID to clipboard to identify it in another thread"

/** Formats a session's [title] and [sessionId] for pasting into another thread to identify it. */
fun sessionReference(sessionId: String, title: String): String {
    val clean = title.replace(Regex("\\s+"), " ").trim()
    return if (clean.isEmpty()) sessionId else "$clean ($sessionId)"
}

/** Copies [sessionReference] for [sessionId] and [title] to the system clipboard. */
fun copySessionReference(sessionId: String, title: String) {
    CopyPasteManager.getInstance().setContents(StringSelection(sessionReference(sessionId, title)))
}

/** In a session tab's header: copies the current session's name and ID to the clipboard. */
private class CopySessionReferenceHeaderAction(private val file: ClaudeSessionVirtualFile) :
    DumbAwareAction("Copy Session Reference", COPY_SESSION_REF_TOOLTIP, AllIcons.Actions.Copy) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun actionPerformed(e: AnActionEvent) {
        val title = ClaudeSessionsService.getInstance().sessions.firstOrNull { it.id == file.sessionId }?.title ?: file.title
        copySessionReference(file.sessionId, title)
    }
}

/** On a session's context menu: picks an existing directory and resumes the selected session there. */
class OpenInAnotherDirectoryAction(private val selected: () -> List<ClaudeSession>) :
    DumbAwareAction("Open in Another Directory...", "Choose a directory and resume this session there", AllIcons.Actions.MenuOpen) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun update(e: AnActionEvent) {
        val session = selected().singleOrNull()
        e.presentation.isVisible = session != null
        e.presentation.isEnabled = session != null && SessionHosts.findTab(session.id) == null
    }
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val session = selected().singleOrNull() ?: return
        ClaudeSessionOpener.openInAnotherDirectory(project, session)
    }
}

/** On a session's context menu: copies the selected session's name and ID to the clipboard. */
class CopySessionReferenceAction(private val selected: () -> List<ClaudeSession>) :
    DumbAwareAction("Copy Session Reference", COPY_SESSION_REF_TOOLTIP, AllIcons.Actions.Copy) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = selected().singleOrNull() != null
    }
    override fun actionPerformed(e: AnActionEvent) {
        val session = selected().singleOrNull() ?: return
        copySessionReference(session.id, session.title)
    }
}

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
