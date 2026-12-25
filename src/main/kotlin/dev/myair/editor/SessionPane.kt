package dev.myair.editor

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.editor.impl.EditorComponentImpl
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.terminal.TerminalFontSizeProvider
import com.intellij.terminal.frontend.view.TerminalView
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.UIUtil
import dev.myair.MyAirSettings
import dev.myair.claude.LiveSession
import dev.myair.claude.LiveSessionRegistry
import dev.myair.sessionpage.SessionView
import dev.myair.store.Homes
import dev.myair.store.ProfileStore
import dev.myair.store.PromptFiles
import dev.myair.tabs.SessionHosts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.plugins.terminal.TerminalFontSettingsListener
import org.jetbrains.plugins.terminal.TerminalFontSettingsService
import org.jetbrains.plugins.terminal.TerminalFontSizeProviderImpl
import java.awt.BorderLayout
import java.awt.Color
import java.awt.GridBagLayout
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.JPanel
import kotlin.io.path.isDirectory
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The longest message [SessionPane.send] types itself. */
internal const val MESSAGE_CHARS = 400

/** How long [SessionPane.send] waits for a view that does not know yet that its process takes pastes. */
private val PASTE_MODE_LIMIT = 10.seconds

/** What [SessionPane.send] types for [text]: itself when one short line, else a line naming the file [write] puts it in. */
internal fun messageToType(text: String, write: (String) -> Path): String =
    if ('\n' in text || text.length > MESSAGE_CHARS) "My message is in the file ${write(text)}: read it whole and do what it says." else text

/** What embeds a [SessionPane]: a session tab, or a folder's tab showing its manager session (none while loading or once its plan is gone). */
interface SessionPaneHost {
    val pane: SessionPane?
}

/** The grid of the editor a reworked terminal shows now: its output, or the alternate buffer of a fullscreen program like `claude`. */
private class EditorGrid(view: TerminalView) : TextGrid {
    private val editor = UIUtil.findComponentsOfType(view.component, EditorComponentImpl::class.java).map { it.editor }
        .single { it.component.isVisible }
    override val visibleWidth get() = editor.scrollingModel.visibleArea.width
    override val charWidth get() = checkNotNull(editor.characterGrid) { "terminal editor without a character grid" }.charWidth
    override val background: Color get() = editor.backgroundColor
}

/**
 * Shows the session's `claude`, which [SessionTerminals] runs apart from the pane: disposing it detaches it or ends it
 * ([SessionTerminals.release]). With [checkFirst] (a tab restored on startup) it starts only when its directory exists and
 * its session runs nowhere else, or when the user chooses Open Anyway.
 */
