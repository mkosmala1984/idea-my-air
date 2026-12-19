package dev.myair.help

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.myair.MyAirConfigurable
import dev.myair.dashboard.DashboardFiles
import dev.myair.schedule.ui.openScheduledTasks
import dev.myair.tabs.openSingleTab
import dev.myair.worktrees.openWorktreesManager
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.FlowLayout
import java.beans.PropertyChangeListener
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.html.HTMLEditorKit

class HelpEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is HelpVirtualFile

    override fun createEditor(project: Project, file: VirtualFile): FileEditor =
        HelpEditor(project, file as HelpVirtualFile)

    override fun getEditorTypeId() = "myair-help"

    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

private sealed interface SidebarEntry {
    data class Header(val category: HelpCategory) : SidebarEntry
    data class Item(val topic: HelpTopic) : SidebarEntry
}

class HelpEditor(private val project: Project, private val file: HelpVirtualFile) : UserDataHolderBase(), FileEditor {
    private val searchField = SearchTextField(false).apply {
        textEditor.emptyText.text = "Search help (e.g. worktree, mcp, bot)..."
        border = JBUI.Borders.empty(8, 8, 6, 8)
    }

    private val listModel = DefaultListModel<SidebarEntry>()
    private val topicList = JBList(listModel).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        cellRenderer = SidebarRenderer()
        background = UIUtil.getPanelBackground()
    }

    private val htmlPane = JEditorPane().apply {
        isEditable = false
        contentType = "text/html"
        editorKit = HTMLEditorKit()
        background = UIUtil.getEditorPaneBackground()
        border = JBUI.Borders.empty()
    }

    private val contentScroll = ScrollPaneFactory.createScrollPane(
        htmlPane,
        ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
        ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
    ).apply {
        border = JBUI.Borders.empty()
    }

    private val quickActionButton = JButton().apply {
        isFocusable = false
        isVisible = false
    }

    private val prevButton = JButton("Previous", AllIcons.Actions.Back).apply {
        isFocusable = false
    }

    private val nextButton = JButton("Next", AllIcons.Actions.Forward).apply {
        isFocusable = false
    }

    private val countLabel = JBLabel().apply {
        foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
        font = JBFont.small()
    }

    private val topicCountLabel = JBLabel().apply {
        foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
        font = JBFont.small()
        border = JBUI.Borders.empty(0, 10, 6, 10)
    }

    private var visibleTopics: List<HelpTopic> = HELP_TOPICS
    private var selectedTopic: HelpTopic = HELP_TOPICS.first()
    private var updatingList = false

    private val topicListener: (String) -> Unit = { id ->
        SwingUtilities.invokeLater { selectTopicById(id) }
    }

    private val root: JComponent = buildUi()

    init {
        populateList(HELP_TOPICS, preserveSelection = false)
        val pending = HelpFiles.getInstance().consumePendingTopicId()
        selectTopicById(pending ?: HELP_TOPICS.first().id)
        HelpFiles.getInstance().addTopicListener(topicListener)
        wireEvents()
    }

    private fun buildUi(): JComponent {
        val leftHeader = JPanel(BorderLayout()).apply {
            background = UIUtil.getPanelBackground()
            val title = JBLabel("My Air Help", AllIcons.Actions.Help, JBLabel.LEFT).apply {
                font = JBFont.h3().asBold()
                border = JBUI.Borders.empty(10, 10, 2, 10)
            }
            add(title, BorderLayout.NORTH)
            add(searchField, BorderLayout.CENTER)
            add(topicCountLabel, BorderLayout.SOUTH)
            border = JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0)
        }

        val listScroll = ScrollPaneFactory.createScrollPane(
            topicList,
            ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
            ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
        ).apply {
            border = JBUI.Borders.empty()
        }

        val leftPanel = JPanel(BorderLayout()).apply {
            background = UIUtil.getPanelBackground()
            add(leftHeader, BorderLayout.NORTH)
            add(listScroll, BorderLayout.CENTER)
        }

        val topBar = JPanel(BorderLayout()).apply {
            background = UIUtil.getPanelBackground()
            border = JBUI.Borders.compound(
                JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0),
                JBUI.Borders.empty(6, 12),
            )
            add(countLabel, BorderLayout.WEST)
            val rightButtons = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
                isOpaque = false
                add(quickActionButton)
            }
            add(rightButtons, BorderLayout.EAST)
        }

        val bottomBar = JPanel(BorderLayout()).apply {
            background = UIUtil.getPanelBackground()
            border = JBUI.Borders.compound(
                JBUI.Borders.customLine(JBColor.border(), 1, 0, 0, 0),
                JBUI.Borders.empty(6, 12),
            )
            val navPanel = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
                isOpaque = false
                add(prevButton)
                add(nextButton)
            }
            add(navPanel, BorderLayout.WEST)
        }

        val rightPanel = JPanel(BorderLayout()).apply {
            background = UIUtil.getEditorPaneBackground()
            add(topBar, BorderLayout.NORTH)
            add(contentScroll, BorderLayout.CENTER)
            add(bottomBar, BorderLayout.SOUTH)
        }

        return OnePixelSplitter(false, 0.27f).apply {
            firstComponent = leftPanel
            secondComponent = rightPanel
            setHonorComponentsMinimumSize(true)
        }
    }

    private fun wireEvents() {
        searchField.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = applyFilter()
            override fun removeUpdate(e: DocumentEvent?) = applyFilter()
            override fun changedUpdate(e: DocumentEvent?) = applyFilter()
        })

        topicList.addListSelectionListener { e ->
            if (e.valueIsAdjusting || updatingList) return@addListSelectionListener
            val entry = topicList.selectedValue ?: return@addListSelectionListener
            when (entry) {
                is SidebarEntry.Item -> renderTopic(entry.topic)
                is SidebarEntry.Header -> {
                    // Clicking a category header jumps to the first topic under it.
                    val idx = topicList.selectedIndex
                    val next = (idx + 1 until listModel.size())
                        .asSequence()
                        .map { listModel.getElementAt(it) }
                        .filterIsInstance<SidebarEntry.Item>()
                        .firstOrNull()
                    if (next != null) {
                        selectEntry(next.topic.id)
                    }
                }
            }
        }

        prevButton.addActionListener { stepTopic(-1) }
        nextButton.addActionListener { stepTopic(1) }

        quickActionButton.addActionListener {
            when (selectedTopic.actionLink) {
                HelpQuickAction.OPEN_SETTINGS -> ShowSettingsUtil.getInstance().showSettingsDialog(project, MyAirConfigurable::class.java)
                HelpQuickAction.OPEN_DASHBOARD -> openSingleTab(DashboardFiles.getInstance().file, project)
                HelpQuickAction.OPEN_WORKTREES -> openWorktreesManager(project)
                HelpQuickAction.OPEN_SCHEDULED -> openScheduledTasks(project)
                null -> Unit
            }
        }
    }

    private fun applyFilter() {
        val filtered = filterHelpTopics(searchField.text)
        populateList(filtered, preserveSelection = true)
    }

    private fun populateList(topics: List<HelpTopic>, preserveSelection: Boolean) {
        updatingList = true
        try {
            visibleTopics = topics
            listModel.clear()
            for ((category, items) in groupHelpTopics(topics)) {
                listModel.addElement(SidebarEntry.Header(category))
                items.forEach { listModel.addElement(SidebarEntry.Item(it)) }
            }
            topicCountLabel.text = if (topics.size == HELP_TOPICS.size) {
                "${HELP_TOPICS.size} topics in ${HelpCategory.entries.size} sections"
            } else {
                "Showing ${topics.size} of ${HELP_TOPICS.size} topics"
            }
            if (topics.isEmpty()) {
                renderEmpty()
            } else {
                val target = if (preserveSelection && topics.any { it.id == selectedTopic.id }) {
                    selectedTopic
                } else {
                    topics.first()
                }
                selectEntry(target.id)
                renderTopic(target)
            }
        } finally {
            updatingList = false
        }
    }

    private fun selectTopicById(id: String) {
        val topic = HELP_TOPICS.firstOrNull { it.id == id } ?: return
        if (visibleTopics.none { it.id == id }) {
            searchField.text = ""
            populateList(HELP_TOPICS, preserveSelection = false)
        }
        selectEntry(topic.id)
        renderTopic(topic)
    }

    private fun selectEntry(topicId: String) {
        val idx = (0 until listModel.size()).firstOrNull { i ->
            val entry = listModel.getElementAt(i)
            entry is SidebarEntry.Item && entry.topic.id == topicId
        } ?: return
        updatingList = true
        try {
            topicList.selectedIndex = idx
            topicList.ensureIndexIsVisible(idx)
        } finally {
            updatingList = false
        }
    }

    private fun stepTopic(delta: Int) {
        val idx = visibleTopics.indexOfFirst { it.id == selectedTopic.id }
        if (idx < 0) return
        val next = visibleTopics.getOrNull(idx + delta) ?: return
        selectEntry(next.id)
        renderTopic(next)
    }

    private fun renderTopic(topic: HelpTopic) {
        selectedTopic = topic
        val colors = currentHelpColors()
        htmlPane.background = UIUtil.getEditorPaneBackground()
        htmlPane.text = helpTopicHtml(topic, colors)
        htmlPane.caretPosition = 0

        val idx = visibleTopics.indexOfFirst { it.id == topic.id }
        countLabel.text = if (idx >= 0) "Topic ${idx + 1} / ${visibleTopics.size}" else ""
        prevButton.isEnabled = idx > 0
        nextButton.isEnabled = idx in 0 until visibleTopics.lastIndex

        val action = topic.actionLink
        quickActionButton.isVisible = action != null
        if (action != null) {
            quickActionButton.text = action.label
        }
    }

    private fun renderEmpty() {
        val colors = currentHelpColors()
        htmlPane.text = """
            <html><body style="font-family:sans-serif;font-size:13px;color:${colors.muted};background:${colors.background};margin:24px;">
              <h2 style="color:${colors.foreground};">No results</h2>
              <p>No topics matched your query. Clear the filter to browse all sections.</p>
            </body></html>
        """.trimIndent()
        countLabel.text = "0 results"
        quickActionButton.isVisible = false
        prevButton.isEnabled = false
        nextButton.isEnabled = false
    }

    private fun currentHelpColors(): HelpColors {
        val bg = UIUtil.getEditorPaneBackground()
        val fg = UIUtil.getLabelForeground()
        val muted = JBUI.CurrentTheme.ContextHelp.FOREGROUND
        val border = JBColor.border()
        val codeBg = JBColor(0xE8EBF0, 0x32353B)
        val cardBg = JBColor(0xF5F7FA, 0x2B2E33)
        val tableHeaderBg = JBColor(0xEDF0F5, 0x31343A)
        val accent = JBUI.CurrentTheme.Link.Foreground.ENABLED
        return HelpColors(
            background = hex(bg),
            foreground = hex(fg),
            muted = hex(muted),
            accent = hex(accent),
            cardBg = hex(cardBg),
            border = hex(border),
            codeBg = hex(codeBg),
            tableHeaderBg = hex(tableHeaderBg),
        )
    }

    private fun hex(color: Color) = "#" + ColorUtil.toHex(color)

    override fun getComponent(): JComponent = root
    override fun getPreferredFocusedComponent(): JComponent = searchField.textEditor
    override fun getName() = "My Air Help"
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = true
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun getFile(): VirtualFile = file

    override fun dispose() {
        HelpFiles.getInstance().removeTopicListener(topicListener)
    }

    private class SidebarRenderer : ListCellRenderer<SidebarEntry> {
        private val headerLabel = JBLabel().apply {
            font = JBFont.small().asBold()
            foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
            border = JBUI.Borders.empty(10, 10, 3, 8)
            isOpaque = true
        }
        private val itemLabel = JBLabel().apply {
            font = JBFont.regular()
            border = JBUI.Borders.empty(4, 18, 4, 8)
            isOpaque = true
        }

        override fun getListCellRendererComponent(
            list: JList<out SidebarEntry>,
            value: SidebarEntry?,
            index: Int,
            isSelected: Boolean,
            cellHasFocus: Boolean,
        ): Component {
            return when (value) {
                is SidebarEntry.Header -> headerLabel.apply {
                    text = value.category.label.uppercase()
                    background = list.background
                }
                is SidebarEntry.Item -> itemLabel.apply {
                    text = value.topic.title
                    toolTipText = value.topic.summary
                    background = if (isSelected) list.selectionBackground else list.background
                    foreground = if (isSelected) list.selectionForeground else UIUtil.getLabelForeground()
                }
                null -> itemLabel.apply { text = "" }
            }
        }
    }
}
