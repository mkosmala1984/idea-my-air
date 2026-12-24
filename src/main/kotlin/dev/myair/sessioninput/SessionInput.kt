package dev.myair.sessioninput

import com.google.gson.JsonObject
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.myair.sessionview.PermissionRequest
import dev.myair.sessionview.ProcessEnd
import dev.myair.sessionview.SessionCapabilities
import dev.myair.sessionview.SessionHost
import dev.myair.sessionview.SessionInfo
import dev.myair.sessionview.ThreadChange
import dev.myair.sessionview.UserMessage
import java.awt.BorderLayout
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.Timer

/** The `/` commands that work only in claude's terminal, as the last session told: a new one tells them only in its first turn. */
private const val TERMINAL_COMMANDS = "dev.myair.sessioninput.terminalCommands"

/**
 * The bottom of the session view: the message field and, docked above it, the permission or question claude waits for.
 * [dir] is the session's directory. It knows nothing of the thread's page or the tab: whoever holds it calls [attach]
 * before the host starts, [started] when it has, and passes on what the host's listener is told. It outlives the host, so
 * what is being written stays when the session goes to the terminal and comes back in another one. [attach] and [focusRequest]
 * are for the EDT, the rest for any thread.
 */
class SessionInput(private val dir: Path, parent: Disposable) : JPanel(ColumnLayout()), SessionHost.Listener {
    private var host: SessionHost? = null
    private var running = false
    private var status: String? = "Starting Claude..."
    private var wasWorking = false
    private val requests = RequestQueue()
    private var card: RequestCard? = null
    private var shownRequest: String? = null
    @Volatile private var disposed = false
    private val refreshing = AtomicBoolean()

    private val chips = SettingChips(::edt) { composer.tell(it) }
    private val composer: SessionComposer = SessionComposer(dir, PromptHistory(::prompts), chips.component, ::send, ::interrupt, parent)
    private val requestPlace = clear(BorderLayout())

    /** A message goes from the queue to the thread at once when claude is idle: shown for that moment it would only flicker. */
    private val queueDelay = Timer(QUEUE_DELAY_MS) { refresh(showQueue = true) }.apply { isRepeats = false }

    /** Where the focus goes when the session is shown. */
    val focusTarget: JComponent get() = composer.field