class SessionPane(
    private val project: Project,
    val file: ClaudeSessionVirtualFile,
    checkFirst: Boolean,
    private val onCwdChanged: (Path) -> Unit = {},
    private val onModelChanged: () -> Unit = {},
) : Disposable {
    private val content = JPanel(BorderLayout())
    private var repliesSide = RepliesSide.current
    private val replies = SessionRepliesPanel(file, this, { repliesSide }, ::flipRepliesSide) { repliesVisible = false }
    private val sideContainer = JPanel(BorderLayout()).apply { isVisible = false }
    private var dockedTaskView: BackgroundTaskView? = null
    private val splitter = OnePixelSplitter(false, REPLIES_SPLIT_KEY, if (repliesSide == RepliesSide.LEFT) 0.35f else 0.65f)
    /** The view of the process this pane shows; null while it starts, shows elsewhere or a notice stands instead. */
    private var view: TerminalView? = null

    /** The session's thread, shown instead of a terminal ([SessionLook.VIEW]). */
    private var thread: SessionView? = null
    private var disposed = false

    /** What this pane showed last had the focus. */
    private var focused = false

    /** Whether the side panel listing this session's replies is shown beside the terminal. */
    var repliesVisible: Boolean = false
        set(value) {
            if (field == value && (!value || dockedTaskView == null)) return
            field = value
            if (value) {
                clearDockedTask()
                sideContainer.removeAll()
                sideContainer.add(replies, BorderLayout.CENTER)
                sideContainer.isVisible = true
            } else if (dockedTaskView == null) {
                sideContainer.isVisible = false
            }
            replies.setActive(value)
            splitter.revalidate()
            splitter.repaint()
        }

    /** Docks a live [BackgroundTaskView] for [task] beside the terminal in this session pane. */
    fun showBackgroundTask(session: dev.myair.claude.ClaudeSession, task: dev.myair.claude.BackgroundTask) {
        repliesVisible = false
        clearDockedTask()
        val taskView = BackgroundTaskView(
            project = project,
            sessionId = session.id,
            taskId = task.id,
            parent = this,
            onOpenInTab = {
                BackgroundTaskOpener.open(project, session, task)
                closeDockedTask()
            },
            onClose = ::closeDockedTask,
        )
        com.intellij.openapi.util.Disposer.register(this, taskView)
        dockedTaskView = taskView
        sideContainer.removeAll()
        sideContainer.add(taskView, BorderLayout.CENTER)
        sideContainer.isVisible = true
        splitter.revalidate()
        splitter.repaint()
    }

    private fun closeDockedTask() {
        clearDockedTask()
        sideContainer.removeAll()
        sideContainer.isVisible = false
        splitter.revalidate()
        splitter.repaint()
    }

    private fun clearDockedTask() {
        dockedTaskView?.let { com.intellij.openapi.util.Disposer.dispose(it) }
        dockedTaskView = null
    }

    val component: JComponent get() = splitter
    val preferredFocusedComponent: JComponent get() = view?.preferredFocusableComponent ?: thread?.focusTarget ?: content

    init {
        applySplitterOrder()
        val relayout = {
            content.revalidate()
            content.repaint()
        }
        TerminalFontSettingsService.getInstance().addListener(object : TerminalFontSettingsListener {
            override fun fontSettingsChanged() = relayout()
        }, this)
        TerminalFontSizeProviderImpl.getInstance().addListener(this, object : TerminalFontSizeProvider.Listener {
            override fun fontChanged(showZoomIndicator: Boolean) = relayout()
        })
        val blocker = if (checkFirst) restoreBlocker() else null
        if (blocker != null) content.add(blocker) else attach()
    }

    /** Moves the replies panel to the opposite side of the terminal and persists the choice. */
    fun flipRepliesSide() {
        repliesSide = repliesSide.opposite()
        RepliesSide.current = repliesSide
        splitter.proportion = (1f - splitter.proportion).coerceIn(0.15f, 0.85f)
        applySplitterOrder()
    }

    private fun applySplitterOrder() {
        splitter.firstComponent = null
        splitter.secondComponent = null
        if (repliesSide == RepliesSide.LEFT) {
            splitter.firstComponent = sideContainer
            splitter.secondComponent = content
        } else {
            splitter.firstComponent = content
            splitter.secondComponent = sideContainer
        }
        splitter.revalidate()
        splitter.repaint()
    }

    private companion object {
        const val REPLIES_SPLIT_KEY = "dev.myair.sessionReplies.split"

        /** Esc and Ctrl+C. */
        val INTERRUPT_KEYS = setOf("\u001b", "\u0003")
    }

    private fun attach() = SessionTerminals.getInstance().attach(file, this, project)

    /** Called by [SessionTerminals] with this pane's view of the process. */
    fun show(view: TerminalView) {
        if (disposed) return
        this.view = view
        thread = null
        replace(CenteredTerminal(view.component, { EditorGrid(view) }) { MyAirSettings.getInstance().terminalColumns })
        refocus()
    }

    /** Called by [SessionTerminals] with the session's thread, which one pane at a time holds. */
    fun show(thread: SessionView) {
        if (disposed) return
        view = null
        this.thread = thread
        replace(thread)
        thread.open()
        refocus()
    }

    /** Called by [SessionTerminals] while the session's process gives way to another one. A thread stays: it says so itself. */
    fun showStarting() {
        if (disposed || thread != null && file.look == SessionLook.VIEW) return
        showNotice(notice("Starting Claude..."))
    }

    /** Called by [SessionTerminals] when it did not start the session because [live] runs it. */
    fun showRunsElsewhere(live: LiveSession) {
        if (!disposed) showNotice(runningElsewhere(live))
    }

    /** Called by [SessionTerminals] when another pane took the process, as a second split of this one does. */
    fun showElsewhere() {
        if (!disposed) showNotice(notice("This session shows in another tab.", listOf("Show Here" to ::attach)))
    }

    /** Called by [SessionTerminals] when starting the process fails asynchronously. */
    fun showError(message: String) {
        if (disposed) return
        val terminal = if (file.look == SessionLook.VIEW) "Open in Terminal" to { SessionTerminals.getInstance().choose(file, SessionLook.TERMINAL); attach() } else null
        showNotice(notice(message, listOfNotNull("Try Again" to ::attach, terminal)))
    }

    /** Gives the focus back that what stood here before had. */
    private fun refocus() {
        if (focused) IdeFocusManager.getInstance(project).requestFocus(preferredFocusedComponent, true)
        focused = false
    }

    private fun showNotice(notice: JComponent) {
        view = null
        thread = null
        replace(notice)
    }

    private fun replace(component: JComponent) {
        // Kept over a notice that has nothing to focus, such as that claude starts.
        focused = focused || UIUtil.isFocusAncestor(content)
        content.removeAll()
        content.add(component)
        content.revalidate()
        content.repaint()
    }

    /** True once this pane shows the `claude` process: its terminal, or its thread with the process taking messages. */
    val isReady: Boolean get() = view != null || thread != null && !followsJob && SessionTerminals.getInstance().let { it.runs(file) && !it.starting(file) }

    /** Whether the pane shows the session's thread instead of a terminal. */
    val showsThread: Boolean get() = thread != null

    /** Whether the pane shows a session a background job runs, which takes messages in the terminal only. */
    val followsJob: Boolean get() = thread?.follows == true

    /** As [SessionView.listMessages], when a thread shows. */
    fun listMessages() {
        thread?.listMessages()
    }

    /** Whether the session waits for the user to trust its folder before it starts. */
    val waitsForTrust: Boolean get() = SessionTerminals.getInstance().waitsForTrust(file)

    /** Types [text] into `claude`'s prompt or the thread's message field, unsent; false while the pane shows neither, as while it follows a background job. */
    fun type(text: String): Boolean {
        if (followsJob) return false
        thread?.let { it.insert(text); return true }
        val view = view ?: return false
        view.sendText(text)
        return true
    }

    /**
     * Puts [text] below what is in the message field, unsent; false while there is none to put it in. The terminal has one
     * only while claude shows its prompt, never in a question or a permission. As with [send], a long text goes there as the
     * name of a file; pasted, so that no digit in it picks an option should a question come up just now.
     */
    fun append(text: String): Boolean {
        // Its message field is hidden while the job runs.
        if (followsJob) return false
        thread?.let { it.append(text); return true }
        val view = view ?: return false
        if (screenLines()?.let(::terminalMode) == null) return false
        val message = messageToType(text) { PromptFiles.write(Homes.myAir.resolve("messages"), it) }
        return view.createSendTextBuilder().requireBracketedPasteMode().useBracketedPasteMode().trySend(" $message")
    }

    /**
     * Puts [piece], unsent, into the thread's message field, or pastes it into `claude`'s prompt; false while there is none.
     * In a terminal the prompt is there when the line with the permission mode is ([terminalMode]): a permission, a question,
     * a menu or claude's start shows none. Should one come up in between, a paste picks no option by itself, unlike typed text
     * with a digit: at a permission claude opens its prompt for it, in a question it becomes an own answer, not yet given.
     */
    fun place(piece: String): Boolean {
        // Its message field is hidden while the job runs.
        if (followsJob) return false
        thread?.let { it.place(piece); return true }
        val view = view ?: return false
        if (screenLines()?.let(::terminalMode) == null) return false
        // What stands in the prompt is not known, so it is kept apart on both sides.
        return view.createSendTextBuilder().requireBracketedPasteMode().useBracketedPasteMode().trySend(" $piece ")
    }

    /**
     * Sends raw terminal key/escape sequence [raw] (e.g. Enter, Esc, arrows, Ctrl+C); false without a view. A thread knows
     * only Esc and Ctrl+C, which end the running turn, and refuses the others.
     */
    fun sendKeys(raw: String): Boolean {
        val thread = thread ?: return type(raw)
        return raw in INTERRUPT_KEYS && thread.interrupt()
    }

    /**
     * Reads up to [maxLines] trailing non-empty lines from the currently visible Ghostty terminal editor buffer,
     * for remote TUI / `NEEDS_INPUT` prompt previews; null when no view or visible terminal editor is attached. A thread
     * gives the end of its last turn and what claude waits for.
     */
    fun screenLines(maxLines: Int = 40): List<String>? {
        thread?.let { return it.screenLines(maxLines) }
        val v = view ?: return null
        val editor = UIUtil.findComponentsOfType(v.component, EditorComponentImpl::class.java)
            .map { it.editor }
            .firstOrNull { it.component.isVisible }
            ?: return null
        val rawLines = editor.document.text.lines()
        val lastNonBlank = rawLines.indexOfLast { it.isNotBlank() }
        if (lastNonBlank < 0) return emptyList()
        val from = (lastNonBlank - maxLines + 1).coerceAtLeast(0)
        return rawLines.subList(from, lastNonBlank + 1).map { it.trimEnd() }
    }

    /**
     * Sends [text] to the process as a message and submits it; false when the pane shows no process. The terminal hands
     * `claude` a long paste in pieces, and it takes only the first as the paste and the rest, Enter included, as typed
     * text, leaving the message cut and unsent; so a text of several lines or a long one goes into a file of
     * `~/.my-air/messages` ([PromptFiles], kept while this IDE runs) and the message sent names it.
     *
     * A view just bound to a running process, as a plan's tab taking over its new manager has, does not know yet that
     * `claude` marks pastes; sent without the marks, the Enter would end up as a line break in an unsent prompt. So the
     * message waits until the view knows.
     *
     * A session shown as its thread takes the text as it is, once claude runs if it does not yet ([SessionTerminals.send]).
     */
    fun send(text: String): Boolean {
        if (file.look == SessionLook.VIEW) return SessionTerminals.getInstance().send(file, text)
        val view = view ?: return false
        val message = messageToType(text) { PromptFiles.write(Homes.myAir.resolve("messages"), it) }
        fun sent() = view.createSendTextBuilder().requireBracketedPasteMode().useBracketedPasteMode().shouldExecute().trySend(message)
        if (!sent()) view.coroutineScope.launch(Dispatchers.EDT) {
            withTimeoutOrNull(PASTE_MODE_LIMIT) { while (!sent()) delay(50.milliseconds) }
                ?: thisLogger().error("A message was not sent to session ${file.sessionId}: its terminal takes no pastes for $PASTE_MODE_LIMIT")
        }
        return true
    }

    /** What a restored tab shows instead of starting: its profile or directory is gone, or its session already runs elsewhere. */
    private fun restoreBlocker(): JComponent? {
        if (file.profile !in ProfileStore.getInstance().all()) return notice("Profile ${file.profile.name} is gone")
        if (!file.cwd.isDirectory()) {
            return notice(
                "Session directory no longer exists:\n${file.cwd}",
                listOf("Open in Another Directory..." to ::openInAnotherDirectory),
            )
        }
        val live = LiveSessionRegistry(file.profile.dir.resolve("sessions")).read()[file.sessionId]
        // A background job's tab attaches to it ([SessionTerminals.start]).
        return if (live == null || live.job != null) null else runningElsewhere(live)
    }

    private fun runningElsewhere(live: LiveSession): JComponent {
        val running = RunningElsewhere(file.title, live, file.cwd)
        val switch = running.host?.let { "Switch to Window" to { SessionHosts.bringToFront(it) } }
        return notice(running.message, listOfNotNull(switch, "Open Anyway" to ::openAnyway))
    }

    /** The session view's session runs with another model ([SessionTerminals.viewModel]). */
    fun modelChanged() = onModelChanged()

    private fun openInAnotherDirectory() {
        val dir = chooseSessionDirectory(project, preferred = file.project, fallback = file.cwd) ?: return
        file.cwd = dir
        onCwdChanged(dir)
        val blocker = restoreBlocker()
        if (blocker != null) replace(blocker) else start()
    }

    private fun openAnyway() {
        file.openAnyway = true
        start()
    }

    private fun start() {
        content.removeAll()
        content.revalidate()
        content.repaint()
        attach()
        IdeFocusManager.getInstance(project).requestFocus(preferredFocusedComponent, true)
    }

    private fun notice(message: String, buttons: List<Pair<String, () -> Unit>> = emptyList()) = JPanel(GridBagLayout()).apply {
        add(panel {
            row { text(StringUtil.escapeXmlEntities(message).replace("\n", "<br>")) }
            if (buttons.isNotEmpty()) row { for ((label, action) in buttons) button(label) { action() } }
        })
    }

    override fun dispose() {
        disposed = true
        SessionTerminals.getInstance().release(file, this)
    }
}
