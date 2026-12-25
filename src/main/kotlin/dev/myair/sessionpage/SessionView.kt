package dev.myair.sessionpage

import com.google.gson.JsonObject
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.chains.SimpleDiffRequestChain
import com.intellij.diff.editor.ChainDiffVirtualFile
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.ide.BrowserUtil
import com.intellij.ide.IdeEventQueue
import com.intellij.ide.ui.LafManagerListener
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CompositeShortcutSet
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.editor.ex.EditorSettingsExternalizable
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.fileEditor.impl.FileEditorOpenOptions
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.EditorNotificationPanel
import com.intellij.util.IJSwingUtilities
import com.intellij.util.ui.JBUI
import dev.myair.MyAirSettings
import dev.myair.remarks.RemarkedSession
import dev.myair.remarks.RemarksBar
import dev.myair.sessioninput.JobCard
import dev.myair.sessioninput.JobState
import dev.myair.sessioninput.SessionAppearance
import dev.myair.sessioninput.SessionAppearanceListener
import dev.myair.sessioninput.SessionDrafts
import dev.myair.sessioninput.SessionInput
import dev.myair.sessioninput.SessionLooks
import dev.myair.sessioninput.TrustCard
import dev.myair.sessioninput.accountLimits
import dev.myair.sessioninput.copyOut
import dev.myair.sessioninput.showAppearancePopup
import dev.myair.sessioninput.trustQuestion
import dev.myair.sessionview.NoImage
import dev.myair.sessionview.PermissionRequest
import dev.myair.sessionview.ProcessEnd
import dev.myair.sessionview.SessionCapabilities
import dev.myair.sessionview.SessionHost
import dev.myair.sessionview.SessionInfo
import dev.myair.sessionview.ThreadChange
import dev.myair.sessionview.ToolImage
import dev.myair.sessionview.ToolItem
import dev.myair.sessionview.UserMessage
import dev.myair.sessionview.UnknownNews
import dev.myair.sessionview.turnVersions
import dev.myair.store.Homes
import dev.myair.store.Profile
import dev.myair.store.SessionSettingsStore
import java.awt.BorderLayout
import java.awt.Component
import java.awt.event.MouseWheelEvent
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Future
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities

/** What a [SessionView] needs of the tab that shows it. */
interface SessionViewTab {
    /** The project whose window opens files and diffs. */
    val project: Project

    /** The session's directory, which the paths in its answers are relative to. */
    val dir: Path

    /** The files holding the session's transcript. Looks for them on the disk, so never on the EDT. */
    fun transcripts(): List<Path>

    /** Whose limits the message field shows. */
    val profile: Profile
    fun startAgain()

    /** The user trusts the folder [SessionView.askTrust] named. */
    fun trust()
    fun openInTerminal()

    /** The user wants the background job [SessionView.follow] shows to end, so that the session goes on here. */
    fun stopJob()

    /** [SessionView.model] is another. EDT. */
    fun modelChanged()

    /** `/clear` went on in session [id]. Called from the host's thread. */
    fun sessionChanged(id: String)

    /** The session's transcript, null when claude has not written one. Reads directories, so not for the EDT. */
    fun transcript(): Path?

    /** Opens a new session that begins at [point] of this one. EDT. */
    fun startFrom(point: NewSessionPoint)
}

/**
 * A session shown as its thread: the page, below it the message field, above it what went wrong. It outlives
 * the process ([attach] gives it the next one) and the tab, so what a session shows and what is being written move with it.
 * The page exists between [open] and [rest]. [SessionHost.Listener]'s calls come from any thread, the others from the EDT.
 */
class SessionView(private val tab: SessionViewTab, session: String) : JPanel(BorderLayout()), SessionHost.Listener, Disposable {
    @Volatile
    private var page: SessionPage? = null
    @Volatile
    private var host: SessionHost? = null
    @Volatile
    private var disposed = false

    private val top = JPanel(BorderLayout())
    // Some lines of the thread stay in sight beside a request, in a folder's tab where the divider goes down to the smallest size.
    private val middle = JPanel(BorderLayout()).apply { minimumSize = JBUI.size(0, 80) }

    private val input = SessionInput(tab.dir, session, SessionDrafts(Homes.myAir.resolve("drafts")), SessionSettingsStore.getInstance(), accountLimits(tab.profile), this, ::closeEnlarged, tab::modelChanged)

    private val points: PointActions = PointActions(tab, input, { page?.component ?: this }, { page?.show(it) }, ::notify, ::warnOfRewind, ::edt)

