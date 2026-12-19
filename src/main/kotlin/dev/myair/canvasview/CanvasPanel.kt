package dev.myair.canvasview

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.jcef.JBCefApp
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import dev.myair.actions.Git
import dev.myair.actions.showBaseDiff
import dev.myair.canvas.CanvasService
import dev.myair.canvas.SourceAnchor
import dev.myair.canvas.SourceSide
import dev.myair.canvas.TraceSessionLookup
import dev.myair.canvas.editInFrame
import dev.myair.canvas.extractCanvasSources
import dev.myair.canvas.extractCanvasTraces
import dev.myair.canvas.moveInFrame
import dev.myair.canvas.resolveCanvasSources
import dev.myair.canvas.resolveCanvasTraces
import dev.myair.canvas.setState
import dev.myair.canvas.snippetsOf
import dev.myair.canvas.traceSnippetsOf
import dev.myair.editor.ClaudeSessionOpener
import dev.myair.service.ClaudeSessionsService
import dev.myair.store.Canvas
import dev.myair.store.Frame
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import javax.swing.JPanel

/** The frame id the page is given while the canvas has no frame. */
internal const val EMPTY_FRAME_ID = "none"

// Pushed while the canvas has no frame: the page itself starts with the spike's sample, meant for a plain browser.
private const val EMPTY_DOCUMENT =
    "root = Stack([TextContent(\"Nothing is shown on this canvas yet. Ask its manager in the terminal for a result.\", \"small\")])"

/**
 * The left side of a canvas tab: a toolbar (the frame's title, the problems the page reported, `n / m` with Previous and
 * Next Frame, Copy OpenUI Source) above the canvas page ([CanvasBrowser]), or, where JCEF is not supported, above the
 * frame's OpenUI source. [show] selects the newest frame when a new one arrives and keeps the user's choice otherwise
 * ([selectedFrame]); a frame is pushed to the page only when its id, text or the theme changed, as the page keeps its
 * form state itself and reports it back ([CanvasMessage.State], stored in the frame). Clicks run here: [send] submits a
 * message to the manager's terminal (false while it cannot), and files open only under [roots] ([canvasFileTarget]).
 */
