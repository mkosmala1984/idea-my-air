package dev.myair.editor

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.FontInfo
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.myair.MyAirSettings
import dev.myair.sessioninput.showAppearancePopup
import org.jetbrains.plugins.terminal.TerminalColumnSpacing
import org.jetbrains.plugins.terminal.TerminalFontSettingsService
import org.jetbrains.plugins.terminal.TerminalFontSize
import org.jetbrains.plugins.terminal.TerminalFontSizeProviderImpl
import org.jetbrains.plugins.terminal.TerminalLineSpacing
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.Font
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.util.Locale
import javax.swing.BoxLayout
import javax.swing.DefaultListCellRenderer
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.ListSelectionModel
import javax.swing.SpinnerNumberModel
import javax.swing.event.DocumentEvent
import kotlin.math.roundToInt

const val MIN_FONT_SIZE = 8f
const val MAX_FONT_SIZE = 36f
const val FONT_SIZE_STEP = 1f

const val MIN_SPACING = 0.6f
const val MAX_SPACING = 3.0f
const val SPACING_STEP = 0.05f
const val DEFAULT_LINE_SPACING = 1.2f
const val DEFAULT_COLUMN_SPACING = 1.0f

private const val CONSOLE_SAMPLE = "ABCabc0123{}[]()+-=*/_"

/** A terminal font family, size, line spacing, and column spacing configuration. */
data class FontChoice(
    val family: String,
    val size: Float,
    val lineSpacing: Float = DEFAULT_LINE_SPACING,
    val columnSpacing: Float = DEFAULT_COLUMN_SPACING,
)

/** Clamps [size] to the supported terminal font size range ([MIN_FONT_SIZE]..[MAX_FONT_SIZE]). */
fun clampFontSize(size: Float): Float = size.coerceIn(MIN_FONT_SIZE, MAX_FONT_SIZE)

/** Adds [delta] to [size] and clamps the result to [MIN_FONT_SIZE]..[MAX_FONT_SIZE]. */
fun stepFontSize(size: Float, delta: Float): Float = clampFontSize(size + delta)

/** Clamps line or column spacing to [MIN_SPACING]..[MAX_SPACING], rounded to 2 decimal places. */
fun clampSpacing(value: Float): Float = ((value.coerceIn(MIN_SPACING, MAX_SPACING)) * 100f).roundToInt() / 100f

/** Adds [delta] to a spacing value and clamps/rounds it. */
fun stepSpacing(value: Float, delta: Float): Float = clampSpacing(value + delta)

/** Formats a font size without a trailing `.0` for whole numbers (e.g. `13`, `13.5`). */
fun formatFontSize(size: Float): String {
    val rounded = size.toInt()
    return if (size == rounded.toFloat()) rounded.toString() else size.toString()
}

/** Formats a line/column spacing value with up to 2 decimals (e.g. `1.0`, `1.2`, `0.95`). */
fun formatSpacing(value: Float): String = String.format(Locale.ROOT, "%.2f", clampSpacing(value)).trimEnd('0').let {
    if (it.endsWith('.')) "${it}0" else it
}

/** Filters [fonts] by a case-insensitive substring match on the trimmed [query]. */
fun filterFonts(fonts: List<String>, query: String): List<String> {
    val needle = query.trim()
    if (needle.isEmpty()) return fonts
    return fonts.filter { it.contains(needle, ignoreCase = true) }
}

/** Tracks live font and spacing adjustments while the popup is open, with one-click revert to [initial]. */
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

    fun withLineSpacing(spacing: Float): FontChoice {
        current = current.copy(lineSpacing = clampSpacing(spacing))
        return current
    }

    fun stepLineSpacing(delta: Float): FontChoice = withLineSpacing(stepSpacing(current.lineSpacing, delta))

    fun withColumnSpacing(spacing: Float): FontChoice {
        current = current.copy(columnSpacing = clampSpacing(spacing))
        return current
    }

    fun stepColumnSpacing(delta: Float): FontChoice = withColumnSpacing(stepSpacing(current.columnSpacing, delta))

    fun revert(): FontChoice {
        current = initial
        return current
    }
}

