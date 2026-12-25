package dev.myair.sessionpage

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.awt.RelativePoint
import dev.myair.sessioninput.Draft
import dev.myair.sessioninput.DraftImage
import dev.myair.sessioninput.SessionInput
import dev.myair.sessioninput.words
import dev.myair.sessionview.ImageAttachment
import dev.myair.sessionview.SessionHost
import dev.myair.sessionview.TranscriptPoint
import dev.myair.sessionview.Turn
import dev.myair.sessionview.TurnState
import dev.myair.sessionview.UserMessage
import dev.myair.sessionview.transcriptPoint
import java.awt.Point
import java.util.concurrent.TimeUnit
import javax.swing.Icon
import javax.swing.JComponent

/**
 * Where a new session begins: with the conversation up to the transcript's line [upTo], or with none when that is null, the
 * [draft] in its field, and [settings], flags of claude.
 */
class NewSessionPoint(val upTo: String?, val draft: Draft, val settings: Map<String, String>)

/**
 * Going back to a message of the thread and beginning a session from one. [page] is what popups stand over, [tell] is given
 * what the messages offer whenever that changes, [notify] and [warn] say what did not work. [attach], [started], [begun],
 * [changed] and [ended] are for any thread, the rest for the EDT.
 */
internal class PointActions(
    private val tab: SessionViewTab, private val input: SessionInput, private val page: () -> JComponent, private val tell: (Points) -> Unit,
    private val notify: (String) -> Unit, private val warn: (String) -> Unit, private val edt: (() -> Unit) -> Unit,
) {
    @Volatile private var host: SessionHost? = null
    @Volatile private var known = false
    @Volatile private var running = false
    @Volatile private var followed = false
    @Volatile private var hasBegun = true
    @Volatile private var told: Points? = null

    /** A rewind is being prepared, asked or made. */
    private var rewinding = false

    fun attach(host: SessionHost, begun: Boolean) {
        this.host = host
        running = false
        followed = false
        hasBegun = begun
        changed()
    }

    /** A background job runs the session, and only its own terminal can ask it for anything. */
    fun follow() {
        followed = true
        changed()
    }

    fun started() {
        known = true
        running = true
        changed()
    }

    fun begun() {
        hasBegun = true
        changed()
    }

    fun ended() {
        running = false
        changed()
    }

    private fun now() = pointsOf(known, running, hasBegun, host?.compacted, followed)

    fun changed() {
        val now = now()
        if (now == told) return
        told = now
        tell(now)
    }

    /** Tells a new page. */
    fun show() = tell(now().also { told = it })

    fun menu(turn: String, x: Int, y: Int) {
        val turns = host?.turns ?: return
        val now = now()
        val group = DefaultActionGroup(
            PointAction("Rewind to Here...", AllIcons.Actions.Rollback, now.rewindOff(turns, turn)) { rewind(turn) },
            PointAction("New Session from Here...", AllIcons.Vcs.Branch, now.newSession) { newSession(turn, x, y) },
        )
        JBPopupFactory.getInstance()
            .createActionGroupPopup(null, group, SimpleDataContext.getProjectContext(tab.project), JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, true)
            .show(RelativePoint(page(), Point(x, y)))
    }

    private class PointAction(name: String, icon: Icon, private val off: String?, private val run: () -> Unit) :
        DumbAwareAction(name, off, icon) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = off == null
            e.presentation.putClientProperty(ActionUtil.SECONDARY_TEXT, off)
        }
        override fun actionPerformed(e: AnActionEvent) = run()
    }

    /** A message of the thread with its place in the transcript, as they are when asked for. */
    private class Found(val host: SessionHost, val turns: List<Turn>, val turn: Turn, val point: TranscriptPoint) {
        val prompt = checkNotNull(turn.prompt) { "turn ${turn.id} has no message" }
        val message get() = UserMessage(prompt.text, point.images)
        /** The messages of the user's from this one on. */
        val messages = turns.drop(turns.indexOf(turn)).count { it.prompt != null }
    }

    private fun find(turn: String): Found? {
        val host = checkNotNull(host) { "no session to look in" }
        val turns = host.turns
        val at = turns.indexOfFirst { it.id == turn }
        check(at >= 0) { "no turn $turn in the thread" }
        val transcript = tab.transcript() ?: return null
        val point = transcriptPoint(transcript, host.messagesOf(turn), turns.getOrNull(at + 1)?.id) { problem, e -> thisLogger().warn(problem, e) } ?: return null
        return Found(host, turns, turns[at], point)
    }

    /** Runs [work] off the EDT and [then] with what it gave on it; [failed] when either could not. */
    private fun <T : Any> find(work: () -> T?, failed: () -> Unit = {}, then: (T) -> Unit) = ApplicationManager.getApplication().executeOnPooledThread {
        val found = runCatching(work).onFailure { thisLogger().error("Cannot find a message in the transcript", it) }
        // Not [edt]: a dialog or popup opened from there would be no place for the platform to refresh files in.
        ApplicationManager.getApplication().invokeLater({
            val value = found.getOrNull()
            if (value != null) return@invokeLater then(value)
            failed()
            notify(found.exceptionOrNull()?.let { "This message cannot be found in Claude's transcript: ${it.message}" } ?: "Claude has not written this message to its transcript yet. Try again in a moment.")
        }, ModalityState.nonModal(), tab.project.disposed)
    }

    private class Asked(val found: Found, val files: List<String>)

    fun rewind(turn: String) {
        val turns = host?.turns ?: return
        now().rewindOff(turns, turn)?.let { return notify("$it.") }
        if (rewinding) return
        rewinding = true
        find({
            find(turn)?.let { found ->
                // Without a checkpoint, as in a session run before by the terminal, only the conversation goes back.
                val files = runCatching { found.host.process.rewindFiles(found.point.target, dryRun = true).get(FILES_LIMIT_SECONDS, TimeUnit.SECONDS) }
                    .onFailure { thisLogger().warn("Cannot tell which files a rewind would bring back", it) }.getOrNull()
                Asked(found, files?.takeIf { it.problem == null }?.files.orEmpty())
            }
        }, { rewinding = false }) { ask(it) }
    }

    private fun ask(asked: Asked) {
        val found = asked.found
        val host = found.host
        val text = rewindConsequences(found.messages, host.working, host.queued.size, host.runningTasks, asked.files.isNotEmpty())
        val dialog = RewindDialog(tab.project, found.prompt.text, text, asked.files, tab.dir)
        if (!dialog.showAndGet() || this.host !== host || !running) {
            rewinding = false
            return
        }
        host.rewind(found.turn.id, found.point.target).whenComplete { done, e ->
            edt {
                rewinding = false
                val refused = e ?: done.refused
                if (refused != null) {
                    // Those come back even so; a process that ended gives them back by itself.
                    if (done != null && done.unread.isNotEmpty()) input.putBack(done.unread)
                    warn("The conversation was not taken back: ${words(refused)}")
                    return@edt
                }
                input.putBack(listOf(found.message) + done.unread)
                input.focusTarget.requestFocusInWindow()
                if (dialog.withFiles) bringBack(host, found.point.target)
            }
        }
    }

    private fun bringBack(host: SessionHost, target: String) {
        host.process.rewindFiles(target, dryRun = false).whenComplete { back, e ->
            edt {
                val problem = if (e != null) words(e) else back.problem
                if (problem != null) warn("The conversation was taken back, but the files were not: $problem")
                else LocalFileSystem.getInstance().refresh(true)
            }
        }
    }

    fun newSession(turn: String, x: Int, y: Int) {
        now().newSession?.let { return notify("$it.") }
        find({ find(turn) }) { found ->
            val popup = NewSessionPopup(input.runningSettings, found.point, answered = found.turn.state != TurnState.WORKING) { after, settings ->
                val draft = if (after) Draft("", emptyList()) else Draft(found.prompt.text, found.point.images.mapIndexed(::draftImage))
                tab.startFrom(NewSessionPoint(if (after) checkNotNull(found.point.after) else found.point.before, draft, settings))
            }
            popup.show(RelativePoint(page(), Point(x, y)))
        }
    }

    private fun draftImage(index: Int, image: ImageAttachment) = DraftImage("Image ${index + 1}", image)

    private companion object {
        const val FILES_LIMIT_SECONDS = 10L
    }
}
