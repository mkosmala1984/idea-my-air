package dev.myair.editor

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.FontInfo
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import org.jetbrains.plugins.terminal.TerminalFontSettingsService
import org.jetbrains.plugins.terminal.TerminalFontSize
import org.jetbrains.plugins.terminal.TerminalFontSizeProviderImpl
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.Font
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.DefaultListCellRenderer
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.ListSelectionModel
import javax.swing.SpinnerNumberModel
import javax.swing.event.DocumentEvent

const val MIN_FONT_SIZE = 8f
const val MAX_FONT_SIZE = 36f
const val FONT_SIZE_STEP = 1f

/** A terminal font family and size pair. */
data class FontChoice(val family: String, val size: Float)

/** Clamps [size] to the supported terminal font size range ([MIN_FONT_SIZE]..[MAX_FONT_SIZE]). */
fun clampFontSize(size: Float): Float = size.coerceIn(MIN_FONT_SIZE, MAX_FONT_SIZE)

/** Adds [delta] to [size] and clamps the result to [MIN_FONT_SIZE]..[MAX_FONT_SIZE]. */
fun stepFontSize(size: Float, delta: Float): Float = clampFontSize(size + delta)

/** Formats a font size without a trailing `.0` for whole numbers (e.g. `13`, `13.5`). */
fun formatFontSize(size: Float): String {
    val rounded = size.toInt()
    return if (size == rounded.toFloat()) rounded.toString() else size.toString()
}

/** Filters [fonts] by a case-insensitive substring match on the trimmed [query]. */
fun filterFonts(fonts: List<String>, query: String): List<String> {
    val needle = query.trim()
    if (needle.isEmpty()) return fonts
    return fonts.filter { it.contains(needle, ignoreCase = true) }
}

/** Tracks live font adjustments made while the font popup is open, with one-click revert to [initial]. */
class FontSession(val initial: FontChoice) {
    var current: FontChoice = initial
        private set

    val isModified: Boolean get() = current != initial

    fun withFamily(family: String): FontChoice {
        current = current.copy(family = family)
        return current
    }

    fun withSize(size: Float): FontChoice {
        current = current.copy(size = clampFontSize(size))
        return current
    }

    fun stepSize(delta: Float): FontChoice = withSize(stepFontSize(current.size, delta))

    fun revert(): FontChoice {
        current = initial
        return current
    }
}

/** Reads the IDE's current terminal font family and size from [TerminalFontSettingsService]. */
fun currentTerminalFont(): FontChoice {
    val settings = TerminalFontSettingsService.getInstance().getSettings()
    return FontChoice(settings.fontFamily, settings.fontSize.floatValue)
}

/** Applies [choice] to [TerminalFontSettingsService] and clears any temporary Ctrl+Wheel zoom override. */
fun applyTerminalFont(choice: FontChoice) {
    val service = TerminalFontSettingsService.getInstance()
    val updated = service.getSettings().copy(
        fontFamily = choice.family,
        fontSize = TerminalFontSize.ofFloat(clampFontSize(choice.size)),
    )
    service.setSettings(updated)
    TerminalFontSizeProviderImpl.getInstance().resetFontSize()
}

