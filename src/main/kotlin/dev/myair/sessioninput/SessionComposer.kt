package dev.myair.sessioninput

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.SwingUndoUtil
import com.intellij.util.ui.UIUtil
import com.intellij.ui.components.TextComponentEmptyText
import com.intellij.util.ui.WrapLayout
import dev.myair.prompt.CARD
import dev.myair.prompt.Rounded
import dev.myair.prompt.buffered
import dev.myair.prompt.mention
import dev.myair.service.LatestRead
import dev.myair.sessionview.SlashCommand
import dev.myair.sessionview.UserMessage
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Image
import java.awt.RenderingHints
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.InputEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.io.File
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.TransferHandler
import javax.swing.text.JTextComponent
import java.util.function.Predicate
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.name
import kotlin.io.path.readBytes

/** What Ctrl+V pastes. The sandbox puts a stand-in here ([SandboxStartup]), to leave the clipboard of the machine alone. */
internal var clipboard: () -> Transferable? = { CopyPasteManager.getInstance().contents }

/** Puts text of the thread into the clipboard; the sandbox may put a stand-in here as well. */
internal var copyOut: (String) -> Unit = { CopyPasteManager.getInstance().setContents(StringSelection(it)) }

/** What the composer shows of the session. [status] is a line of its own under the field; [ready]: a message can be sent. */
internal data class ComposerState(val ready: Boolean, val working: Boolean, val queued: List<String>, val status: String?)

/**
 * The message field with its images, the messages that wait, [settings], the account's [limits] and the Send and Stop buttons. The text and images
 * go away only when [send] took them; whatever else happens keeps them.
 */