    /** Holds [input], or in its place the question whether to trust the folder or what the background job does. */
    private val bottom = JPanel(BorderLayout())

    private val remarked = RemarkedSession(tab.dir, session)

    /** The folder the session waits to be trusted. */
    @Volatile
    private var untrusted: Path? = null

    /** What the background job does that runs the session, null when none does. */
    @Volatile
    private var job: JobState? = null

    /** A diagram covers the page, and Escape closes it. */
    private var enlarged = false

    private val pageFocus = PageFocus<Component>()

    private val find = ThreadFind(this, pageFocus, { page }, this)

    private val outline = ThreadOutline(this, pageFocus) { page }

    /** The warning on top is the one about [MyAirSettings.appearanceProblem]. */
    private var lookWarned = false

    init {
        add(top, BorderLayout.NORTH)
        add(middle, BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply {
            add(RemarksBar({ tab.project }, remarked, this@SessionView) { openTurnDiff(it.turn, null, it.path) }, BorderLayout.NORTH)
            add(bottom, BorderLayout.CENTER)
        }, BorderLayout.SOUTH)
        bottom.add(input)
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(SessionAppearanceListener.TOPIC, SessionAppearanceListener(::restyle))
        // The IDE gives a new theme only to what a window holds, not to the field while a card stands in its place.
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(LafManagerListener.TOPIC, LafManagerListener {
            if (input.parent == null) IJSwingUtilities.updateComponentTreeUI(input)
        })
        resizeText()
    }

    private fun restyle() {
        input.refreshLooks()
        // The question of trust, when it stands in place of the field.
        bottom.components.forEach { (it as? TrustCard)?.refreshLooks(); (it as? JobCard)?.refreshLooks() }
        page?.restyle()
        if (lookWarned && MyAirSettings.getInstance().appearanceProblem == null) hideWarning()
    }

