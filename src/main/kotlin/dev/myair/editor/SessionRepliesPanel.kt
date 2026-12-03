package dev.myair.editor

import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.impl.ActionButton
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.myair.claude.ReplyTurn
import dev.myair.claude.TranscriptReplies
import dev.myair.planview.CardPage
import dev.myair.planview.CodeshapeContext
import dev.myair.planview.PAGE
import dev.myair.planview.chevron
import dev.myair.planview.codeshapeHtml
import dev.myair.planview.group
import dev.myair.planview.head
import dev.myair.planview.holder
import dev.myair.planview.markdownHtml
import dev.myair.planview.readRepoBranches
import dev.myair.planview.selectable
import dev.myair.prompt.CARD
import dev.myair.prompt.Rounded
import dev.myair.service.ClaudeSessionsService
import dev.myair.service.LatestRead
import dev.myair.toolwindow.PaneFont
import dev.myair.toolwindow.commentLabel
import dev.myair.toolwindow.shortAge
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.event.DocumentEvent

/** Which side of the terminal the replies panel docks to; persisted across tabs and restarts. */
enum class RepliesSide {
    LEFT, RIGHT;

    fun opposite(): RepliesSide = if (this == LEFT) RIGHT else LEFT

    companion object {
        private const val KEY = "dev.myair.sessionReplies.side"

        var current: RepliesSide
            get() = if (PropertiesComponent.getInstance().getValue(KEY) == LEFT.name) LEFT else RIGHT
            set(value) = PropertiesComponent.getInstance().setValue(KEY, value.name)
    }
}

/**
 * Side panel listing a session's assistant replies in chronological order, each expandable to read and copy.
 * Reads the transcript incrementally off the EDT only while visible, and renders Markdown lazily per expanded card.
 */