/** Opens a lightweight non-modal popup for live terminal font and size switching. */
fun showSessionFontPopup(anchor: Component?, dataContext: DataContext? = null) {
    val session = FontSession(currentTerminalFont())
    val allFonts = buildList {
        val monospace = FontInfo.getAll(true).map { it.toString() }
        if (session.initial.family.isNotBlank() && session.initial.family !in monospace) {
            add(session.initial.family)
        }
        addAll(monospace)
    }

    var syncing = false

    val listModel = DefaultListModel<String>().apply { allFonts.forEach(::addElement) }
    val fontList = JBList(listModel).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        visibleRowCount = 10
        cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean,
            ): Component {
                super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
                val family = value?.toString().orEmpty()
                border = JBUI.Borders.empty(3, 8)
                val baseSize = JBFont.label().size2D
                font = Font(family, Font.PLAIN, baseSize.toInt()).takeIf { it.canDisplayUpTo(family) == -1 } ?: JBFont.label()
                return this
            }
        }
    }

    val sizeModel = SpinnerNumberModel(
        session.current.size.toDouble().coerceIn(MIN_FONT_SIZE.toDouble(), MAX_FONT_SIZE.toDouble()),
        MIN_FONT_SIZE.toDouble(),
        MAX_FONT_SIZE.toDouble(),
        FONT_SIZE_STEP.toDouble(),
    )
    val sizeSpinner = JSpinner(sizeModel).apply {
        preferredSize = JBUI.size(64, preferredSize.height)
    }
    val decreaseButton = JButton("-").apply {
        margin = JBUI.insets(1, 6)
        toolTipText = "Decrease font size"
    }
    val increaseButton = JButton("+").apply {
        margin = JBUI.insets(1, 6)
        toolTipText = "Increase font size"
    }
    val revertButton = JButton("Revert").apply {
        isEnabled = false
        margin = JBUI.insets(1, 8)
        toolTipText = "Revert to ${session.initial.family} ${formatFontSize(session.initial.size)}"
    }

    val searchField = SearchTextField(false).apply {
        textEditor.emptyText.text = "Filter monospace fonts..."
    }

    fun selectCurrentFontInList() {
        val index = (0 until listModel.size()).firstOrNull { listModel.getElementAt(it) == session.current.family }
        if (index != null) {
            fontList.selectedIndex = index
            fontList.ensureIndexIsVisible(index)
        } else {
            fontList.clearSelection()
        }
    }

    fun syncUi() {
        syncing = true
        try {
            sizeModel.value = session.current.size.toDouble()
            selectCurrentFontInList()
            revertButton.isEnabled = session.isModified
        } finally {
            syncing = false
        }
    }

    fun applyAndSync(choice: FontChoice) {
        applyTerminalFont(choice)
        syncUi()
    }

    decreaseButton.addActionListener { applyAndSync(session.stepSize(-FONT_SIZE_STEP)) }
    increaseButton.addActionListener { applyAndSync(session.stepSize(FONT_SIZE_STEP)) }
    sizeSpinner.addChangeListener {
        if (syncing) return@addChangeListener
        val next = (sizeModel.number?.toFloat() ?: return@addChangeListener)
        applyAndSync(session.withSize(next))
    }
    revertButton.addActionListener { applyAndSync(session.revert()) }

    fontList.addListSelectionListener { e ->
        if (syncing || e.valueIsAdjusting) return@addListSelectionListener
        val selected = fontList.selectedValue ?: return@addListSelectionListener
        if (selected != session.current.family) {
            applyTerminalFont(session.withFamily(selected))
            revertButton.isEnabled = session.isModified
        }
    }

    searchField.addDocumentListener(object : DocumentAdapter() {
        override fun textChanged(e: DocumentEvent) {
            syncing = true
            try {
                val filtered = filterFonts(allFonts, searchField.text)
                listModel.clear()
                filtered.forEach(listModel::addElement)
                selectCurrentFontInList()
            } finally {
                syncing = false
            }
        }
    })

    searchField.textEditor.addKeyListener(object : KeyAdapter() {
        override fun keyPressed(e: KeyEvent) {
            if (e.keyCode == KeyEvent.VK_DOWN && listModel.size() > 0) {
                fontList.requestFocusInWindow()
                if (fontList.selectedIndex < 0) fontList.selectedIndex = 0
                e.consume()
            }
        }
    })

    syncUi()

    val sizeControls = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
        isOpaque = false
        add(JBLabel("Size:"))
        add(decreaseButton)
        add(sizeSpinner)
        add(increaseButton)
    }
    val topRow = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        isOpaque = false
        add(sizeControls, BorderLayout.WEST)
        add(revertButton, BorderLayout.EAST)
    }
    val center = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
        isOpaque = false
        add(searchField, BorderLayout.NORTH)
        add(JBScrollPane(fontList).apply { preferredSize = JBUI.size(280, 230) }, BorderLayout.CENTER)
    }
    val footer = JBLabel("Before: ${session.initial.family} ${formatFontSize(session.initial.size)}").apply {
        foreground = JBColor.GRAY
        font = JBFont.small()
    }
    val root = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
        border = JBUI.Borders.empty(8)
        add(topRow, BorderLayout.NORTH)
        add(center, BorderLayout.CENTER)
        add(footer, BorderLayout.SOUTH)
    }

    val popup = JBPopupFactory.getInstance()
        .createComponentPopupBuilder(root, fontList)
        .setTitle("Terminal Font")
        .setRequestFocus(true)
        .setFocusable(true)
        .setMovable(true)
        .setCancelOnClickOutside(true)
        .setCancelOnOtherWindowOpen(true)
        .setCancelKeyEnabled(true)
        .createPopup()

    when {
        anchor != null && anchor.isShowing -> popup.showUnderneathOf(anchor)
        dataContext != null -> popup.showInBestPositionFor(dataContext)
        else -> popup.showInFocusCenter()
    }
}

/** Header button in a session tab to change terminal font and size with live preview. */
internal class SessionFontHeaderAction :
    DumbAwareAction("Terminal Font", "Change terminal font family and size with live preview", AllIcons.Actions.MatchCase) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val current = currentTerminalFont()
        e.presentation.description = "Terminal font: ${current.family} ${formatFontSize(current.size)} (click to change)"
    }

    override fun actionPerformed(e: AnActionEvent) {
        showSessionFontPopup(e.inputEvent?.component, e.dataContext)
    }
}

/** Opens the live terminal font popup from any session, plan, review or canvas tab's menu or ToolsMenu. */
class SessionFontPopupAction :
    DumbAwareAction("Terminal Font...", "Change terminal font family and size with live preview", AllIcons.Actions.MatchCase) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = sessionPaneOf(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        showSessionFontPopup(e.inputEvent?.component, e.dataContext)
    }
}