/** Reads the IDE's current terminal font family, size, line spacing, and column spacing from [TerminalFontSettingsService]. */
fun currentTerminalFont(): FontChoice {
    val settings = TerminalFontSettingsService.getInstance().getSettings()
    return FontChoice(
        family = settings.fontFamily,
        size = settings.fontSize.floatValue,
        lineSpacing = clampSpacing(settings.lineSpacing.floatValue),
        columnSpacing = clampSpacing(settings.columnSpacing.floatValue),
    )
}

/** Applies [choice] to [TerminalFontSettingsService] and clears any temporary Ctrl+Wheel zoom override. */
fun applyTerminalFont(choice: FontChoice) {
    val service = TerminalFontSettingsService.getInstance()
    val updated = service.getSettings().copy(
        fontFamily = choice.family,
        fontSize = TerminalFontSize.ofFloat(clampFontSize(choice.size)),
        lineSpacing = TerminalLineSpacing.ofFloat(clampSpacing(choice.lineSpacing)),
        columnSpacing = TerminalColumnSpacing.ofFloat(clampSpacing(choice.columnSpacing)),
    )
    service.setSettings(updated)
    TerminalFontSizeProviderImpl.getInstance().resetFontSize()
}

/**
 * Installed font families capable of displaying standard ASCII characters.
 * When [monospacedOnly] is true, keeps only monospaced console fonts.
 */
private fun installedFonts(currentFamily: String, monospacedOnly: Boolean): List<String> {
    val sorted = FontInfo.getAll(false)
        .filter { (!monospacedOnly || it.isMonospaced) && it.font.canDisplayUpTo(CONSOLE_SAMPLE) == -1 }
        .map { it.toString() }
        .distinct()
        .sortedWith(String.CASE_INSENSITIVE_ORDER)
    return if (currentFamily.isNotBlank() && sorted.none { it.equals(currentFamily, ignoreCase = true) }) {
        listOf(currentFamily) + sorted
    } else {
        sorted
    }
}