class CanvasPanel(
    private val project: Project,
    private val folderId: String,
    parent: Disposable,
    private val send: (String) -> Boolean,
    private val roots: () -> List<Path>,
) : JPanel(BorderLayout()) {
    private val title = JBLabel()
    private val counter = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val problems = JBLabel().apply { isVisible = false }
    private val source = JBTextArea().apply { isEditable = false; font = JBUI.Fonts.create("Monospaced", font.size) }

    private var canvas: Canvas? = null

    private data class Pushed(val id: String, val text: String, val dark: Boolean, val readOnly: Boolean)
    private var selection: String? = null
    private var newest: String? = null
    /** The id, text, theme and read-only flag last pushed to the page. */
    private var pushed: Pushed? = null
    /** Monotonic counter so a slow off-EDT CodePeek load never overwrites a newer frame. */
    private val pushGeneration = AtomicLong(0)
    /** Whether the board is read-only: the page is told, and edit/move messages are ignored. */
    var readOnly = false
        set(value) {
            if (field == value) return
            field = value
            pushed = null
            display()
        }

    private val parsed = HashMap<String, CanvasMessage.Parsed>()
    private val rendered = HashMap<String, List<CanvasError>>()
    /** The page's script errors since the last push. */
    private val scriptErrors = ArrayList<String>()
    // After the state it reports into; it calls back only later, on the EDT.
    private val browser: CanvasBrowser? = if (JBCefApp.isSupported()) CanvasBrowser(parent, ::received) else null

    private val previous = frameAction("Previous Frame", AllIcons.Actions.Back, { index() > 0 }) { step(-1) }
    private val next = frameAction("Next Frame", AllIcons.Actions.Forward, { index().let { it >= 0 && it < frames().size - 1 } }) { step(1) }
    private val copy = frameAction("Copy OpenUI Source", AllIcons.Actions.Copy, { selected() != null }) {
        selected()?.let { CopyPasteManager.getInstance().setContents(StringSelection(it.openui)) }
    }
    private val toolbar: ActionToolbar = ActionManager.getInstance()
        .createActionToolbar("MyAirCanvas", DefaultActionGroup(previous, next, Separator.create(), copy), true)

    init {
        browser?.let { CanvasRenderers.getInstance().register(it, folderId, parent) }
        toolbar.targetComponent = this
        val east = JPanel(HorizontalLayout(JBUI.scale(8))).apply {
            isOpaque = false
            add(problems)
            add(counter)
            add(toolbar.component)
        }
        val bar = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(0, 8, 0, 0))
            add(title, BorderLayout.CENTER)
            add(east, BorderLayout.EAST)
        }
        add(bar, BorderLayout.NORTH)
        add(browser?.component ?: withoutBrowser(), BorderLayout.CENTER)
    }

    private fun withoutBrowser() = JPanel(BorderLayout()).apply {
        add(JBLabel("This IDE cannot show web pages (JCEF is not supported), so the canvas shows each frame's OpenUI source. The terminal works as usual.")
            .apply { border = JBUI.Borders.empty(8) }, BorderLayout.NORTH)
        add(JBScrollPane(source), BorderLayout.CENTER)
    }

    /** Shows [result], the canvas as read now; one that cannot be read says so in the toolbar and leaves the frame shown. */
    fun show(result: Result<Canvas>) {
        val now = result.getOrElse {
            title.text = "Cannot read the canvas: ${it.message ?: it}"
            title.toolTipText = title.text
            title.foreground = NamedColorUtil.getErrorForeground()
            return
        }
        canvas = now
        selection = selectedFrame(selection, newest, now)
        newest = now.newest?.id
        display()
    }

    private fun frames(): List<Frame> = canvas?.frames.orEmpty()

    private fun index() = frames().indexOfFirst { it.id == selection }

    private fun selected(): Frame? = frames().getOrNull(index())

    private fun step(by: Int) {
        selection = frames()[index() + by].id
        display()
    }

    private fun display() {
        val frame = selected()
        title.text = frame?.let { it.title ?: it.id } ?: "No frames yet"
        title.toolTipText = frame?.let { "Frame ${it.id}" + (it.author?.let { a -> ", shown by session $a" } ?: "") + ", ${it.created}" }
        title.foreground = UIUtil.getLabelForeground()
        counter.text = if (frame == null) "" else "${index() + 1} / ${frames().size}"
        if (browser != null) {
            val id = frame?.id ?: EMPTY_FRAME_ID
            val text = frame?.openui ?: EMPTY_DOCUMENT
            val key = Pushed(id, text, CanvasBrowser.dark(), readOnly)
            if (key != pushed) {
                pushed = key
                scriptErrors.clear()
                val gen = pushGeneration.incrementAndGet()
                val hasPeeks = extractCanvasSources(text).any { it.kind == SourceAnchor.Kind.PEEK }
                val hasTraces = extractCanvasTraces(text).isNotEmpty()
                if (!hasPeeks && !hasTraces) {
                    browser.show(CanvasFrame(id, text, key.dark, frame?.state, readOnly))
                } else {
                    val currentRoots = roots()
                    val expectedHashes = frame?.sourceHashes.orEmpty()
                    val frameState = frame?.state
                    val sessionMap = if (hasTraces) {
                        ClaudeSessionsService.getInstance().listed.associate { it.id to TraceSessionLookup(it.id, it.title, it.transcript) }
                    } else emptyMap()
                    ApplicationManager.getApplication().executeOnPooledThread {
                        val snippets = if (hasPeeks) {
                            snippetsOf(resolveCanvasSources(text, currentRoots, expectedHashes, ::readGitBaseFile)).takeIf { it.isNotEmpty() }
                        } else null
                        val traces = if (hasTraces) {
                            traceSnippetsOf(resolveCanvasTraces(text) { sid ->
                                sessionMap[sid] ?: sessionMap.values.singleOrNull { it.id.startsWith(sid) }
                            }).takeIf { it.isNotEmpty() }
                        } else null
                        ApplicationManager.getApplication().invokeLater({
                            if (pushGeneration.get() == gen) {
                                browser.show(CanvasFrame(id, text, key.dark, frameState, readOnly, snippets, traces))
                            }
                        }, project.disposed)
                    }
                }
            }
        } else if (source.text != frame?.openui.orEmpty()) {
            source.text = frame?.openui.orEmpty()
            source.caretPosition = 0
        }
        showProblems()
        toolbar.updateActionsAsync()
    }

    private fun showProblems() {
        val id = pushed?.id
        val found = id?.let { canvasProblems(parsed[it], rendered[it].orEmpty(), scriptErrors) }
        problems.isVisible = found != null
        if (found == null) return
        problems.text = found.summary
        problems.icon = if (found.summary.contains("error")) AllIcons.General.Error else AllIcons.General.Warning
        problems.toolTipText = "<html>" + found.lines.joinToString("<br>") { StringUtil.escapeXmlEntities(it) } + "</html>"
    }

    private fun received(message: CanvasMessage) {
        when (message) {
            is CanvasMessage.Ready, is CanvasMessage.Validated -> {}
            is CanvasMessage.Parsed -> parsed[message.frame] = message
            is CanvasMessage.Errors -> rendered[message.frame] = message.errors
            is CanvasMessage.ScriptError -> scriptErrors += message.message
            is CanvasMessage.State -> storeState(message)
            is CanvasMessage.Action -> act(message)
            is CanvasMessage.Move -> move(message)
            is CanvasMessage.Edit -> editBoard(message)
        }
        showProblems()
    }

    /** Keeps a frame's form state in `canvas.json` (the page debounces it), so a restored tab gets it back. */
    private fun storeState(message: CanvasMessage.State) {
        if (frames().none { it.id == message.frame }) return
        try {
            CanvasService.getInstance().update(folderId) { c -> if (c.frames.any { it.id == message.frame }) setState(c, message.frame, message.state) else c }
        } catch (e: Exception) {
            // A canvas.json broken since the last read: the next read shows it as a failure.
            thisLogger().warn("Cannot store the state of frame ${message.frame} of canvas $folderId", e)
        }
    }

    /** Writes where the user dragged a board element into its frame's document, so the agent and a reload see it. */
    private fun move(message: CanvasMessage.Move) {
        if (readOnly) return
        if (frames().none { it.id == message.frame }) return
        try {
            CanvasService.getInstance().update(folderId) { c ->
                if (c.frames.any { it.id == message.frame }) moveInFrame(c, message.frame, message.element, message.x, message.y, message.w, message.h) else c
            }
        } catch (e: IllegalArgumentException) {
            notify("The move of ${message.element} was not saved: ${e.message}")
        } catch (e: Exception) {
            thisLogger().warn("Cannot store the move of ${message.element} in frame ${message.frame} of canvas $folderId", e)
        }
    }

    /** Writes what the user changed on a board (added, connected, removed, retitled) into the frame's document. */
    private fun editBoard(message: CanvasMessage.Edit) {
        if (readOnly) return
        if (frames().none { it.id == message.frame }) return
        try {
            CanvasService.getInstance().update(folderId) { c ->
                if (c.frames.any { it.id == message.frame }) editInFrame(c, message.frame, message.edit) else c
            }
        } catch (e: IllegalArgumentException) {
            notify("The change on the board was not saved: ${e.message}")
        } catch (e: Exception) {
            thisLogger().warn("Cannot store a board change in frame ${message.frame} of canvas $folderId", e)
        }
    }

    private fun act(action: CanvasMessage.Action) {
        val author = frames().firstOrNull { it.id == action.frame }?.author
        when (val command = commandOf(action, folderId, author)) {
            is CanvasCommand.Send ->
                if (!send(command.text)) notify("The click was not sent: the canvas's manager is not running in this tab. Start it, then click again.")
            is CanvasCommand.Browse -> BrowserUtil.browse(command.url)
            is CanvasCommand.OpenFile -> openFile(command)
            is CanvasCommand.Copy -> CopyPasteManager.getInstance().setContents(StringSelection(command.text))
            is CanvasCommand.OpenSession -> openSession(command.session)
            is CanvasCommand.Unknown -> notify("The canvas asked for the action '${command.type}', which My Air does not run.")
        }
    }

    private fun openSession(sessionId: String) {
        val listed = ClaudeSessionsService.getInstance().listed
        val session = listed.firstOrNull { it.id == sessionId } ?: listed.singleOrNull { it.id.startsWith(sessionId) }
        if (session == null) notify("Session '$sessionId' was not found in My Air.")
        else ClaudeSessionOpener.open(project, session)
    }

    private fun openFile(command: CanvasCommand.OpenFile) {
        val roots = roots()
        if (roots.isEmpty()) return notify("The canvas has no directory to open files in, so it cannot open ${command.path}.")
        val target = canvasFileTarget(command.path, roots)
            ?: return notify("The canvas opens files only under ${roots.joinToString(" or ")}, not ${command.path}.")
        ApplicationManager.getApplication().executeOnPooledThread {
            when (command.side) {
                SourceSide.DIFF -> openDiffTarget(target, command)
                SourceSide.BASE -> openBaseTarget(target, roots, command)
                SourceSide.HEAD -> openHeadTarget(target, command)
            }
        }
    }

    /** Opens [target] in the branch diff against its base; falls back to opening the file at [command.line] when unchanged. */
    private fun openDiffTarget(target: Path, command: CanvasCommand.OpenFile) {
        val state = runCatching { Git.state(target.parent) }.getOrNull()
        val changes = state?.changes
        if (state != null && changes != null) {
            val rel = runCatching { state.root.relativize(target).toString().replace('\\', '/') }.getOrNull()
            val idx = rel?.let { r -> changes.indexOfFirst { it.path == r } } ?: -1
            if (idx >= 0) {
                ApplicationManager.getApplication().invokeLater({ showBaseDiff(project, state, idx) }, project.disposed)
                return
            }
        }
        openHeadTarget(target, command)
    }

    /** Opens the merge-base version of [target] in a read-only editor tab at [command.line]. */
    private fun openBaseTarget(target: Path, roots: List<Path>, command: CanvasCommand.OpenFile) {
        val root = roots.map { it.toAbsolutePath().normalize() }.firstOrNull { target.startsWith(it) }
        val rel = root?.let { it.relativize(target).toString().replace('\\', '/') }
        val bytes = if (root != null && rel != null) readGitBaseFile(root, rel) else null
        if (bytes == null) {
            ApplicationManager.getApplication().invokeLater({ notify("The canvas asked for the base version of ${command.path}, which was not found in git.") }, project.disposed)
            return
        }
        val text = bytes.toString(Charsets.UTF_8)
        ApplicationManager.getApplication().invokeLater({
            val fileType = FileTypeManager.getInstance().getFileTypeByFileName(target.fileName.toString())
            val vf = LightVirtualFile("${target.fileName} (base)", fileType, text).apply { isWritable = false }
            navigateAndSelect(vf, command.line, command.endLine, null)
        }, project.disposed)
    }

    /** Opens [target] from disk, resolving an optional PSI [command.symbol] and highlighting [command.line]..[command.endLine]. */
    private fun openHeadTarget(target: Path, command: CanvasCommand.OpenFile) {
        val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(target)?.takeUnless { it.isDirectory }
        if (file == null) {
            ApplicationManager.getApplication().invokeLater({ notify("The canvas asked to open $target, which is not a file.") }, project.disposed)
            return
        }
        val symbolOffset = command.symbol?.let { sym -> findPsiSymbolOffset(file, sym) }
        ApplicationManager.getApplication().invokeLater({
            navigateAndSelect(file, command.line, command.endLine, symbolOffset)
        }, project.disposed)
    }

    /** Navigates to [file] at [symbolOffset] (or 1-based [line]) and highlights [line]..[endLine] when a range is given. */
    private fun navigateAndSelect(file: VirtualFile, line: Int?, endLine: Int?, symbolOffset: Int?) {
        val descriptor = when {
            symbolOffset != null -> OpenFileDescriptor(project, file, symbolOffset)
            line != null -> OpenFileDescriptor(project, file, line - 1, 0)
            else -> OpenFileDescriptor(project, file)
        }
        val editor = FileEditorManager.getInstance(project).openTextEditor(descriptor, true)
        if (editor == null) {
            descriptor.navigate(true)
            return
        }
        if (symbolOffset == null && line != null && endLine != null && endLine > line) {
            val doc = editor.document
            val startLineIdx = (line - 1).coerceIn(0, maxOf(0, doc.lineCount - 1))
            val endLineIdx = (endLine - 1).coerceIn(startLineIdx, maxOf(0, doc.lineCount - 1))
            val startOffset = doc.getLineStartOffset(startLineIdx)
            val endOffset = doc.getLineEndOffset(endLineIdx)
            editor.caretModel.moveToOffset(startOffset)
            editor.selectionModel.setSelection(startOffset, endOffset)
            editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
        } else {
            val textEditor = FileEditorManager.getInstance(project).getSelectedEditor(file) as? TextEditor
            textEditor?.editor?.scrollingModel?.scrollToCaret(ScrollType.CENTER)
        }
    }

    /** Resolves a PSI named element matching [symbol] (exact name, or `Owner.member`) inside [file]; call off the EDT. */
    private fun findPsiSymbolOffset(file: VirtualFile, symbol: String): Int? = runCatching {
        ReadAction.compute<Int?, Throwable> {
            val psiFile = PsiManager.getInstance(project).findFile(file) ?: return@compute null
            val elements = PsiTreeUtil.findChildrenOfType(psiFile, PsiNamedElement::class.java)
            val parts = symbol.split('.').filter { it.isNotEmpty() }
            val targetName = parts.lastOrNull() ?: return@compute null
            val ownerName = if (parts.size >= 2) parts[parts.size - 2] else null
            val exact = elements.firstOrNull { el ->
                if (el.name != targetName) return@firstOrNull false
                if (ownerName == null) return@firstOrNull true
                generateSequence(el.parent) { it.parent }.filterIsInstance<PsiNamedElement>().any { it.name == ownerName }
            }
            (exact ?: elements.firstOrNull { it.name == targetName })?.textOffset
        }
    }.getOrNull()

    private fun readGitBaseFile(root: Path, relativePath: String): ByteArray? = runCatching {
        val state = Git.state(root) ?: return null
        val mergeBase = state.mergeBase ?: return null
        val rel = state.root.relativize(root.resolve(relativePath).normalize()).toString().replace('\\', '/')
        Git.show(state.root, mergeBase, rel)
    }.getOrNull()

    private fun notify(text: String) =
        NotificationGroupManager.getInstance().getNotificationGroup("My Air").createNotification(text, NotificationType.WARNING).notify(project)

    private fun frameAction(text: String, icon: javax.swing.Icon, enabled: () -> Boolean, run: () -> Unit) = object : DumbAwareAction(text, null, icon) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = enabled()
        }

        override fun actionPerformed(e: AnActionEvent) = run()
    }
}
