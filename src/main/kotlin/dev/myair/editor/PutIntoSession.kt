package dev.myair.editor

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.fileEditor.impl.FileEditorOpenOptions
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.util.concurrency.ThreadingAssertions
import dev.myair.planview.shownSessionFiles
import dev.myair.planview.tabFileOf
import dev.myair.prompt.ContinueOrigin
import dev.myair.prompt.DEFAULT_PRESET
import dev.myair.prompt.showContinuePopup
import dev.myair.service.ActiveSession
import dev.myair.service.ClaudeSessionsService
import java.nio.file.Path
import javax.swing.Timer

private const val TITLE = "Add to Claude Session"

/** Why a text cannot go into the message field of a session whose background job the tab follows, and what to do. */
const val NO_FIELD_WITH_JOB = "The session runs in the background and has no message field here. Open its terminal, or stop its job in the tab."

/** How long a terminal may take to show claude's prompt: one that ran already, and one whose claude starts only now. */
private const val PROMPT_LIMIT_MS = 3_000
private const val START_LIMIT_MS = 30_000
private const val LOOK_EVERY_MS = 100

/**
 * Puts a text about [file] into the message field of the open session it belongs to ([chooseSession]), unsent, and the
 * focus with it. When no session is the obvious one the user chooses, in a popup [show] places, among the sessions open in
 * this window and a new one. [text] is given the directory the session's claude resolves relative paths against, null when
 * only absolute ones are safe. EDT.
 */
fun putIntoSession(project: Project, file: Path, show: (JBPopup) -> Unit, text: (dir: Path?) -> String) {
    ThreadingAssertions.assertEventDispatchThread()
    val sessions = ClaudeSessionsService.getInstance().sessions.associateBy { it.id }
    val recent = ActiveSession.getInstance(project).recent
    // A session claude moved elsewhere (`EnterWorktree`, `cd`) belongs to where it works now.
    val open = shownSessionFiles(FileEditorManager.getInstance(project)).distinct()
        .map { tab -> tab to (sessions[tab.sessionId]?.let { session -> session.workDir.takeIf { it != session.cwd } } ?: tab.cwd) }
    val base = projectBase(project)
    ApplicationManager.getApplication().executeOnPooledThread {
        val read = runCatching {
            val own = treePlace(checkNotNull(file.parent) { "$file has no directory" })
            val home = FilePlace(file, own ?: treePlace(base) ?: TreePlace(base, base), inRepository = own != null)
            home to open.map { (tab, dir) -> SessionPlace(tab, dir, treePlace(dir) ?: TreePlace(dir, dir), recent.indexOf(tab).takeIf { it >= 0 }) }
        }
        ApplicationManager.getApplication().invokeLater({
            val (home, places) = read.getOrElse {
                logger<SessionPlace<*>>().error("Cannot tell which session $file belongs to", it)
                return@invokeLater tell(project, "Cannot tell which session the file belongs to: ${it.message}")
            }
            // Closed while the places were read.
            val still = shownSessionFiles(FileEditorManager.getInstance(project))
            when (val choice = chooseSession(home, places.filter { it.tab in still })) {
                is SessionChoice.Take -> put(project, choice.session, text)
                is SessionChoice.Ask -> show(chooser(project, home, choice.sessions, text))
            }
        }, ModalityState.nonModal(), project.disposed)
    }
}

private class Option(val label: String, val run: () -> Unit) {
    override fun toString() = label
}