    /** What changes the size of an editor's or the terminal's text changes that of every session view here. */
    private fun resizeText() {
        fun on(vararg ids: String, run: () -> Unit) = object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) = run()
        }.registerCustomShortcutSet(CompositeShortcutSet(*ids.map { ActionManager.getInstance().getAction(it).shortcutSet }.toTypedArray()), this)
        on("EditorIncreaseFontSize", "EditorIncreaseFontSizeGlobal") { resize(1) }
        on("EditorDecreaseFontSize", "EditorDecreaseFontSizeGlobal") { resize(-1) }
        on("EditorResetFontSize", "EditorResetFontSizeGlobal") { change { it.copy(fontSize = null) } }
        // Ahead of the page and the field, which would take the wheel for a scroll.
        IdeEventQueue.getInstance().addDispatcher(IdeEventQueue.EventDispatcher { e ->
            if (e !is MouseWheelEvent || !e.isControlDown || !isShowing || !EditorSettingsExternalizable.getInstance().isWheelFontChangeEnabled) return@EventDispatcher false
            val under = SwingUtilities.getDeepestComponentAt(e.component, e.x, e.y) ?: return@EventDispatcher false
            if (!SwingUtilities.isDescendingFrom(under, this)) return@EventDispatcher false
            if (e.wheelRotation != 0) resize(-e.wheelRotation)
            true
        }, this)
    }

    private fun resize(step: Int) = change { it.resized(SessionLooks.fontSize, step, SessionLooks.ideFont.size) }

    private fun change(to: (SessionAppearance) -> SessionAppearance) {
        val settings = MyAirSettings.getInstance()
        // The defaults stand in for it; saving a change of them would lose what the user had.
        settings.appearanceProblem?.let {
            warn("The look of the session view cannot be read from the settings: $it", "Appearance..." to { showAppearancePopup(this) }, "Hide" to ::hideWarning)
            lookWarned = true
            return
        }
        settings.saveAppearance(to(settings.appearance))
    }

    val focusTarget: JComponent get() = input.focusTarget

    /** As [SessionInput.settingsKept]. */
    val settingsKept: Future<*> get() = input.settingsKept

    /** Opens the list of the user's messages over the thread, or closes it. */
    fun listMessages() = outline.ask()

    /** Puts [text] into the message field, for the user to finish and send. */
    fun insert(text: String) = input.insert(text)

    /** Puts [text] below what is in the message field, for the user to finish and send. */
    fun append(text: String) = input.append(text)

    /** As [SessionInput.place]. */
    fun place(piece: String) = input.place(piece)

    /** Puts [messages], which were not sent, back in front of what is being written. */
    fun putBack(messages: List<String>) = input.putBack(messages.map { UserMessage(it, emptyList()) })

    /** As [SessionInput.model]. */
    val model: String? get() = input.model

    val working: Boolean get() = host?.working == true

    /** Something would be lost if the process ended now: it works or waits for an answer, has messages to read or tasks that run. */
    val engaged: Boolean get() = working || asks || host?.let { it.queued.isNotEmpty() || it.runningTasks > 0 } == true

    /** Claude waits for a permission or an answer. */
    val asks: Boolean get() = host?.takeUnless { follows }?.requests?.isNotEmpty() == true

    /**
     * Takes [next] of [session], whose process has not started, in place of the host before, which has ended. [begun] is
     * false for one that shows the conversation of another session, which it begins with.
     */
    fun attach(next: SessionHost, session: String, begun: Boolean = true) {
        host = next
        points.attach(next, begun)
        top.removeAll()
        input.attach(next, session)
        remarked.moveTo(session)
        untrusted = null
        job = null
        putBelow(input)
        begin()
        revalidate()
    }

    /**
     * Takes [next] of [session], which a background job runs: the thread grows as the job writes it, and [state] stands in
     * place of the message field until the next [attach].
     */
    fun follow(next: SessionHost, session: String, state: JobState) {
        attach(next, session)
        points.follow()
        jobDoes(state)
    }

    /** What the job the view follows does now; the message field with what is being written in it waits underneath. */
    fun jobDoes(state: JobState) {
        if (job == state) return
        job = state
        putBelow(JobCard(state, tab::openInTerminal, tab::stopJob))
    }

    /** The job ended because somebody stopped it, so nothing goes on here by itself. */
    fun jobStopped() {
        job = null
        putBelow(input)
        input.failed("Claude is not running.")
        warn("The background job of this session was stopped.", "Start Again" to tab::startAgain, "Open in Terminal" to tab::openInTerminal)
    }

    /** A background job runs the session; the view only shows what it writes. */
    val follows: Boolean get() = job != null

    /** Asks whether to trust [folder] in place of the message field; the process starts only after [SessionViewTab.trust]. */
    fun askTrust(folder: Path) {
        untrusted = folder
        putBelow(TrustCard(folder, tab.dir, tab::trust, tab::openInTerminal))
    }

    private fun putBelow(component: JComponent) {
        bottom.removeAll()
        bottom.add(component)
        revalidate()
        repaint()
    }

    /** Shows the thread, once a tab has this view. */
    fun open() {
        if (page != null) return
        page = SessionPage(this, tab.dir, ::requested, ::crashed).also { middle.add(it.component) }
        revalidate()
    }

    /** Lets go of the page, which takes the memory of a browser, while the session is in the terminal. */
    fun rest() {
        val shown = page ?: return
        page = null
        enlarged = false
        find.told(false)
        outline.told(open = false, back = false)
        middle.removeAll()
        shown.close()
    }

    /** The process, started with the settings [flags], answers and takes messages. */
    fun started(capabilities: SessionCapabilities, flags: Map<String, String>) {
        input.started(capabilities, flags)
        points.started()
    }

    /** No process runs because of [problem]. */
    fun failed(problem: String) = edt {
        input.failed("Claude is not running.")
        warn(problem, "Start Again" to tab::startAgain, "Open in Terminal" to tab::openInTerminal)
    }

    /** Something of the conversation could not be read; the session goes on. What is only news of claude's is told to the log alone. */
    fun problem(text: String, cause: Throwable) {
        thisLogger().error(text, cause)
        if (cause is UnknownNews) return
        edt { warn("My Air could not read a part of this session: $text", "Open in Terminal" to tab::openInTerminal, "Hide" to ::hideWarning) }
    }

    /** Sends [text] as a message; false when no process takes it. */
    fun send(text: String): Boolean {
        val host = host?.takeUnless { follows } ?: return false
        return try {
            host.send(text)
            true
        } catch (e: IllegalStateException) {
            thisLogger().info("A message was not sent: ${e.message}")
            false
        }
    }

    /** Ends the running turn; false when there is none. */
    fun interrupt(): Boolean {
        val host = host?.takeIf { it.working && !follows } ?: return false
        host.process.interrupt().whenComplete { _, e -> if (e != null) edt { warn("Claude was not interrupted: ${e.message}", "Hide" to ::hideWarning) } }
        return true
    }

    fun screenLines(max: Int): List<String> = untrusted?.let { listOf(trustQuestion(it, tab.dir), "Answer it in the session's tab in the IDE.") } ?: host?.let { host ->
        val state = job?.let { listOf(it.title, it.meaning) }.orEmpty()
        screenText(host.turns, host.queued, host.requests, max - state.size) + state
    }.orEmpty()

    override fun changed(changes: List<ThreadChange>) {
        page?.post(changes)
        input.changed(changes)
        points.changed()
    }

    override fun requested(request: PermissionRequest) = input.requested(request)

    override fun requestWithdrawn(id: String) = input.requestWithdrawn(id)

    override fun info(info: SessionInfo) {
        input.info(info)
        remarked.moveTo(info.sessionId)
        points.begun()
        tab.sessionChanged(info.sessionId)
    }

    override fun modeChanged(mode: String) = input.modeChanged(mode)

    override fun limitsTold(line: JsonObject) = input.limitsTold(line)

    override fun ended(end: ProcessEnd) {
        input.ended(end)
        points.ended()
        if (!end.requested) warnEnded("Claude ended (exit code ${end.exitCode}). ${end.stderr.takeLast(MAX_STDERR)}".trim())
    }

    private fun warnEnded(problem: String) = edt { warn(problem, "Start Again" to tab::startAgain, "Open in Terminal" to tab::openInTerminal) }

    private fun warnOfRewind(problem: String) = warn(problem, "Hide" to ::hideWarning)

    private fun closeEnlarged(): Boolean {
        if (enlarged) page?.closeEnlarged()
        return enlarged
    }

    private fun warn(text: String, vararg actions: Pair<String, () -> Unit>) {
        lookWarned = false
        top.removeAll()
        top.add(EditorNotificationPanel(EditorNotificationPanel.Status.Error).apply {
            this.text = StringUtil.shortenTextWithEllipsis(text.replace(Regex("\\s+"), " "), MAX_WARNING, 0)
            toolTipText = StringUtil.escapeXmlEntities(text)
            for ((label, action) in actions) createActionLabel(label) { action() }
        })
        revalidate()
        repaint()
    }

    private fun hideWarning() {
        lookWarned = false
        top.removeAll()
        revalidate()
        repaint()
    }

    private fun begin() {
        val page = page ?: return
        host?.withTurns(page::begin)
        points.show()
    }

    private fun crashed(reason: String) {
        thisLogger().error("The page of a session died: $reason")
        rest()
        warn("The page showing this session stopped working, the session itself goes on: ${reason.lineSequence().first()}", "Show Again" to { hideWarning(); open() }, "Open in Terminal" to tab::openInTerminal)
    }

    private fun requested(request: PageRequest) {
        when (request) {
            PageRequest.Ready -> begin()
            is PageRequest.OpenUrl -> if (isWebUrl(request.url)) BrowserUtil.browse(request.url) else notify("Only http and https links open from a session, not ${request.url}")
            is PageRequest.OpenFile -> openFile(request)
            is PageRequest.OpenDiff -> openDiff(request)
            is PageRequest.OpenTurnDiff -> openTurnDiff(request.turn, request.path)
            is PageRequest.OpenImage -> openImage(request)
            is PageRequest.Copy -> copyOut(request.text)
            is PageRequest.Enlarged -> {
                enlarged = request.open
                if (request.open) page?.component?.requestFocusInWindow()
            }
            is PageRequest.Finding -> find.told(request.open)
            is PageRequest.Outlining -> outline.told(request.open, request.back)
            PageRequest.Jumped -> page?.repaint()
            PageRequest.Interrupt -> interrupt()
            is PageRequest.Rewind -> points.rewind(request.turn)
            is PageRequest.NewSession -> points.newSession(request.turn, request.x, request.y)
            is PageRequest.PromptMenu -> points.menu(request.turn, request.x, request.y)
            is PageRequest.ScriptError -> thisLogger().error("Error in the page of a session: ${request.message}")
            is PageRequest.Ended -> crashed(request.message)
        }
    }

    private fun openFile(request: PageRequest.OpenFile) {
        val project = tab.project
        val dir = tab.dir
        inBackground {
            val file = sessionFile(request.path, dir)?.let { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(it) }
            edt {
                if (project.isDisposed) return@edt
                if (file == null) notify("No file ${request.path} in $dir")
                else FileEditorManager.getInstance(project).openEditor(OpenFileDescriptor(project, file, ((request.line ?: 1) - 1).coerceAtLeast(0), 0), true)
            }
        }
    }

    private fun openDiff(request: PageRequest.OpenDiff) {
        val project = tab.project
        val tool = host?.turns?.firstOrNull { it.id == request.turn }?.items?.firstOrNull { it.id == request.item } as? ToolItem
        val patch = checkNotNull(tool?.patch) { "no edit ${request.item} in turn ${request.turn}" }
        val dir = tab.dir
        inBackground {
            val file = sessionFile(patch.file, dir)
            val texts = editTexts(patch, file?.let(::textOf))
            edt {
                if (project.isDisposed) return@edt
                val name = patch.file.substringAfterLast('/').substringAfterLast('\\')
                val type = FileTypeManager.getInstance().getFileTypeByFileName(name)
                val contents = DiffContentFactory.getInstance()
                val title = if (texts.whole) name else "$name (the edited parts)"
                val diff = SimpleDiffRequest(title, contents.create(project, texts.before, type), contents.create(project, texts.after, type), "Before the edit", "After the edit")
                FileEditorManagerEx.getInstanceEx(project)
                    .openFile(ChainDiffVirtualFile(SimpleDiffRequestChain(diff), title), null, FileEditorOpenOptions(requestFocus = true, reuseOpen = true, usePreviewTab = true))
            }
        }
    }

    /** The diff of [path], or of all files the turn changed, beginning with [first]. */
    private fun openTurnDiff(turn: String, path: String?, first: String? = null) {
        val project = tab.project
        val host = checkNotNull(host) { "no session to take changes from" }
        val turns = host.turns
        if (turns.none { it.id == turn }) return notify("The turn is not in this conversation any more.")
        val messages = host.messagesOf(turn)
        inBackground {
            val all = turnVersions(turns, turn, messages, tab.transcripts(), tab.profile.dir.resolve("file-history"))
            val asked = all.filter { path == null || it.file.path == path }
            check(asked.isNotEmpty()) { "turn $turn did not change $path" }
            edt {
                if (!project.isDisposed) FileEditorManagerEx.getInstanceEx(project)
                    .openFile(turnDiffFile(project, turn, asked, remarked, asked.indexOfFirst { it.file.path == first }.coerceAtLeast(0)), null, FileEditorOpenOptions(requestFocus = true, reuseOpen = true, usePreviewTab = true))
            }
        }
    }

    private fun openImage(request: PageRequest.OpenImage) {
        val project = tab.project
        val host = checkNotNull(host) { "no session to take an image from" }
        val turn = checkNotNull(host.turns.firstOrNull { it.id == request.turn }) { "no turn ${request.turn} to take an image from" }
        val tool = request.item?.let { id -> checkNotNull(turn.items.firstOrNull { it.id == id } as? ToolItem) { "no tool $id in turn ${turn.id}" } }
        val image = if (tool == null) turn.prompt?.images?.getOrNull(request.index) else ToolImage(tool.id, request.index, tool.images.size).takeIf { it.index in tool.images.indices }
        checkNotNull(image) { "no image $request" }
        inBackground {
            val opened = try {
                host.openImage(image, tab::transcripts)
            } catch (e: NoImage) {
                return@inBackground edt { notify(e.message!!) }
            }
            val name = if (tool == null) imageName(turn.prompt!!, request.index, opened.extension) else imageName(turn, tool, request.index, opened.extension)
            val file = SessionImageFile(name, image, opened)
            edt {
                if (!project.isDisposed) FileEditorManagerEx.getInstanceEx(project).openFile(file, null, FileEditorOpenOptions(requestFocus = true, reuseOpen = true))
            }
        }
    }

    /** Null for a file that is no UTF-8 text any more. */
    private fun textOf(file: Path): String? = try {
        Files.readString(file)
    } catch (_: CharacterCodingException) {
        null
    }

    private fun inBackground(work: () -> Unit) = ApplicationManager.getApplication().executeOnPooledThread {
        runCatching(work).onFailure {
            thisLogger().warn(it)
            edt { notify("Cannot open it: ${it.message}") }
        }
    }

    private fun notify(text: String) =
        NotificationGroupManager.getInstance().getNotificationGroup("My Air").createNotification(text, NotificationType.WARNING).notify(tab.project)

    private fun edt(run: () -> Unit) = ApplicationManager.getApplication().invokeLater({ if (!disposed) run() }, ModalityState.any())

    override fun dispose() {
        disposed = true
    }

    private companion object {
        const val MAX_STDERR = 1_000
        const val MAX_WARNING = 300
    }
}