class SessionRepliesPanel(
    private val file: ClaudeSessionVirtualFile,
    parent: Disposable,
    private val currentSide: () -> RepliesSide,
    private val onMoveSide: () -> Unit,
    private val onClose: () -> Unit,
) : JPanel(BorderLayout()) {
    private val service = ClaudeSessionsService.getInstance()
    private val titleLabel = JBLabel("Replies").apply { font = JBFont.label().asBold() }
    private val searchField = SearchTextField(false).apply {
        textEditor.emptyText.text = "Filter replies..."
    }
    private val listPage = RepliesListPage(parent)
    private val scrollPane = JBScrollPane(
        listPage,
        ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
        ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
    ).apply {
        border = JBUI.Borders.empty()
    }

    private var active = false
    private var currentTranscript: Path? = null
    private var scrollToBottomOnNextLoad = false
    private var lastLoaded = TranscriptReplies.EMPTY
    private var codeshape: Boolean
        get() = PropertiesComponent.getInstance().getBoolean(CODESHAPE_KEY)
        set(value) = PropertiesComponent.getInstance().setValue(CODESHAPE_KEY, value)

    // Single-threaded executor serializes incremental reads against [lastLoaded] without locking.
    private val executor = AppExecutorUtil.createBoundedApplicationPoolExecutor("MyAirSessionReplies", 1)
    private val reader = LatestRead.onPool<Path, TranscriptReplies>(
        executor,
        { ModalityState.stateForComponent(this) },
        { path -> TranscriptReplies.read(path, lastLoaded).also { lastLoaded = it } },
    ) { _, result ->
        val replies = result.getOrNull() ?: return@onPool
        applyReplies(replies)
    }
    private val branchExecutor = AppExecutorUtil.createBoundedApplicationPoolExecutor("MyAirSessionReplyBranches", 1)
    private val branchReader = LatestRead.onPool<Path, Set<String>>(
        branchExecutor,
        { ModalityState.stateForComponent(this) },
        { dir -> readRepoBranches(dir) },
    ) { _, result ->
        listPage.codeshapeContext = CodeshapeContext(result.getOrDefault(emptySet()))
    }

    init {
        listPage.codeshape = codeshape
        val headerRow = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(4, 10, 4, 4)
            add(titleLabel, BorderLayout.CENTER)
            add(toolbarButtons(
                codeshapeToggleAction(),
                expandAllAction(),
                collapseAllAction(),
                moveSideAction(),
                closeAction(),
            ), BorderLayout.EAST)
        }
        val searchRow = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(0, 8, 6, 8)
            add(searchField, BorderLayout.CENTER)
        }
        val top = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.customLineBottom(JBColor.border())
            add(headerRow, BorderLayout.NORTH)
            add(searchRow, BorderLayout.SOUTH)
        }
        add(top, BorderLayout.NORTH)
        add(scrollPane, BorderLayout.CENTER)

        searchField.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                listPage.filter = searchField.text.trim()
                updateTitle()
            }
        })

        service.subscribe(parent) { if (active) refresh() }
        com.intellij.openapi.util.Disposer.register(parent) {
            reader.forget()
            branchReader.forget()
        }
    }

    /** Activates or pauses transcript reading; opening schedules an incremental read and scrolls to the newest reply. */
    fun setActive(visible: Boolean) {
        if (active == visible) return
        active = visible
        if (visible) {
            scrollToBottomOnNextLoad = true
            refresh()
        } else {
            reader.forget()
            branchReader.forget()
        }
    }

    /** Triggers an off-EDT incremental read of the current session's transcript (follows `/clear` and `/resume`). */
    fun refresh() {
        if (!active) return
        refreshBranches()
        val transcript = service.listed.firstOrNull { it.id == file.sessionId }?.transcript
        if (transcript != currentTranscript) {
            currentTranscript = transcript
            listPage.reset()
            scrollToBottomOnNextLoad = true
            if (transcript == null) {
                reader.forget()
                applyReplies(TranscriptReplies.EMPTY)
                return
            }
        }
        transcript?.let(reader::request)
    }

    private fun applyReplies(replies: TranscriptReplies) {
        val shouldScroll = scrollToBottomOnNextLoad && replies.turns.isNotEmpty()
        listPage.show(replies.turns)
        updateTitle()
        if (shouldScroll) {
            scrollToBottomOnNextLoad = false
            ApplicationManager.getApplication().invokeLater({
                val bar = scrollPane.verticalScrollBar
                bar.value = bar.maximum
            }, ModalityState.stateForComponent(this))
        }
    }

    private fun updateTitle() {
        val total = listPage.totalCount
        val shown = listPage.shownCount
        titleLabel.text = when {
            total == 0 -> "Replies"
            shown != total -> "Replies ($shown / $total)"
            else -> "Replies ($total)"
        }
    }

    private fun refreshBranches() {
        if (!codeshape) return
        val dir = service.listed.firstOrNull { it.id == file.sessionId }?.workDir ?: file.cwd
        if (branchReader.asked != dir) branchReader.request(dir)
    }

    private fun codeshapeToggleAction(): AnAction = object : DumbAwareToggleAction(
        "Codeshape",
        "Format replies like code",
        AllIcons.Actions.ShowCode,
    ) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun isSelected(e: AnActionEvent) = codeshape
        override fun setSelected(e: AnActionEvent, state: Boolean) {
            if (codeshape == state) return
            codeshape = state
            listPage.codeshape = state
            refreshBranches()
        }
    }

    private fun expandAllAction() = object : DumbAwareAction("Expand All", "Expand all shown replies", AllIcons.Actions.Expandall) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) { e.presentation.isEnabled = listPage.shownCount > 0 }
        override fun actionPerformed(e: AnActionEvent) = listPage.expandAll()
    }

    private fun collapseAllAction() = object : DumbAwareAction("Collapse All", "Collapse all replies", AllIcons.Actions.Collapseall) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) { e.presentation.isEnabled = listPage.hasExpanded }
        override fun actionPerformed(e: AnActionEvent) = listPage.collapseAll()
    }

    private fun moveSideAction() = object : DumbAwareAction("Move Panel", "Move replies panel to the other side", AllIcons.Actions.MoveToRightTop) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            val toLeft = currentSide() == RepliesSide.RIGHT
            e.presentation.icon = if (toLeft) AllIcons.Actions.MoveToLeftTop else AllIcons.Actions.MoveToRightTop
            e.presentation.text = if (toLeft) "Move to Left" else "Move to Right"
            e.presentation.description = if (toLeft) "Move replies panel to the left side" else "Move replies panel to the right side"
        }
        override fun actionPerformed(e: AnActionEvent) = onMoveSide()
    }

    private fun closeAction() = DumbAwareAction.create("Hide Replies Panel", AllIcons.Actions.Close) { onClose() }

    private fun toolbarButtons(vararg actions: AnAction): JComponent = JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply {
        isOpaque = false
        actions.forEach { add(ActionButton(it, it.templatePresentation.clone(), PLACE, ActionToolbar.DEFAULT_MINIMUM_BUTTON_SIZE)) }
    }

    private companion object {
        const val PLACE = "MyAirSessionReplies"
        const val CODESHAPE_KEY = "dev.myair.sessionReplies.codeshape"
    }
}

