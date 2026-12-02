package dev.myair.editor

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.actionSystem.impl.ActionButton
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.myair.claude.AgentEntry
import dev.myair.claude.AgentTranscript
import dev.myair.claude.AnsiText
import dev.myair.claude.BackgroundTask
import dev.myair.claude.ClaudeSession
import dev.myair.claude.resolveBackgroundTaskFile
import dev.myair.planview.CardPage
import dev.myair.planview.PAGE
import dev.myair.planview.chevron
import dev.myair.planview.head
import dev.myair.planview.holder
import dev.myair.planview.markdownHtml
import dev.myair.planview.selectable
import dev.myair.prompt.CARD
import dev.myair.prompt.Rounded
import dev.myair.service.ClaudeSessionsService
import dev.myair.service.LatestRead
import dev.myair.toolwindow.CommandDialog
import dev.myair.toolwindow.PaneFont
import dev.myair.toolwindow.WrapLine
import dev.myair.toolwindow.backgroundState
import dev.myair.toolwindow.commentLabel
import dev.myair.toolwindow.countText
import dev.myair.toolwindow.durationText
import dev.myair.toolwindow.fileLabel
import dev.myair.toolwindow.openFile
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.datatransfer.StringSelection
import java.awt.event.HierarchyEvent
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTextPane
import javax.swing.ScrollPaneConstants
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.text.DefaultCaret
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants
import kotlin.io.path.exists

/**
 * Interactive viewer for a [BackgroundTask] (subagent JSONL transcript, shell/workflow ANSI log, or monitor events).
 * Works both inside a full [BackgroundTaskEditor] tab and docked beside a session's terminal in [SessionPane].
 */