    init {
        border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()), JBUI.Borders.empty(10, 0, 12, 0))
        composer.terminalOnly = PropertiesComponent.getInstance().getList(TERMINAL_COMMANDS).orEmpty().toSet()
        add(clear(VerticalLayout(JBUI.scale(8))).apply { add(requestPlace); add(composer) })
        shortcut(KeyEvent.VK_UP) { focusRequest() }
        shortcut(KeyEvent.VK_DOWN) { focusTarget.requestFocusInWindow() }
        Disposer.register(parent) { disposed = true; queueDelay.stop() }
        show(working = false, queued = emptyList())
    }

    private fun shortcut(key: Int, run: () -> Unit) = object : DumbAwareAction() {
        override fun actionPerformed(e: AnActionEvent) = run()
    }.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(key, InputEvent.ALT_DOWN_MASK)), this)

    /** Takes [host], not started yet, in place of the one before, which has ended. */
    fun attach(host: SessionHost) {
        check(!running) { "the session before still runs" }
        this.host = host
        status = "Starting Claude..."
        requests.clear()
        showRequest()
        composer.forgetProblem()
        show(working = false, queued = emptyList())
    }

    /** The attached host's process answered with [capabilities]. */
    fun started(capabilities: SessionCapabilities) = edt {
        running = true
        status = null
        composer.commands = capabilities.commands
        chips.started(attached().process, capabilities.models, capabilities.permissionMode)
        refresh()
    }

    /** The host could not be started. */
    fun failed(problem: String) = edt {
        status = problem
        show(working = false, queued = emptyList())
    }

    /** Moves the focus to the request claude waits for, if any; false when there is none. */
    fun focusRequest(): Boolean {
        val shown = card ?: return false
        shown.takeFocus()
        return true
    }

    override fun changed(changes: List<ThreadChange>) {
        // Every piece of an answer comes here; one look at the host is enough for all until it is taken.
        if (refreshing.compareAndSet(false, true)) edt { refreshing.set(false); refresh() }
    }

    override fun requested(request: PermissionRequest) = edt { requests.add(request); showRequest() }

    override fun requestWithdrawn(id: String) = edt { requests.remove(id); showRequest() }

    override fun info(info: SessionInfo) = edt {
        composer.terminalOnly = info.terminalCommands.toSet()
        PropertiesComponent.getInstance().setList(TERMINAL_COMMANDS, info.terminalCommands)
        chips.modelIs(info.model)
        chips.modeIs(info.permissionMode)
    }

    override fun modeChanged(mode: String) = edt { chips.modeIs(mode) }

    override fun ended(end: ProcessEnd) {
        val unread = attached().unread
        edt {
            running = false
            status = if (end.requested) "Claude is not running." else "Claude ended (exit code ${end.exitCode}). Your message is kept."
            requests.clear()
            showRequest()
            chips.ended()
            if (unread.isNotEmpty()) composer.putBack(unread)
            show(working = false, queued = emptyList())
        }
    }

    private fun attached() = checkNotNull(host) { "no session attached" }

    private fun edt(run: () -> Unit) = ApplicationManager.getApplication().invokeLater({ if (!disposed) run() }, ModalityState.any())

    private fun prompts(): List<String> = host?.let { host -> host.turns.mapNotNull { it.prompt?.text } + host.queued }.orEmpty()

    private fun refresh(showQueue: Boolean = false) {
        if (!running) return
        val host = attached()
        val working = host.working
        val queued = host.queued
        if (queued.isEmpty()) queueDelay.stop() else if (!working && !showQueue) queueDelay.start()
        if (wasWorking && !working) chips.refresh()
        wasWorking = working
        show(working, if (working || showQueue) queued else emptyList())
    }

    private fun show(working: Boolean, queued: List<String>) = composer.show(ComposerState(running, working, queued, status))

    private fun send(message: UserMessage) {
        attached().send(message.text, message.images)
        refresh()
    }

    private fun interrupt() {
        attached().process.interrupt().whenComplete { _, e -> if (e != null && !isEnd(e)) edt { composer.tell("Not interrupted: ${words(e)}") } }
    }

    private fun showRequest() {
        val request = requests.current
        if (request?.id != shownRequest) {
            val focused = UIUtil.isFocusAncestor(requestPlace)
            shownRequest = request?.id
            requestPlace.removeAll()
            card = request?.let(::cardOf)?.also { requestPlace.add(it, BorderLayout.CENTER) }
            if (focused) card?.takeFocus() ?: focusTarget.requestFocusInWindow()
        }
        card?.waiting(requests.size - 1)
        requestPlace.isVisible = card != null
        revalidate()
        repaint()
    }

    private fun cardOf(request: PermissionRequest): RequestCard {
        val leave = { focusTarget.requestFocusInWindow(); Unit }
        val process = attached().process
        if (request.questions.isNotEmpty()) return QuestionCard(
            request, { answers -> answered(request) { process.answer(request, answers) } }, { answered(request) { process.deny(request, UNANSWERED) } }, leave,
        )
        val permission = PermissionCard(
            request, { granted: List<JsonObject> -> answered(request) { process.allow(request, granted) } },
            { reason -> answered(request) { process.deny(request, denialText(reason)) } }, leave,
        )
        ApplicationManager.getApplication().executeOnPooledThread {
            val text = described(request)
            edt { permission.show(text) }
        }
        return permission
    }

    /** Reads the file it would change. One that cannot be read is told, and the change shown without what is there now. */
    private fun described(request: PermissionRequest): PermissionText {
        val file = changedFile(request)?.let(dir::resolve) ?: return permissionText(request, null)
        if (!Files.exists(file)) return permissionText(request, null)
        return try {
            if (Files.size(file) > MAX_COMPARED) throw IOException("it has ${Files.size(file)} bytes")
            permissionText(request, Files.readString(file))
        } catch (e: IOException) {
            permissionText(request, "").let { it.copy(notes = it.notes + "The file is there but cannot be compared: ${e.message}") }
        }
    }

    private fun answered(request: PermissionRequest, reply: () -> Boolean) {
        try {
            // False: withdrawn a moment ago, and its message is on the way here.
            reply()
        } catch (e: IllegalStateException) {
            return composer.tell("Not answered: ${e.message}")
        }
        requests.remove(request.id)
        showRequest()
    }

    private companion object {
        const val QUEUE_DELAY_MS = 400
        const val MAX_COMPARED = 5_000_000L
    }
}