internal class SessionComposer(
    private val dir: Path, private val history: PromptHistory, settings: JComponent, limits: LimitsLabel, private val send: (UserMessage) -> Unit, private val stop: () -> Unit,
    /** Escape belongs to something else, which took it. */
    private val escaped: () -> Boolean,
    private val edited: () -> Unit, parent: Disposable,
) : JPanel(VerticalLayout(JBUI.scale(4))) {
    val field = SessionTextArea().apply {
        inFont(SessionLooks::font)
        foreground = SessionLooks.textColor
        lineWrap = true
        wrapStyleWord = true
        isOpaque = false
        border = JBUI.Borders.empty()
        emptyText.text = "Message Claude. / for commands, @ for files, Ctrl+V for an image"
        accessibleContext.accessibleName = "Message"
        // Also with the focus in it, which is where it is when the session opens.
        putClientProperty(TextComponentEmptyText.STATUS_VISIBLE_FUNCTION, Predicate<JTextComponent> { it.text.isEmpty() })
    }
    var commands: List<SlashCommand> = emptyList()
    var terminalOnly: Set<String> = emptySet()
    private var state = ComposerState(ready = false, working = false, queued = emptyList(), status = null)
    private val images = ArrayList<AttachedImage>()
    private var loading = 0

    /** A problem to tell until the message changes or is sent. */
    private var problem: String? = null

    /** Set while code changes the text, which is no typing to complete. */
    private var setting = false

    /** Escape closed the list for the token beginning there. */
    private var dismissed: Int? = null

    private val popup = CompletionPopup(this, ::choose)

    private data class FileQuery(val query: String, val listing: Int)

    /** Counts the tokens typed: the files are listed anew for each. */
    private var listing = 0

    @Volatile private var files: Pair<Int, List<String>>? = null

    private val fileReads = LatestRead.onPool<FileQuery, List<String>>(
        AppExecutorUtil.getAppExecutorService(), { ModalityState.stateForComponent(this) },
        { wanted ->
            val paths = files?.takeIf { it.first == wanted.listing }?.second ?: withDirectories(projectFiles(dir)).also { files = wanted.listing to it }
            matchingFiles(paths, wanted.query)
        },
    ) { _, found ->
        found.onSuccess { paths -> popup.show(paths.map { Suggestion(it, "", true, fileChoice(it)) }) }
            .onFailure { popup.hide(); tell("Cannot list the files of $dir: ${it.message}") }
    }

    /** The messages that wait, whole. */
    private val waiting = ScrolledColumn(VerticalLayout(JBUI.scale(6)))
    private val waitingScroll = CappedScroll(waiting) { waiting.getFontMetrics(JBUI.Fonts.label()).height * QUEUED_LINES }.apply {
        horizontalScrollBarPolicy = JBScrollPane.HORIZONTAL_SCROLLBAR_NEVER
        border = JBUI.Borders.empty(0, 14, 2, 14)
    }
    private var shownQueue = emptyList<String>()
    private val thumbnails = clear(WrapLayout(FlowLayout.LEFT, JBUI.scale(8), JBUI.scale(4)))
    private val status = note("", { JBUI.Fonts.smallFont() }).apply { border = JBUI.Borders.empty(0, 14); isFocusable = false }
    private val stopButton = button("Stop", tooltip = "Interrupt Claude (Escape)") { stop() }
    private val sendButton: JButton = button("Send", primary = true) { submit() }
    private val card = Rounded(CARD, JBUI.scale(16), squareTop = false)

    init {
        isOpaque = false
        card.layout = BorderLayout(0, JBUI.scale(6))
        card.border = JBUI.Borders.empty(10, 12, 8, 10)
        card.add(thumbnails, BorderLayout.NORTH)
        card.add(FieldScroll(), BorderLayout.CENTER)
        val ending = clear(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply { add(limits); add(stopButton); add(sendButton) }
        card.add(clear(LimitsRow(settings, limits, ending)).apply {
            add(settings, BorderLayout.CENTER)
            add(ending, BorderLayout.EAST)
        }, BorderLayout.SOUTH)
        // A click on them leaves the focus in the field, to go on typing.
        listOf(stopButton, sendButton).forEach { it.isRequestFocusEnabled = false }
        add(waitingScroll)
        add(card)
        add(status)
        SwingUndoUtil.addUndoRedoActions(field)
        field.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) { if (pressed(e)) e.consume() }
        })
        field.addCaretListener { if (!setting) complete() }
        field.document.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: javax.swing.event.DocumentEvent) { problem = null; update(); edited() }
        })
        field.addFocusListener(object : FocusAdapter() {
            override fun focusGained(e: FocusEvent) { card.line = FOCUS_LINE }
            override fun focusLost(e: FocusEvent) { card.line = com.intellij.ui.JBColor.border(); popup.hide() }
        })
        // On the field itself, ahead of the IDE's paste, which takes only text from the clipboard.
        object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) {
                field.transferHandler.importData(TransferHandler.TransferSupport(field, clipboard() ?: return))
            }
        }.registerCustomShortcutSet(ActionManager.getInstance().getAction(IdeActions.ACTION_PASTE).shortcutSet, field)
        field.transferHandler = AttachingHandler(field.transferHandler)
        Disposer.register(parent) { popup.hide(); fileReads.forget() }
        update()
    }

    fun show(new: ComposerState) {
        if (new == state) return
        state = new
        update()
    }

    /** Says [text] under the field until the message changes. */
    fun tell(text: String) {
        problem = text
        update()
    }

    /** What was wrong with the session before says nothing of the next one. */
    fun forgetProblem() {
        problem = null
        update()
    }

    /** What is being written; null while an image of it is still read. */
    fun draft(): Draft? = if (loading > 0) null else Draft(field.text, images.map { DraftImage(it.name, it.image) })

    /** Puts [draft], written before, in front of what is being written. */
    fun putBack(draft: Draft) {
        set(listOf(draft.text, field.text).filter { it.isNotBlank() }.joinToString("\n"))
        draft.images.forEach { load { attached(it.name, it.image) } }
    }

    /** Writes [text] where the caret is, for the user to finish. */
    fun insert(text: String) {
        setting = true
        try {
            field.replaceSelection(text)
        } finally {
            setting = false
        }
        popup.hide()
    }

    /** Writes [text] below what is being written. */
    fun append(text: String) = set(listOf(field.text.trimEnd(), text).filter { it.isNotEmpty() }.joinToString("\n\n"))

    /** Puts [piece] where the caret is, apart from the words around it, which all stay, selected ones too. */
    fun place(piece: String) {
        val at = field.caretPosition
        val (inserted, caret) = apart(field.text, at, piece)
        setting = true
        try {
            field.document.insertString(at, inserted, null)
            field.caretPosition = caret
        } finally {
            setting = false
        }
        popup.hide()
    }

    private fun set(text: String) {
        setting = true
        try {
            field.text = text
            field.caretPosition = text.length
        } finally {
            setting = false
        }
        popup.hide()
    }

    private fun update() {
        // Only a change makes them anew: that would scroll them back and drop a selection at every key.
        if (state.queued != shownQueue) {
            shownQueue = state.queued
            waiting.removeAll()
            for (text in state.queued) waiting.add(note("Queued: ${text.ifEmpty { "an image" }}"))
        }
        waitingScroll.isVisible = state.queued.isNotEmpty()
        thumbnails.isVisible = images.isNotEmpty()
        stopButton.isVisible = state.working
        sendButton.text = if (state.working) "Queue" else "Send"
        sendButton.toolTipText = if (state.working) "Claude reads it when it can (Enter)" else "Send (Enter)"
        sendButton.isEnabled = state.ready && loading == 0 && (field.text.isNotBlank() || images.isNotEmpty())
        status.text = problem ?: (if (loading > 0) "Reading the image..." else null) ?: state.status.orEmpty()
        status.foreground = if (problem != null) UIUtil.getErrorForeground() else MUTED
        status.isVisible = status.text.isNotEmpty()
        revalidate()
        repaint()
    }

    private fun submit() {
        if (!sendButton.isEnabled) return
        val text = field.text
        calledCommand(text, terminalOnly)?.let { return tell("/$it works only in the terminal") }
        try {
            send(UserMessage(text, images.map { it.image }))
        } catch (e: IllegalStateException) {
            return tell("Not sent: ${e.message}")
        }
        images.clear()
        thumbnails.removeAll()
        set("")
        update()
        edited()
    }

    private fun pressed(e: KeyEvent): Boolean {
        val plain = e.modifiersEx and (InputEvent.CTRL_DOWN_MASK or InputEvent.ALT_DOWN_MASK or InputEvent.META_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK) == 0
        val choice = popup.selected
        when (e.keyCode) {
            KeyEvent.VK_ENTER -> when {
                e.isShiftDown -> field.replaceSelection("\n")
                !plain -> return false
                // A command typed to its end is sent, not completed once more.
                choice != null && choice.replacement != field.text.trim() -> choose(choice)
                else -> { popup.hide(); submit() }
            }
            KeyEvent.VK_TAB -> when {
                choice != null && plain -> choose(choice)
                e.isShiftDown -> field.transferFocusBackward()
                plain -> field.transferFocus()
                else -> return false
            }
            KeyEvent.VK_ESCAPE -> when {
                popup.isShown -> { dismissed = token()?.start; popup.hide() }
                escaped() -> {}
                state.working -> stop()
                else -> return false
            }
            KeyEvent.VK_UP -> when {
                !plain -> return false
                popup.isShown -> popup.move(-1)
                field.getLineOfOffset(field.caretPosition) > 0 -> return false
                else -> set(history.earlier(field.text) ?: return false)
            }
            KeyEvent.VK_DOWN -> when {
                !plain -> return false
                popup.isShown -> popup.move(1)
                field.getLineOfOffset(field.caretPosition) < field.lineCount - 1 -> return false
                else -> set(history.later(field.text) ?: return false)
            }
            else -> return false
        }
        return true
    }

    private fun token() = completionToken(field.text, field.caretPosition)

    private fun complete() {
        val token = token()
        if (token == null || token.start != dismissed) dismissed = null
        if (token !is CompletionToken.File) {
            if (fileReads.asked != null) listing++
            fileReads.forget()
        }
        when {
            token == null || dismissed != null -> { fileReads.forget(); popup.hide() }
            token is CompletionToken.File -> fileReads.request(FileQuery(token.query, listing))
            else -> popup.show(matchingCommands(commands, token.query).map { command ->
                val terminal = command.name in terminalOnly
                val note = if (terminal) "only in the terminal" else listOf(command.argumentHint, command.description).filter { it.isNotEmpty() }.joinToString("  ")
                Suggestion("/${command.name}", shortened(note, 160), !terminal, "/${command.name}")
            })
        }
    }

    private fun choose(choice: Suggestion) {
        val token = token() ?: return popup.hide()
        if (!choice.enabled) return tell("${choice.text} works only in the terminal")
        val (text, caret) = completed(field.text, token, choice.replacement)
        set(text)
        field.caretPosition = caret
    }

    /** Takes images and files out of a paste or a drop; false leaves its text to the field. */
    private fun take(content: Transferable): Boolean {
        when {
            content.isDataFlavorSupported(DataFlavor.javaFileListFlavor) -> {
                val paths = (content.getTransferData(DataFlavor.javaFileListFlavor) as List<*>).map { (it as File).toPath() }
                val (pictures, others) = paths.partition { imageType(it.name) != null }
                pictures.forEach { path -> load { attachFile(path.name, path.readBytes()) } }
                if (others.isNotEmpty()) field.replaceSelection(others.joinToString(" ", postfix = " ") { path -> mention(if (path.startsWith(dir)) dir.relativize(path).invariantSeparatorsPathString else path.toString()) })
            }
            // A spreadsheet or a word processor gives a picture of the text it copies.
            content.isDataFlavorSupported(DataFlavor.imageFlavor) && !content.isDataFlavorSupported(DataFlavor.stringFlavor) -> {
                val image = content.getTransferData(DataFlavor.imageFlavor) as Image
                load { attachPixels(buffered(image)) }
            }
            else -> return false
        }
        return true
    }

    private fun load(read: () -> AttachedImage) {
        loading++
        update()
        val modality = ModalityState.stateForComponent(this)
        ApplicationManager.getApplication().executeOnPooledThread {
            val image = runCatching(read)
            ApplicationManager.getApplication().invokeLater({
                loading--
                image.onSuccess(::attach).onFailure { tell("Not attached: ${it.message}") }
                update()
                edited()
            }, modality)
        }
    }

    private fun attach(image: AttachedImage) {
        if (images.sumOf { it.image.bytes.size } + image.image.bytes.size > MAX_MESSAGE_BYTES) return tell("Not attached: the images of one message are too large together")
        images += image
        thumbnails.add(Thumbnail(image))
        update()
    }

    private inner class Thumbnail(private val image: AttachedImage) : JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(2), 0)) {
        init {
            isOpaque = false
            add(object : JComponent() {
                // Scaled for the screen once: a photo is slow to draw.
                private val small = JBUI.scale(THUMBNAIL * 2).let { scaled(image.pixels, minOf(1.0, it.toDouble() / maxOf(image.pixels.width, image.pixels.height))) }
                init {
                    toolTipText = "${image.pixels.width} × ${image.pixels.height}"
                    accessibleContext?.accessibleName = image.name
                }
                override fun getPreferredSize(): Dimension {
                    val scale = JBUI.scale(THUMBNAIL).toDouble() / maxOf(small.width, small.height)
                    return Dimension(maxOf(1, (small.width * scale).toInt()), maxOf(1, (small.height * scale).toInt()))
                }
                override fun paintComponent(g: Graphics) {
                    (g as Graphics2D).setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                    g.drawImage(small, 0, 0, width, height, null)
                }
            })
            add(JButton(AllIcons.Actions.Close).apply {
                isContentAreaFilled = false
                isBorderPainted = false
                border = JBUI.Borders.empty()
                preferredSize = JBUI.size(18)
                accessibleContext.accessibleName = "Remove ${image.name}"
                addActionListener {
                    images.remove(image)
                    thumbnails.remove(this@Thumbnail)
                    field.requestFocusInWindow()
                    this@SessionComposer.update()
                    edited()
                }
            })
        }
    }

    /** Grows with the text from [MIN_LINES] to [MAX_LINES], then scrolls. */
    private inner class FieldScroll : JBScrollPane(field) {
        init {
            isOpaque = false
            viewport.isOpaque = false
            border = JBUI.Borders.empty()
            horizontalScrollBarPolicy = HORIZONTAL_SCROLLBAR_NEVER
        }

        override fun getPreferredSize(): Dimension {
            val line = field.getFontMetrics(field.font).height
            return Dimension(line, field.preferredSize.height.coerceIn(line * MIN_LINES, line * MAX_LINES))
        }

        override fun getMinimumSize() = preferredSize
    }

    private inner class AttachingHandler(private val text: TransferHandler) : TransferHandler() {
        private fun attaches(flavors: Array<DataFlavor>) =
            DataFlavor.javaFileListFlavor in flavors || DataFlavor.imageFlavor in flavors && DataFlavor.stringFlavor !in flavors

        override fun canImport(support: TransferSupport) = attaches(support.dataFlavors) || text.canImport(support)
        override fun importData(support: TransferSupport) = take(support.transferable) || text.importData(support)
        override fun getSourceActions(c: JComponent) = text.getSourceActions(c)
        override fun exportToClipboard(c: JComponent, clip: Clipboard, action: Int) = text.exportToClipboard(c, clip, action)
        override fun exportAsDrag(c: JComponent, e: InputEvent, action: Int) = text.exportAsDrag(c, e, action)
    }

    private companion object {
        const val MIN_LINES = 2
        const val MAX_LINES = 14
        const val QUEUED_LINES = 8
        const val THUMBNAIL = 56

        /** A request to the API may have 32 MB, in base64 and with the conversation. */
        const val MAX_MESSAGE_BYTES = 15_000_000
    }
}