/** Opens a lightweight non-modal popup for live terminal font, size, and line/column spacing switching. */
fun showSessionFontPopup(anchor: Component?, dataContext: DataContext? = null) {
    val session = FontSession(currentTerminalFont())
    var showAllFonts = false
    var allFonts = installedFonts(session.initial.family, monospacedOnly = true)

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
    val sizeSpinner = JSpinner(sizeModel).apply { preferredSize = JBUI.size(60, preferredSize.height) }
    val decreaseSize = JButton("-").apply { margin = JBUI.insets(1, 6); toolTipText = "Decrease font size" }
    val increaseSize = JButton("+").apply { margin = JBUI.insets(1, 6); toolTipText = "Increase font size" }

    val lineModel = SpinnerNumberModel(
        session.current.lineSpacing.toDouble().coerceIn(MIN_SPACING.toDouble(), MAX_SPACING.toDouble()),
        MIN_SPACING.toDouble(),
        MAX_SPACING.toDouble(),
        SPACING_STEP.toDouble(),
    )
    val lineSpinner = JSpinner(lineModel).apply {
        editor = JSpinner.NumberEditor(this, "0.00")
        preferredSize = JBUI.size(58, preferredSize.height)
    }
    val decreaseLine = JButton("-").apply { margin = JBUI.insets(1, 4); toolTipText = "Decrease line spacing" }
    val increaseLine = JButton("+").apply { margin = JBUI.insets(1, 4); toolTipText = "Increase line spacing" }

    val colModel = SpinnerNumberModel(
        session.current.columnSpacing.toDouble().coerceIn(MIN_SPACING.toDouble(), MAX_SPACING.toDouble()),
        MIN_SPACING.toDouble(),
        MAX_SPACING.toDouble(),
        SPACING_STEP.toDouble(),
    )
    val colSpinner = JSpinner(colModel).apply {
        editor = JSpinner.NumberEditor(this, "0.00")
        preferredSize = JBUI.size(58, preferredSize.height)
    }
    val decreaseCol = JButton("-").apply { margin = JBUI.insets(1, 4); toolTipText = "Decrease column spacing" }
    val increaseCol = JButton("+").apply { margin = JBUI.insets(1, 4); toolTipText = "Increase column spacing" }

    val beforeText = "${session.initial.family} ${formatFontSize(session.initial.size)} · L:${formatSpacing(session.initial.lineSpacing)} C:${formatSpacing(session.initial.columnSpacing)}"
    val revertButton = JButton("Revert").apply {
        isEnabled = false
        margin = JBUI.insets(1, 8)
        toolTipText = "Revert to $beforeText"
    }

    val searchField = SearchTextField(false).apply {
        textEditor.emptyText.text = "Filter console fonts..."
    }
    val allFontsCheckbox = JBCheckBox("All fonts", false).apply {
        isOpaque = false
        toolTipText = "Include proportional (non-monospaced) fonts such as Google Sans or Inter"
    }

    fun selectCurrentFontInList() {
        val index = (0 until listModel.size()).firstOrNull { listModel.getElementAt(it).equals(session.current.family, ignoreCase = true) }
        if (index != null) {
            fontList.selectedIndex = index
            fontList.ensureIndexIsVisible(index)
        } else {
            fontList.clearSelection()
        }
    }

    fun refillFontList() {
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

    fun syncUi() {
        syncing = true
        try {
            sizeModel.value = session.current.size.toDouble()
            lineModel.value = session.current.lineSpacing.toDouble()
            colModel.value = session.current.columnSpacing.toDouble()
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

    decreaseSize.addActionListener { applyAndSync(session.stepSize(-FONT_SIZE_STEP)) }
    increaseSize.addActionListener { applyAndSync(session.stepSize(FONT_SIZE_STEP)) }
    sizeSpinner.addChangeListener {
        if (syncing) return@addChangeListener
        val next = sizeModel.number?.toFloat() ?: return@addChangeListener
        applyAndSync(session.withSize(next))
    }

    decreaseLine.addActionListener { applyAndSync(session.stepLineSpacing(-SPACING_STEP)) }
    increaseLine.addActionListener { applyAndSync(session.stepLineSpacing(SPACING_STEP)) }
    lineSpinner.addChangeListener {
        if (syncing) return@addChangeListener
        val next = lineModel.number?.toFloat() ?: return@addChangeListener
        applyAndSync(session.withLineSpacing(next))
    }

    decreaseCol.addActionListener { applyAndSync(session.stepColumnSpacing(-SPACING_STEP)) }
    increaseCol.addActionListener { applyAndSync(session.stepColumnSpacing(SPACING_STEP)) }
    colSpinner.addChangeListener {
        if (syncing) return@addChangeListener
        val next = colModel.number?.toFloat() ?: return@addChangeListener
        applyAndSync(session.withColumnSpacing(next))
    }

    revertButton.addActionListener { applyAndSync(session.revert()) }

    allFontsCheckbox.addActionListener {
        showAllFonts = allFontsCheckbox.isSelected
        searchField.textEditor.emptyText.text = if (showAllFonts) "Filter all fonts..." else "Filter console fonts..."
        allFonts = installedFonts(session.current.family, monospacedOnly = !showAllFonts)
        refillFontList()
    }

    fontList.addListSelectionListener { e ->
        if (syncing || e.valueIsAdjusting) return@addListSelectionListener
        val selected = fontList.selectedValue ?: return@addListSelectionListener
        if (selected != session.current.family) {
            applyTerminalFont(session.withFamily(selected))
            revertButton.isEnabled = session.isModified
        }
    }

    searchField.addDocumentListener(object : DocumentAdapter() {
        override fun textChanged(e: DocumentEvent) = refillFontList()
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

    val sizeRow = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        isOpaque = false
        add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
            isOpaque = false
            add(JBLabel("Size:"))
            add(decreaseSize)
            add(sizeSpinner)
            add(increaseSize)
        }, BorderLayout.WEST)
        add(revertButton, BorderLayout.EAST)
    }
    val spacingRow = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
        isOpaque = false
        add(JBLabel("Line:"))
        add(decreaseLine)
        add(lineSpinner)
        add(increaseLine)
        add(JBLabel("Col:").apply { border = JBUI.Borders.emptyLeft(6) })
        add(decreaseCol)
        add(colSpinner)
        add(increaseCol)
    }
    val topControls = JPanel().apply {
        isOpaque = false
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        add(sizeRow)
        add(spacingRow.apply { border = JBUI.Borders.emptyTop(4) })
    }
    val filterRow = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
        isOpaque = false
        add(searchField, BorderLayout.CENTER)
        add(allFontsCheckbox, BorderLayout.EAST)
    }
    val center = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
        isOpaque = false
        add(filterRow, BorderLayout.NORTH)
        add(JBScrollPane(fontList).apply { preferredSize = JBUI.size(340, 220) }, BorderLayout.CENTER)
    }
    val footer = JBLabel("Before: $beforeText").apply {
        foreground = JBColor.GRAY
        font = JBFont.small()
    }
    val root = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
        border = JBUI.Borders.empty(8)
        add(topControls, BorderLayout.NORTH)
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