/** Scrollable list of expandable [ReplyTurn] cards; rebuilds individual cards in place when toggled. */
private class RepliesListPage(parent: Disposable) : CardPage(parent) {
    private var turns: List<ReplyTurn> = emptyList()
    private val expanded = mutableSetOf<Int>()
    private val rawMode = mutableSetOf<Int>()
    private val holders = mutableMapOf<Int, JPanel>()
    private var renderedKey: Any? = null

    var codeshape: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            render(force = true)
        }

    var codeshapeContext: CodeshapeContext = CodeshapeContext.EMPTY
        set(value) {
            if (field.branches == value.branches) return
            field = value
            if (codeshape) render(force = true)
        }

    var filter: String = ""
        set(value) {
            if (field == value) return
            field = value
            render(force = true)
        }

    val totalCount: Int get() = turns.size
    val shownCount: Int get() = filtered().size
    val hasExpanded: Boolean get() = expanded.isNotEmpty()

    fun reset() {
        turns = emptyList()
        expanded.clear()
        rawMode.clear()
        renderedKey = null
        render(force = true)
    }

    fun show(newTurns: List<ReplyTurn>) {
        turns = newTurns
        render(force = false)
    }

    fun expandAll() {
        filtered().forEach { expanded.add(it.index) }
        render(force = true)
    }

    fun collapseAll() {
        expanded.clear()
        render(force = true)
    }

    private fun filtered(): List<ReplyTurn> = if (filter.isEmpty()) turns else turns.filter { it.matches(filter) }

    override fun render(force: Boolean) {
        val shown = filtered()
        val key = listOf(shown, filter, codeshape, codeshapeContext.branches)
        if (!force && key == renderedKey) return
        renderedKey = key

        holders.clear()
        val content = JPanel(VerticalLayout(JBUI.scale(CARD_GAP))).apply {
            isOpaque = false
            if (shown.isEmpty()) {
                val message = if (turns.isEmpty()) "No replies yet." else "No replies match \"$filter\"."
                add(commentLabel(message).apply { border = JBUI.Borders.empty(12, 4) })
            } else {
                shown.forEach { turn ->
                    add(holder(turnCard(turn)).also { holders[turn.index] = it })
                }
            }
        }
        PaneFont.growAll(content)
        removeAll()
        add(content, BorderLayout.NORTH)
        revalidate()
        repaint()
    }

    private fun toggleExpand(turn: ReplyTurn) {
        if (!expanded.add(turn.index)) expanded.remove(turn.index)
        swapCard(turn)
    }

    private fun toggleRaw(turn: ReplyTurn) {
        if (!rawMode.add(turn.index)) rawMode.remove(turn.index)
        swapCard(turn)
    }

    private fun swapCard(turn: ReplyTurn) {
        val h = holders[turn.index] ?: return
        val card = turnCard(turn)
        PaneFont.growAll(card)
        h.removeAll()
        h.add(card)
        h.revalidate()
        h.repaint()
    }

    private fun turnCard(turn: ReplyTurn): JComponent {
        val isExpanded = turn.index in expanded
        val isRaw = turn.index in rawMode
        val now = Instant.now()
        val age = turn.timestamp?.let { shortAge(it, now) }
        val fullTime = turn.timestamp?.atZone(ZoneId.systemDefault())?.format(TIME_FORMAT)

        val numberLabel = JBLabel("#${turn.index}").apply {
            font = JBFont.label().asBold()
        }
        val titleLabel = JBLabel(turn.preview.ifEmpty { "(empty reply)" }).apply {
            minimumSize = Dimension(0, 0)
        }
        val promptLine = turn.prompt?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()
        val titleBlock: JComponent = if (promptLine == null) {
            titleLabel
        } else {
            JPanel(VerticalLayout(JBUI.scale(2))).apply {
                isOpaque = false
                add(titleLabel)
                add(commentLabel("↳ $promptLine").apply { minimumSize = Dimension(0, 0) })
            }
        }

        val copyAction = DumbAwareAction.create("Copy Reply", AllIcons.Actions.Copy) {
            CopyPasteManager.getInstance().setContents(StringSelection(turn.text))
        }
        val trail = buildList {
            if (age != null) add(commentLabel(age))
            if (isExpanded) {
                val rawAction = DumbAwareAction.create(
                    if (isRaw) (if (codeshape) "Show Codeshape" else "Show Rendered Markdown") else "Show Raw Markdown",
                    if (isRaw) AllIcons.Actions.Preview else AllIcons.FileTypes.Text,
                ) { toggleRaw(turn) }
                add(actionButton(rawAction))
            }
            add(actionButton(copyAction))
        }

        val header = head(
            lead = group(listOf(chevron(isExpanded), numberLabel)),
            title = titleBlock,
            trail = trail,
            label = null,
        ) { toggleExpand(turn) }.apply {
            // Set tooltip on the Hover container itself; setting toolTipText on child JBLabels registers a MouseListener
            // on them and stops hover/click events from bubbling up to Hover.
            toolTipText = listOfNotNull(fullTime, turn.prompt?.take(200)).joinToString(" — ").ifEmpty { null }
        }

        val cardBg = if (isExpanded) PAGE else CARD
        return Rounded(cardBg, JBUI.scale(CARD_ARC), squareTop = false).apply {
            layout = BorderLayout()
            border = if (isExpanded) {
                BorderFactory.createCompoundBorder(
                    JBUI.Borders.customLine(JBColor.border(), 1),
                    JBUI.Borders.empty(4, 8, 8, 8),
                )
            } else {
                JBUI.Borders.empty(4, 8)
            }
            add(header, BorderLayout.NORTH)
            if (isExpanded) {
                add(replyBody(turn, isRaw), BorderLayout.CENTER)
            }
        }
    }

    private fun replyBody(turn: ReplyTurn, raw: Boolean): JComponent {
        val body: JComponent = if (raw) {
            JBTextArea(turn.text).apply {
                isEditable = false
                isOpaque = false
                lineWrap = true
                wrapStyleWord = true
                font = JBUI.Fonts.create("Monospaced", JBFont.label().size)
                border = JBUI.Borders.empty(6, 4, 2, 4)
            }
        } else {
            val html = if (codeshape) codeshapeHtml(turn.text, codeshapeColors, codeshapeContext) else markdownHtml(turn.text, colors)
            panel {
                row {
                    text(html, MAX_LINE_LENGTH_WORD_WRAP).selectable()
                }
            }.apply {
                isOpaque = false
                border = JBUI.Borders.empty(4, 4, 0, 4)
            }
        }
        return JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()), JBUI.Borders.emptyTop(4))
            add(body, BorderLayout.CENTER)
        }
    }

    private fun actionButton(action: AnAction): JComponent =
        ActionButton(action, action.templatePresentation.clone(), BUTTON_PLACE, ActionToolbar.DEFAULT_MINIMUM_BUTTON_SIZE)

    private companion object {
        const val CARD_GAP = 8
        const val CARD_ARC = 12
        const val BUTTON_PLACE = "MyAirReplyCard"
        val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    }
}