private fun chooser(project: Project, file: FilePlace, sessions: List<SessionPlace<ClaudeSessionVirtualFile>>, text: (Path?) -> String): JBPopup {
    val options = sessions.map { session ->
        val where = when (nearness(file, session)) {
            Nearness.SAME_FOLDER -> ""
            Nearness.SAME_REPOSITORY -> "  —  works in ${session.place.tree.fileName ?: session.place.tree}, a different work tree"
            Nearness.OTHER_PROJECT -> "  —  a different project, ${session.tab.project.fileName ?: session.tab.project}"
        }
        Option(session.tab.title + where) { put(project, session, text) }
    }
    val tree = file.place.tree
    // The composer can still move the session to the main checkout, where a relative path would name that one's own copy.
    val reference = text(tree.takeIf { it == file.place.repository })
    val new = Option("New session in ${tree.fileName ?: tree}...") {
        showContinuePopup(project, DEFAULT_PRESET, ContinueOrigin(file.place.repository, tree, folderId = null, planStart = null, initialPrompt = "$reference "))
    }
    return JBPopupFactory.getInstance().createPopupChooserBuilder(options + new)
        .setTitle(TITLE)
        .setNamerForFiltering { it.toString() }
        .setItemChosenCallback { it.run() }
        .createPopup()
}

/** Shows [session]'s tab and puts the text into its field as soon as there is one. */
private fun put(project: Project, session: SessionPlace<ClaudeSessionVirtualFile>, text: (Path?) -> String) {
    val file = session.tab
    val piece = text(session.dir.takeIf { it == file.cwd })
    val terminals = SessionTerminals.getInstance()
    val limit = if (terminals.runs(file) && !terminals.starting(file)) PROMPT_LIMIT_MS else START_LIMIT_MS
    // Beside the code it may already show in another split.
    FileEditorManagerEx.getInstanceEx(project).openFile(tabFileOf(file), null, FileEditorOpenOptions(requestFocus = true, reuseOpen = true))
    fun placed() = panes(project, file).any { it.place(piece) }
    if (placed()) return told(project, file)
    // No waiting helps: the field is back only once the job has ended.
    if (panes(project, file).any { it.followsJob }) return refused(project, session, text)
    val end = System.nanoTime() + limit * 1_000_000L
    Timer(LOOK_EVERY_MS, null).apply {
        addActionListener {
            when {
                project.isDisposed || panes(project, file).isEmpty() -> stop()
                placed() -> { stop(); told(project, file) }
                System.nanoTime() > end || !terminals.runs(file) -> { stop(); refused(project, session, text) }
            }
        }
        start()
    }
}

private fun panes(project: Project, file: ClaudeSessionVirtualFile): List<SessionPane> =
    FileEditorManager.getInstance(project).getAllEditors(tabFileOf(file)).filterIsInstance<SessionPaneHost>().mapNotNull { it.pane }

private fun told(project: Project, file: ClaudeSessionVirtualFile) {
    if (SessionTerminals.getInstance().waitsForTrust(file)) tell(project, "\"${file.title}\" waits for you to trust its folder. The text is in its message field, which shows after that.")
}

private fun refused(project: Project, session: SessionPlace<ClaudeSessionVirtualFile>, text: (Path?) -> String) {
    val file = session.tab
    val again = "Try Again" to { put(project, session, text) }
    val terminals = SessionTerminals.getInstance()
    if (panes(project, file).any { it.followsJob }) {
        return tell(project, "Nothing was added. $NO_FIELD_WITH_JOB", again, "Open in Terminal" to { terminals.switch(file, SessionLook.TERMINAL) })
    }
    if (!terminals.runs(file)) return tell(project, "\"${file.title}\" does not run in its tab, so nothing was added. Start it there first.", again)
    if (file.look == SessionLook.VIEW) return tell(project, "\"${file.title}\" does not show its message field, so nothing was added. Look into its tab.", again)
    tell(
        project, "The terminal of \"${file.title}\" does not show Claude's prompt, only perhaps a question or a menu, so nothing was typed into it. Answer it first, or use the session view, which always has a message field.",
        again, "Open in Session View" to { terminals.switch(file, SessionLook.VIEW) },
    )
}

private fun tell(project: Project, message: String, vararg actions: Pair<String, () -> Unit>) =
    NotificationGroupManager.getInstance().getNotificationGroup("My Air").createNotification(TITLE, message, NotificationType.WARNING)
        .apply { for ((label, run) in actions) addAction(NotificationAction.createSimpleExpiring(label) { run() }) }
        .notify(project)