private const val APPEARANCE = "Session View Appearance..."
private const val APPEARANCE_DESCRIPTION = "Change the font, the look of your messages and the width of every session view"

/** Header button in a session tab: the font of the terminal, or of a thread everything about its look, both with live preview. */
internal class SessionFontHeaderAction(private val pane: SessionPane) :
    DumbAwareAction("Terminal Font", "Change terminal font family, size and spacing with live preview", AllIcons.Actions.MatchCase) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.text = if (pane.showsThread) APPEARANCE else "Terminal Font"
        if (pane.showsThread) {
            e.presentation.description = APPEARANCE_DESCRIPTION
            return
        }
        val current = currentTerminalFont()
        e.presentation.description = "Terminal font: ${current.family} ${formatFontSize(current.size)} (click to change)"
    }

    override fun actionPerformed(e: AnActionEvent) {
        if (pane.showsThread) showAppearancePopup(e.inputEvent?.component ?: pane.component)
        else showSessionFontPopup(e.inputEvent?.component, e.dataContext)
    }
}

/** Shows claude's work in every session view, or hides it: for a moment and back, without the look's popup. */
class ShowWorkAction : DumbAwareToggleAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        super.update(e)
        e.presentation.isVisible = sessionPaneOf(e)?.showsThread == true
        // The defaults stand in for a look that cannot be read; saving a change of them would lose what the user had.
        e.presentation.isEnabled = e.presentation.isVisible && MyAirSettings.getInstance().appearanceProblem == null
    }

    override fun isSelected(e: AnActionEvent) = MyAirSettings.getInstance().appearance.showWork

    override fun setSelected(e: AnActionEvent, state: Boolean) = MyAirSettings.getInstance().run { saveAppearance(appearance.copy(showWork = state)) }
}

/** As the header's button, from any session, plan, review or canvas tab's menu or ToolsMenu. */
class SessionFontPopupAction :
    DumbAwareAction("Terminal Font...", "Change terminal font family, size and spacing with live preview", AllIcons.Actions.MatchCase) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val pane = sessionPaneOf(e)
        e.presentation.isEnabledAndVisible = pane != null
        e.presentation.text = if (pane?.showsThread == true) APPEARANCE else "Terminal Font..."
        e.presentation.description = if (pane?.showsThread == true) APPEARANCE_DESCRIPTION else templatePresentation.description
    }

    override fun actionPerformed(e: AnActionEvent) {
        val pane = sessionPaneOf(e)
        if (pane?.showsThread == true) return showAppearancePopup(pane.component)
        showSessionFontPopup(e.inputEvent?.component, e.dataContext)
    }
}