class BackgroundTaskView(
    private val project: Project,
    private val sessionId: String,
    private val taskId: String,
    parent: Disposable,
    private val onOpenInTab: (() -> Unit)? = null,
    private val onClose: (() -> Unit)? = null,
) : JPanel(BorderLayout()), Disposable {
    private val service = ClaudeSessionsService.getInstance()
    private val titleIcon = JBLabel()
    private val titleLabel = JBLabel().apply { font = JBFont.label().asBold() }
    private val subtitleLabel = commentLabel("")
    private val searchField = SearchTextField(false).apply {
        textEditor.emptyText.text = "Filter steps or output..."
    }
    private val bodyHost = JPanel(BorderLayout()).apply { isOpaque = false }
    private val timelinePage = TimelinePage(parent)
    private val timelineScroll = JBScrollPane(
        timelinePage,
        ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
        ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
    ).apply { border = JBUI.Borders.empty() }

    private val logPane = JTextPane().apply {
        isEditable = false
        border = JBUI.Borders.empty(10, 14)
        background = PAGE
        font = Font(Font.MONOSPACED, Font.PLAIN, JBFont.label().size + JBUI.scale(1))
    }
    private val logScroll = JBScrollPane(
        logPane,
        ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
        ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED,
    ).apply { border = JBUI.Borders.empty() }

    private var follow = true
    private var showThinking = false
    private var expandToolResults = false
    private var filterText = ""

    private var lastTranscript = AgentTranscript.EMPTY
    private var lastRawLog: String? = null
    private var lastRawSize: Long = -1L
    private var lastRenderedLogKey: Any? = null

    private val executor = AppExecutorUtil.createBoundedApplicationPoolExecutor("MyAirBgTaskView", 1)

    private sealed interface ReadResult {
        data class Agent(val transcript: AgentTranscript) : ReadResult
        data class TextLog(val text: String, val size: Long) : ReadResult
        data object None : ReadResult
    }

    private data class ReadRequest(val kind: BackgroundTask.Kind, val file: Path?, val force: Boolean)

    private val reader = LatestRead.onPool<ReadRequest, ReadResult>(
        executor,
        { ModalityState.stateForComponent(this) },
        { req -> readOutput(req) },
    ) { _, result ->
        when (val data = result.getOrNull()) {
            is ReadResult.Agent -> {
                val grew = data.transcript.offset > lastTranscript.offset
                lastTranscript = data.transcript
                renderView(scrollIfFollowing = grew)
            }
            is ReadResult.TextLog -> {
                val grew = data.size > lastRawSize
                lastRawLog = data.text
                lastRawSize = data.size
                renderView(scrollIfFollowing = grew)
            }
            else -> renderView(scrollIfFollowing = false)
        }
    }

    private val pollTimer = Timer(POLL_MS) { pollIfLive() }.apply { isRepeats = true }

    init {
        background = PAGE
        val titleStack = JPanel(VerticalLayout(JBUI.scale(2))).apply {
            isOpaque = false
            val top = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                isOpaque = false
                add(titleIcon)
                add(titleLabel)
            }
            add(top)
            add(subtitleLabel.apply { border = JBUI.Borders.emptyLeft(6) })
        }
        val actions = buildList<AnAction> {
            add(followAction())
            add(thinkingAction())
            add(toolResultsAction())
            add(showPromptAction())
            add(copyResultAction())
            add(openRawAction())
            if (onOpenInTab != null) add(DumbAwareAction.create("Open in Editor Tab", AllIcons.Actions.MoveTo2) { onOpenInTab.invoke() })
            if (onClose != null) add(DumbAwareAction.create("Close Panel", AllIcons.Actions.Close) { onClose.invoke() })
        }
        val headerRow = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(6, 10, 4, 6)
            add(titleStack, BorderLayout.CENTER)
            add(toolbarButtons(actions), BorderLayout.EAST)
        }
        val filterRow = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(0, 10, 6, 10)
            add(searchField, BorderLayout.CENTER)
        }
        val topPanel = JPanel(VerticalLayout(0)).apply {
            isOpaque = false
            border = BorderFactory.createMatteBorder(0, 0, 1, 0, JBColor.border())
            add(headerRow)
            add(filterRow)
        }
        add(topPanel, BorderLayout.NORTH)
        add(bodyHost, BorderLayout.CENTER)

        searchField.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                filterText = searchField.text.trim()
                renderView(scrollIfFollowing = false)
            }
        })

        service.subscribe(this) { refresh() }
        PaneFont.subscribe(this) {
            logPane.font = Font(Font.MONOSPACED, Font.PLAIN, JBFont.label().size + JBUI.scale(1))
            PaneFont.growAll(this)
            timelinePage.forceRender()
        }
        addHierarchyListener {
            if (it.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) {
                if (isShowing) {
                    refresh()
                    updatePolling()
                } else {
                    pollTimer.stop()
                }
            }
        }
        refresh()
    }

    override fun dispose() {
        pollTimer.stop()
        reader.forget()
    }

    private fun currentSession(): ClaudeSession? = service.sessions.firstOrNull { it.id == sessionId }
    private fun currentTask(): BackgroundTask? = currentSession()?.background?.firstOrNull { it.id == taskId }
    private fun isSessionLive(): Boolean = sessionId in service.live

    private fun refresh() {
        val session = currentSession()
        val task = currentTask()
        updateHeader(task)
        updatePolling()
        if (task != null) {
            reader.request(ReadRequest(task.kind, resolveBackgroundTaskFile(session, task), force = false))
        }
        renderView(scrollIfFollowing = false)
    }

    private fun pollIfLive() {
        if (!isShowing) {
            pollTimer.stop()
            return
        }
        val session = currentSession()
        val task = currentTask()
        if (task == null || task.end != null || !isSessionLive()) {
            pollTimer.stop()
            return
        }
        updateHeader(task)
        reader.request(ReadRequest(task.kind, resolveBackgroundTaskFile(session, task), force = true))
    }

    private fun updatePolling() {
        val task = currentTask()
        val running = isShowing && task != null && task.end == null && isSessionLive()
        if (running && !pollTimer.isRunning) pollTimer.start()
        else if (!running && pollTimer.isRunning) pollTimer.stop()
    }

    private fun readOutput(req: ReadRequest): ReadResult {
        val file = req.file ?: return ReadResult.None
        if (!file.exists()) return ReadResult.None
        return if (req.kind == BackgroundTask.Kind.AGENT) {
            val transcript = AgentTranscript.read(file, lastTranscript)
            if (transcript.isJsonl) ReadResult.Agent(transcript)
            else readRawLog(file)
        } else {
            readRawLog(file)
        }
    }

    private fun readRawLog(file: Path): ReadResult {
        val size = runCatching { Files.size(file) }.getOrNull() ?: return ReadResult.None
        if (size == lastRawSize && lastRawLog != null) return ReadResult.TextLog(lastRawLog!!, size)
        val text = runCatching {
            val bytes = Files.readAllBytes(file)
            val start = (bytes.size - MAX_LOG_BYTES).coerceAtLeast(0)
            val prefix = if (start > 0) "… (showing last ${MAX_LOG_BYTES / 1024} KB)\n" else ""
            prefix + String(bytes, start, bytes.size - start, Charsets.UTF_8)
        }.getOrNull() ?: return ReadResult.None
        return ReadResult.TextLog(text, size)
    }

    private fun updateHeader(task: BackgroundTask?) {
        if (task == null) {
            titleIcon.icon = AllIcons.General.Warning
            titleLabel.text = "Task not found ($taskId)"
            subtitleLabel.text = ""
            return
        }
        val live = isSessionLive()
        titleIcon.icon = backgroundTaskIcon(task, live)
        titleLabel.text = task.description
        val baseState = backgroundState(task, live, ZoneId.systemDefault())
        val extra = if (task.end == null && live && task.kind == BackgroundTask.Kind.AGENT && lastTranscript.entries.isNotEmpty()) {
            val elapsed = durationText(Duration.between(task.started, Instant.now()))
            val liveParts = listOfNotNull(
                elapsed,
                lastTranscript.toolUses.takeIf { it > 0 }?.let { "$it tools" },
                lastTranscript.tokens.takeIf { it > 0 }?.let { "${countText(it)} tokens" },
            )
            if (liveParts.isEmpty()) "" else " · " + liveParts.joinToString(" · ")
        } else ""
        subtitleLabel.text = baseState + extra
    }

    private fun renderView(scrollIfFollowing: Boolean) {
        val session = currentSession()
        val task = currentTask()
        updateHeader(task)
        if (task == null) {
            showComponent(timelineScroll)
            timelinePage.showState(null, null, AgentTranscript.EMPTY, filterText, showThinking, expandToolResults)
            return
        }
        val useTextLog = (task.kind == BackgroundTask.Kind.SHELL || task.kind == BackgroundTask.Kind.WORKFLOW) ||
            (task.kind == BackgroundTask.Kind.AGENT && !lastTranscript.isJsonl && lastRawLog != null)
        if (useTextLog) {
            showComponent(logScroll)
            renderAnsiLog(task, lastRawLog)
            if (scrollIfFollowing && follow) scrollToBottom(logScroll)
        } else {
            showComponent(timelineScroll)
            timelinePage.showState(session, task, lastTranscript, filterText, showThinking, expandToolResults)
            if (scrollIfFollowing && follow) scrollToBottom(timelineScroll)
        }
    }

    private fun showComponent(target: JComponent) {
        if (bodyHost.componentCount == 1 && bodyHost.getComponent(0) === target) return
        bodyHost.removeAll()
        bodyHost.add(target, BorderLayout.CENTER)
        bodyHost.revalidate()
        bodyHost.repaint()
    }

    private fun renderAnsiLog(task: BackgroundTask, raw: String?) {
        val key = listOf(task.id, task.command, task.end, raw, filterText)
        if (key == lastRenderedLogKey) return
        lastRenderedLogKey = key

        val doc = logPane.styledDocument
        doc.remove(0, doc.length)

        fun appendStyled(text: String, color: Color? = null, bold: Boolean = false) {
            val attrs = SimpleAttributeSet()
            if (color != null) StyleConstants.setForeground(attrs, color)
            if (bold) StyleConstants.setBold(attrs, true)
            doc.insertString(doc.length, text, attrs)
        }

        task.command?.let { cmd ->
            appendStyled("$ $cmd\n", JBColor.GRAY, bold = true)
            appendStyled("─".repeat(60) + "\n", JBColor.border())
        }
        if (raw.isNullOrEmpty()) {
            val msg = if (task.output == null) "No output file recorded." else "Waiting for output…"
            appendStyled(msg, JBColor.GRAY)
            return
        }
        val query = filterText
        val textToRender = if (query.isEmpty()) raw else {
            raw.lineSequence().filter { AnsiText.strip(it).contains(query, ignoreCase = true) }.joinToString("\n")
        }
        for (span in AnsiText.parseSpans(textToRender)) {
            appendStyled(span.text, ansiColor(span.fgColor, span.dim), span.bold)
        }
    }

    private fun scrollToBottom(scroll: JBScrollPane) {
        ApplicationManager.getApplication()?.invokeLater {
            val bar = scroll.verticalScrollBar
            bar.value = bar.maximum
        }
    }

    private fun followAction(): AnAction = object : ToggleAction("Follow Output", "Auto-scroll as new output arrives", AllIcons.RunConfigurations.Scroll_down) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun isSelected(e: AnActionEvent) = follow
        override fun setSelected(e: AnActionEvent, state: Boolean) {
            follow = state
            if (follow) renderView(scrollIfFollowing = true)
        }
    }

    private fun thinkingAction(): AnAction = object : ToggleAction("Show Thinking", "Show or hide agent thinking blocks", AllIcons.Actions.IntentionBulb) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            super.update(e)
            e.presentation.isEnabledAndVisible = currentTask()?.kind == BackgroundTask.Kind.AGENT
        }
        override fun isSelected(e: AnActionEvent) = showThinking
        override fun setSelected(e: AnActionEvent, state: Boolean) {
            showThinking = state
            renderView(scrollIfFollowing = false)
        }
    }

    private fun toolResultsAction(): AnAction = object : ToggleAction("Expand Tool Calls", "Expand or collapse tool inputs and results", AllIcons.Actions.Expandall) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            super.update(e)
            e.presentation.isEnabledAndVisible = currentTask()?.kind == BackgroundTask.Kind.AGENT
        }
        override fun isSelected(e: AnActionEvent) = expandToolResults
        override fun setSelected(e: AnActionEvent, state: Boolean) {
            expandToolResults = state
            timelinePage.setAllToolsExpanded(state)
        }
    }

    private fun showPromptAction(): AnAction = object : DumbAwareAction("Show Prompt / Command", "View full prompt or command", AllIcons.Actions.ShowCode) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            val t = currentTask()
            e.presentation.isEnabledAndVisible = t?.command != null || t?.script != null
        }
        override fun actionPerformed(e: AnActionEvent) {
            val t = currentTask() ?: return
            if (t.script != null) openFile(project, t.script)
            else t.command?.let { CommandDialog(project, t.description, it).show() }
        }
    }

    private fun copyResultAction(): AnAction = object : DumbAwareAction("Copy Result", "Copy final result or latest reply", AllIcons.Actions.Copy) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            val text = effectiveResult(currentTask(), lastTranscript) ?: lastTranscript.lastReply
            e.presentation.isEnabledAndVisible = !text.isNullOrBlank()
        }
        override fun actionPerformed(e: AnActionEvent) {
            val text = effectiveResult(currentTask(), lastTranscript) ?: lastTranscript.lastReply ?: return
            CopyPasteManager.getInstance().setContents(StringSelection(text))
        }
    }

    private fun openRawAction(): AnAction = object : DumbAwareAction("Open Raw Output File", "Open the underlying output file in a text editor", AllIcons.FileTypes.Text) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            val t = currentTask()
            e.presentation.isEnabledAndVisible = t != null && resolveBackgroundTaskFile(currentSession(), t) != null
        }
        override fun actionPerformed(e: AnActionEvent) {
            val t = currentTask() ?: return
            resolveBackgroundTaskFile(currentSession(), t)?.let { openFile(project, it) }
        }
    }

    private fun toolbarButtons(actions: List<AnAction>): JComponent =
        JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(2), 0)).apply {
            isOpaque = false
            val size = Dimension(JBUI.scale(24), JBUI.scale(24))
            for (action in actions) {
                add(ActionButton(action, action.templatePresentation.clone(), "MyAirBgTask", size))
            }
        }

    private inner class TimelinePage(parent: Disposable) : CardPage(parent) {
        private var session: ClaudeSession? = null
        private var task: BackgroundTask? = null
        private var transcript = AgentTranscript.EMPTY
        private var filter = ""
        private var thinking = false
        private var defaultExpandTools = false
        private val expandedTools = HashSet<String>()
        private var promptExpanded = false
        private var resultExpanded = true
        private var renderedKey: Any? = null
        private val toolHolders = HashMap<String, JPanel>()
        private var promptHolder: JPanel? = null
        private var resultHolder: JPanel? = null

        init {
            border = JBUI.Borders.empty(10, 12)
        }

        fun forceRender() = render(force = true)

        fun setAllToolsExpanded(expand: Boolean) {
            defaultExpandTools = expand
            expandedTools.clear()
            if (expand) {
                transcript.entries.filterIsInstance<AgentEntry.ToolCall>().forEach { expandedTools.add(it.id) }
            }
            render(force = true)
        }

        fun showState(
            session: ClaudeSession?,
            task: BackgroundTask?,
            transcript: AgentTranscript,
            filter: String,
            showThinking: Boolean,
            expandTools: Boolean,
        ) {
            this.session = session
            this.task = task
            this.transcript = transcript
            this.filter = filter
            this.thinking = showThinking
            this.defaultExpandTools = expandTools
            render(force = false)
        }

        override fun render(force: Boolean) {
            val t = task
            // Note: per-card expand toggles swap only their own holder in-place so the scroll position never jumps.
            val key = listOf(t, transcript.offset, transcript.entries.size, filter, thinking, defaultExpandTools)
            if (!force && key == renderedKey) return
            renderedKey = key

            toolHolders.clear()
            promptHolder = null
            resultHolder = null
            val content = JPanel(VerticalLayout(JBUI.scale(CARD_GAP))).apply {
                isOpaque = false
                if (t == null) {
                    add(commentLabel("Task not found."))
                } else {
                    t.command?.let { cmd ->
                        add(holder(promptCard(cmd)).also { promptHolder = it })
                    }
                    effectiveResult(t, transcript)?.let { res ->
                        add(holder(resultCard(res)).also { resultHolder = it })
                    }
                    if (transcript.touchedFiles.isNotEmpty()) {
                        add(holder(touchedFilesCard(session?.cwd, transcript.touchedFiles)))
                    }
                    if (t.kind == BackgroundTask.Kind.MONITOR) {
                        addMonitorEvents(this, t)
                    } else {
                        addAgentTimeline(this, transcript)
                    }
                }
            }
            PaneFont.growAll(content)
            removeAll()
            add(content, BorderLayout.NORTH)
            revalidate()
            repaint()
        }

        private fun swapInHolder(h: JPanel?, card: JComponent) {
            if (h == null) return
            val viewport = timelineScroll.viewport
            val savedPos = viewport.viewPosition
            PaneFont.growAll(card)
            h.removeAll()
            h.add(card)
            h.revalidate()
            h.repaint()
            ApplicationManager.getApplication()?.invokeLater {
                viewport.viewPosition = savedPos
            }
        }

        private fun promptCard(cmd: String): JComponent = collapsibleTextCard("Prompt", cmd, promptExpanded) {
            promptExpanded = !promptExpanded
            swapInHolder(promptHolder, promptCard(cmd))
        }

        private fun cardBox() = Rounded(CARD, JBUI.scale(CARD_ARC), squareTop = false)

        private fun markdownBlock(md: String): JComponent = panel {
            row { text(markdownHtml(md, colors), MAX_LINE_LENGTH_WORD_WRAP).selectable() }
        }.apply { isOpaque = false }

        private fun plainBlock(text: String, muted: Boolean = false): JComponent = JBTextArea(text).apply {
            isEditable = false
            isOpaque = false
            lineWrap = true
            wrapStyleWord = true
            columns = 1
            minimumSize = Dimension(0, 0)
            (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
            caretPosition = 0
            font = JBFont.label()
            if (muted) foreground = JBColor.GRAY
        }

        private fun addMonitorEvents(container: JPanel, t: BackgroundTask) {
            val events = if (filter.isEmpty()) t.eventLog else t.eventLog.filter { it.text.contains(filter, ignoreCase = true) }
            if (events.isEmpty()) {
                val msg = if (t.eventLog.isEmpty()) "No monitor events received yet." else "No events match \"$filter\"."
                container.add(commentLabel(msg).apply { border = JBUI.Borders.empty(8, 4) })
                return
            }
            for (ev in events) {
                val timeStr = CLOCK_SEC.format(ev.time.atZone(ZoneId.systemDefault()))
                val card = cardBox().apply {
                    layout = BorderLayout(JBUI.scale(8), 0)
                    border = JBUI.Borders.empty(6, 10)
                    add(commentLabel(timeStr), BorderLayout.WEST)
                    add(plainBlock(ev.text), BorderLayout.CENTER)
                }
                container.add(holder(card))
            }
        }

        private fun addAgentTimeline(container: JPanel, tr: AgentTranscript) {
            val items = tr.entries.filter { entry ->
                if (entry is AgentEntry.Thinking && !thinking) return@filter false
                if (filter.isEmpty()) return@filter true
                when (entry) {
                    is AgentEntry.UserPrompt -> entry.text.contains(filter, ignoreCase = true)
                    is AgentEntry.AssistantText -> entry.text.contains(filter, ignoreCase = true)
                    is AgentEntry.Thinking -> entry.text.contains(filter, ignoreCase = true)
                    is AgentEntry.ToolCall -> entry.name.contains(filter, ignoreCase = true) ||
                        entry.summary.contains(filter, ignoreCase = true) ||
                        entry.result?.contains(filter, ignoreCase = true) == true
                }
            }
            if (items.isEmpty()) {
                val msg = if (tr.entries.isEmpty()) "Waiting for agent activity…" else "No steps match \"$filter\"."
                container.add(commentLabel(msg).apply { border = JBUI.Borders.empty(8, 4) })
                return
            }
            for (entry in items) {
                val h = holder(entryCard(entry))
                if (entry is AgentEntry.ToolCall) toolHolders[entry.id] = h
                container.add(h)
            }
        }

        private fun entryCard(entry: AgentEntry): JComponent = when (entry) {
            is AgentEntry.AssistantText -> cardBox().apply {
                layout = VerticalLayout(JBUI.scale(4))
                border = JBUI.Borders.empty(8, 10)
                val ts = entry.timestamp?.let { CLOCK_SEC.format(it.atZone(ZoneId.systemDefault())) }
                if (ts != null) add(commentLabel("Assistant · $ts"))
                add(markdownBlock(entry.text))
            }
            is AgentEntry.UserPrompt -> cardBox().apply {
                layout = VerticalLayout(JBUI.scale(4))
                border = JBUI.Borders.empty(8, 10)
                val ts = entry.timestamp?.let { CLOCK_SEC.format(it.atZone(ZoneId.systemDefault())) }
                add(commentLabel(if (ts != null) "Message · $ts" else "Message"))
                add(plainBlock(entry.text))
            }
            is AgentEntry.Thinking -> cardBox().apply {
                layout = VerticalLayout(JBUI.scale(4))
                border = JBUI.Borders.empty(6, 10)
                add(commentLabel("Thinking"))
                add(plainBlock(entry.text, muted = true))
            }
            is AgentEntry.ToolCall -> toolCard(entry)
        }

        private fun toolCard(call: AgentEntry.ToolCall): JComponent {
            val isExpanded = call.id in expandedTools
            val statusIcon = when {
                call.result == null -> AllIcons.Actions.Execute
                call.isError -> AllIcons.RunConfigurations.TestError
                else -> AllIcons.RunConfigurations.TestPassed
            }
            val titlePanel = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                isOpaque = false
                add(JBLabel(statusIcon))
                add(JBLabel(call.name).apply { font = JBFont.label().asBold() })
                if (call.summary.isNotEmpty()) add(commentLabel(call.summary))
            }
            val trail = buildList<JComponent> {
                call.timestamp?.let { add(commentLabel(CLOCK_SEC.format(it.atZone(ZoneId.systemDefault())))) }
                if (call.timestamp != null && call.endedAt != null) {
                    val dur = Duration.between(call.timestamp, call.endedAt)
                    if (!dur.isNegative) add(commentLabel(durationText(dur)))
                }
            }
            val body = if (!isExpanded) null else JPanel(VerticalLayout(JBUI.scale(6))).apply {
                isOpaque = false
                border = JBUI.Borders.empty(6, 18, 2, 4)
                add(commentLabel("Input"))
                add(monoBlock(call.inputJson.take(4000)))
                call.result?.let { res ->
                    add(commentLabel(if (call.isError) "Error output" else "Output"))
                    add(monoBlock(res.take(8000)))
                }
            }
            return cardBox().apply {
                layout = VerticalLayout(JBUI.scale(4))
                border = JBUI.Borders.empty(6, 10)
                add(head(chevron(isExpanded), titlePanel, trail, label = null) {
                    if (!expandedTools.add(call.id)) expandedTools.remove(call.id)
                    swapInHolder(toolHolders[call.id], toolCard(call))
                })
                if (body != null) add(body)
            }
        }

        private fun collapsibleTextCard(title: String, text: String, expanded: Boolean, onToggle: () -> Unit): JComponent {
            val preview = text.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty)?.take(100).orEmpty()
            val headerTitle = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                isOpaque = false
                add(JBLabel(title).apply { font = JBFont.label().asBold() })
                if (!expanded) add(commentLabel(preview))
            }
            val copy = ActionButton(
                DumbAwareAction.create("Copy $title", AllIcons.Actions.Copy) {
                    CopyPasteManager.getInstance().setContents(StringSelection(text))
                },
                null,
                "MyAirBgTask",
                Dimension(JBUI.scale(22), JBUI.scale(22)),
            )
            return cardBox().apply {
                layout = VerticalLayout(JBUI.scale(4))
                border = JBUI.Borders.empty(6, 10)
                add(head(chevron(expanded), headerTitle, listOf(copy), label = null, click = onToggle))
                if (expanded) add(monoBlock(text).apply { border = JBUI.Borders.empty(4, 18, 2, 4) })
            }
        }

        private fun resultCard(result: String): JComponent {
            val headerTitle = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                isOpaque = false
                add(JBLabel(AllIcons.RunConfigurations.TestPassed))
                add(JBLabel("Final Result").apply { font = JBFont.label().asBold() })
            }
            val copy = ActionButton(
                DumbAwareAction.create("Copy Result", AllIcons.Actions.Copy) {
                    CopyPasteManager.getInstance().setContents(StringSelection(result))
                },
                null,
                "MyAirBgTask",
                Dimension(JBUI.scale(22), JBUI.scale(22)),
            )
            return cardBox().apply {
                layout = VerticalLayout(JBUI.scale(6))
                border = JBUI.Borders.empty(8, 10)
                add(head(chevron(resultExpanded), headerTitle, listOf(copy), label = null) {
                    resultExpanded = !resultExpanded
                    swapInHolder(resultHolder, resultCard(result))
                })
                if (resultExpanded) add(markdownBlock(result).apply { border = JBUI.Borders.empty(2, 18, 2, 4) })
            }
        }

        private fun touchedFilesCard(cwd: Path?, files: List<Path>): JComponent {
            val links = files.map { path ->
                val label = if (cwd != null) fileLabel(path, cwd) else path.fileName.toString()
                ActionLink(label) { openFile(project, path) }.apply { toolTipText = path.toString() }
            }
            return cardBox().apply {
                layout = VerticalLayout(JBUI.scale(4))
                border = JBUI.Borders.empty(6, 10)
                add(JBLabel("Touched files (${files.size})").apply { font = JBFont.label().asBold() })
                add(WrapLine(links))
            }
        }

        private fun monoBlock(text: String): JComponent = JBTextArea(text).apply {
            isEditable = false
            isOpaque = false
            lineWrap = true
            wrapStyleWord = true
            columns = 1
            minimumSize = Dimension(0, 0)
            (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
            caretPosition = 0
            font = Font(Font.MONOSPACED, Font.PLAIN, JBFont.label().size)
        }
    }

    companion object {
        private const val POLL_MS = 1500
        private const val CARD_GAP = 6
        private const val CARD_ARC = 10
        private const val MAX_LOG_BYTES = 512 * 1024
        private val CLOCK_SEC = DateTimeFormatter.ofPattern("HH:mm:ss")

        /** Prefers the agent's full `SubagentHandback` report when `<result>` is only the handback notice. */
        private fun effectiveResult(task: BackgroundTask?, transcript: AgentTranscript): String? {
            transcript.handbackReport?.takeIf(String::isNotBlank)?.let { return it }
            return task?.end?.result?.takeIf(String::isNotBlank)
        }

        private fun ansiColor(code: Int?, dim: Boolean): Color? {
            if (dim && code == null) return JBColor.GRAY
            return when (code) {
                30 -> JBColor(Color(0x333333), Color(0x555555))
                31, 91 -> JBColor(Color(0xC62828), Color(0xEF5350))
                32, 92 -> JBColor(Color(0x2E7D32), Color(0x66BB6A))
                33, 93 -> JBColor(Color(0xB26A00), Color(0xFFA726))
                34, 94 -> JBColor(Color(0x1565C0), Color(0x42A5F5))
                35, 95 -> JBColor(Color(0x7B1FA2), Color(0xAB47BC))
                36, 96 -> JBColor(Color(0x00838F), Color(0x26C6DA))
                37, 97 -> JBColor(Color(0x666666), Color(0xCCCCCC))
                90 -> JBColor.GRAY
                else -> null
            }
        }
    }
}
