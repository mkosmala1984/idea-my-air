package dev.myair.sessionpage

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.chains.SimpleDiffRequestChain
import com.intellij.diff.editor.ChainDiffVirtualFile
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.ide.BrowserUtil
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.fileEditor.impl.FileEditorOpenOptions
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import dev.myair.sessionview.PermissionRequest
import dev.myair.sessionview.ProcessEnd
import dev.myair.sessionview.SessionHost
import dev.myair.sessionview.SessionInfo
import dev.myair.sessionview.ThreadChange
import dev.myair.sessionview.ToolItem
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.JPanel

/** What a [SessionView] needs of the tab that shows it. */
interface SessionViewTab {
    /** The project whose window opens files and diffs. */
    val project: Project

    /** The session's directory, which the paths in its answers are relative to. */
    val dir: Path
    fun startAgain()
    fun openInTerminal()

    /** `/clear` went on in session [id]. Called from the host's thread. */
    fun sessionChanged(id: String)
}

/**
 * A session shown as its thread: the page, below it the place of the prompt field, above it what went wrong. It outlives
 * the process ([attach] gives it the next one) and the tab, so what a session shows and what is being written move with it.
 * The page exists between [open] and [rest]. [SessionHost.Listener]'s calls come from any thread, the others from the EDT.
 */
class SessionView(private val tab: SessionViewTab) : JPanel(BorderLayout()), SessionHost.Listener, Disposable {
    @Volatile
    private var page: SessionPage? = null
    @Volatile
    private var host: SessionHost? = null
    @Volatile
    private var disposed = false

    private val requests = LinkedHashMap<String, PermissionRequest>()
    private val top = JPanel(BorderLayout())
    private val middle = JPanel(BorderLayout())

    /** The place of the prompt field, which is a component of its own; until it is here it says only what claude does. */
    private val prompt = JBLabel().apply { border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()), JBUI.Borders.empty(8, 12)) }

    init {
        add(top, BorderLayout.NORTH)
        add(middle, BorderLayout.CENTER)
        add(prompt, BorderLayout.SOUTH)
    }

    val focusTarget: JComponent get() = page?.component ?: this

    /** Why text cannot be put into the prompt for the user to finish. */
    val noPrompt = "The session view has no prompt field yet. Open the session in the terminal to write there."

    val working: Boolean get() = host?.working == true

    /** Claude waits for a permission or an answer. */
    val asks: Boolean get() = synchronized(requests) { requests.isNotEmpty() }

    /** Takes [next], whose process has not started, in place of the host before, which has ended. */
    fun attach(next: SessionHost) {
        host = next
        synchronized(requests) { requests.clear() }
        top.removeAll()
        say("Starting Claude...")
        begin()
        revalidate()
    }

    /** Shows the thread, once a tab has this view. */
    fun open() {
        if (page != null) return
        page = SessionPage(this, ::requested, ::crashed).also { middle.add(it.component) }
        revalidate()
    }

    /** Lets go of the page, which takes the memory of a browser, while the session is in the terminal. */
    fun rest() {
        val shown = page ?: return
        page = null
        middle.removeAll()
        shown.close()
    }

    /** The process answers and takes messages. */
    fun started() = edt { tell() }

    /** No process runs because of [problem]. */
    fun failed(problem: String) = edt {
        say("Claude is not running.")
        warn(problem, "Start Again" to tab::startAgain, "Open in Terminal" to tab::openInTerminal)
    }

    /** Something of the conversation could not be read; the session goes on. */
    fun problem(text: String, cause: Throwable) {
        thisLogger().error(text, cause)
        edt { warn("My Air could not read a part of this session: $text", "Open in Terminal" to tab::openInTerminal, "Hide" to ::hideWarning) }
    }

    /** Sends [text] as a message; false when no process takes it. */
    fun send(text: String): Boolean {
        val host = host ?: return false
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
        val host = host?.takeIf { it.working } ?: return false
        host.process.interrupt().whenComplete { _, e -> if (e != null) edt { warn("Claude was not interrupted: ${e.message}", "Hide" to ::hideWarning) } }
        return true
    }

    fun screenLines(max: Int): List<String> =
        host?.let { screenText(it.turns, it.queued, synchronized(requests) { requests.values.toList() }, max) }.orEmpty()

    override fun changed(changes: List<ThreadChange>) {
        page?.post(changes)
    }

    override fun requested(request: PermissionRequest) {
        synchronized(requests) { requests[request.id] = request }
        edt(::tell)
    }

    override fun requestWithdrawn(id: String) {
        synchronized(requests) { requests.remove(id) }
        edt(::tell)
    }

    override fun info(info: SessionInfo) = tab.sessionChanged(info.sessionId)

    override fun ended(end: ProcessEnd) {
        synchronized(requests) { requests.clear() }
        if (end.requested) edt { say("Claude is not running.") } else failed("Claude ended (exit code ${end.exitCode}). ${end.stderr.takeLast(MAX_STDERR)}".trim())
    }

    private fun tell() {
        val request = synchronized(requests) { requests.values.firstOrNull() }
        say(if (request == null) noPrompt else "${requestText(request)} - open the session in the terminal, where it asks again.")
    }

    private fun say(text: String) {
        prompt.text = StringUtil.escapeXmlEntities(text).replace("\n", " ").let { "<html>$it</html>" }
    }

    private fun warn(text: String, vararg actions: Pair<String, () -> Unit>) {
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
        top.removeAll()
        revalidate()
        repaint()
    }

    private fun begin() {
        val page = page ?: return
        host?.withTurns(page::begin)
    }

    private fun crashed(reason: String) {
        thisLogger().error("The page of a session died: $reason")
        rest()
        warn("The page showing this session stopped working ($reason).", "Show Again" to { hideWarning(); open() }, "Open in Terminal" to tab::openInTerminal)
    }

    private fun requested(request: PageRequest) {
        when (request) {
            PageRequest.Ready -> begin()
            is PageRequest.OpenUrl -> if (isWebUrl(request.url)) BrowserUtil.browse(request.url) else notify("Only http and https links open from a session, not ${request.url}")
            is PageRequest.OpenFile -> openFile(request)
            is PageRequest.OpenDiff -> openDiff(request)
            is PageRequest.Copy -> CopyPasteManager.getInstance().setContents(StringSelection(request.text))
            is PageRequest.ScriptError -> thisLogger().error("Error in the page of a session: ${request.message}")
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
