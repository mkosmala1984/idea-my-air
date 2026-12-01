package dev.myair.editor

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.ActionLink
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

const val MIN_FONT_SIZE = 8f
const val MAX_FONT_SIZE = 36f
const val FONT_SIZE_STEP = 1f

private const val CONSOLE_SAMPLE = "ABCabc0123{}[]()+-=*/_"

/** A terminal font family and size pair. */
data class FontChoice(val family: String, val size: Float)

/** A recommended console font that can be downloaded and installed automatically when not yet present. */
data class SuggestedFont(
    val name: String,
    val note: String,
    val url: String,
    val source: FontSource,
    val matchPrefix: String = name,
)

/** Curated console fonts (picking a popular static variant where a family ships many) that work well for Claude Code. */
val SUGGESTED_CONSOLE_FONTS: List<SuggestedFont> = listOf(
    SuggestedFont(
        name = "JetBrains Mono",
        note = "Crisp coding font with tall x-height and ligatures",
        url = "https://www.jetbrains.com/lp/mono/",
        source = FontSource.GitHubReleaseAsset(
            repo = "JetBrains/JetBrainsMono",
            assetPattern = Regex("JetBrainsMono-.*\\.zip", RegexOption.IGNORE_CASE),
            entryPattern = Regex("fonts/ttf/JetBrainsMono-.*\\.ttf", RegexOption.IGNORE_CASE),
        ),
    ),
    SuggestedFont(
        name = "Cascadia Code",
        note = "Microsoft terminal font with Powerline glyphs",
        url = "https://github.com/microsoft/cascadia-code/releases",
        source = FontSource.GitHubReleaseAsset(
            repo = "microsoft/cascadia-code",
            assetPattern = Regex("CascadiaCode-.*\\.zip", RegexOption.IGNORE_CASE),
            entryPattern = Regex("ttf/static/CascadiaCode-.*\\.ttf", RegexOption.IGNORE_CASE),
        ),
        matchPrefix = "Cascadia",
    ),
    SuggestedFont(
        name = "Fira Code",
        note = "Classic coding font with ligatures",
        url = "https://github.com/tonsky/FiraCode/releases",
        source = FontSource.GitHubReleaseAsset(
            repo = "tonsky/FiraCode",
            assetPattern = Regex("Fira_Code_v.*\\.zip", RegexOption.IGNORE_CASE),
            entryPattern = Regex("ttf/FiraCode-.*\\.ttf", RegexOption.IGNORE_CASE),
        ),
    ),
    SuggestedFont(
        name = "Geist Mono",
        note = "Clean geometric monospace by Vercel",
        url = "https://vercel.com/font",
        source = FontSource.GitHubReleaseAsset(
            repo = "vercel/geist-font",
            assetPattern = Regex("geist-font-.*\\.zip", RegexOption.IGNORE_CASE),
            entryPattern = Regex(".*GeistMono.*\\.ttf", RegexOption.IGNORE_CASE),
        ),
    ),
    SuggestedFont(
        name = "Commit Mono",
        note = "Neutral coding font with smart kerning",
        url = "https://commitmono.com/",
        source = FontSource.GitHubReleaseAsset(
            repo = "eigilnikolajsen/commit-mono",
            assetPattern = Regex("CommitMono-.*\\.zip", RegexOption.IGNORE_CASE),
            entryPattern = Regex(".*CommitMono.*\\.(otf|ttf)", RegexOption.IGNORE_CASE),
        ),
    ),
    SuggestedFont(
        name = "Maple Mono",
        note = "Rounded monospace with Nerd Font builds",
        url = "https://github.com/subframe7536/maple-font/releases",
        source = FontSource.GitHubReleaseAsset(
            repo = "subframe7536/maple-font",
            assetPattern = Regex("MapleMono-TTF\\.zip", RegexOption.IGNORE_CASE),
            entryPattern = Regex(".*\\.ttf", RegexOption.IGNORE_CASE),
        ),
    ),
    SuggestedFont(
        name = "Iosevka Term",
        note = "Slender monospace that fits more columns",
        url = "https://typeof.net/Iosevka/",
        source = FontSource.GitHubReleaseAsset(
            repo = "be5invis/Iosevka",
            assetPattern = Regex("PkgTTF-IosevkaTerm-.*\\.zip", RegexOption.IGNORE_CASE),
            entryPattern = Regex(".*IosevkaTerm-(Regular|Bold|Italic|BoldItalic)\\.ttf", RegexOption.IGNORE_CASE),
        ),
        matchPrefix = "Iosevka",
    ),
    SuggestedFont(
        name = "Monaspace Neon",
        note = "GitHub's neo-grotesque coding font",
        url = "https://monaspace.githubnext.com/",
        source = FontSource.GitHubReleaseAsset(
            repo = "githubnext/monaspace",
            assetPattern = Regex("monaspace-static-.*\\.zip", RegexOption.IGNORE_CASE),
            entryPattern = Regex(".*MonaspaceNeon.*\\.(otf|ttf)", RegexOption.IGNORE_CASE),
        ),
        matchPrefix = "Monaspace",
    ),
    SuggestedFont(
        name = "IBM Plex Mono",
        note = "Editorial monospace with distinct glyphs",
        url = "https://github.com/IBM/plex/releases",
        source = FontSource.GitHubReleaseAsset(
            repo = "IBM/plex",
            assetPattern = Regex("(ibm-plex-mono|TrueType)\\.zip", RegexOption.IGNORE_CASE),
            entryPattern = Regex(".*IBMPlexMono.*\\.(ttf|otf)", RegexOption.IGNORE_CASE),
        ),
    ),
    SuggestedFont(
        name = "MesloLGS Nerd Font",
        note = "Popular Nerd Font patched with terminal icons",
        url = "https://www.nerdfonts.com/font-downloads",
        source = FontSource.DirectZip(
            url = "https://github.com/ryanoasis/nerd-fonts/releases/latest/download/Meslo.zip",
            entryPattern = Regex("MesloLGSNerdFont-.*\\.ttf", RegexOption.IGNORE_CASE),
        ),
        matchPrefix = "Meslo",
    ),
)

/** Returns [suggested] fonts not already present among [installed] font family names. */
fun missingSuggestedFonts(
    installed: Collection<String>,
    suggested: List<SuggestedFont> = SUGGESTED_CONSOLE_FONTS,
): List<SuggestedFont> = suggested.filter { candidate ->
    installed.none { it.contains(candidate.matchPrefix, ignoreCase = true) }
}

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

/** Installed monospaced font families capable of displaying standard ASCII console characters, plus fonts installed this run. */
private fun installedConsoleFonts(currentFamily: String): List<String> {
    val merged = LinkedHashSet<String>()
    val fromSystem = FontInfo.getAll(false)
        .filter { it.isMonospaced && it.font.canDisplayUpTo(CONSOLE_SAMPLE) == -1 }
        .map { it.toString() }
    merged.addAll(fromSystem)
    merged.addAll(sessionInstalledFonts)
    val sorted = merged.sortedWith(String.CASE_INSENSITIVE_ORDER)
    return if (currentFamily.isNotBlank() && sorted.none { it.equals(currentFamily, ignoreCase = true) }) {
        listOf(currentFamily) + sorted
    } else {
        sorted
    }
}

/** Opens a lightweight non-modal popup for live terminal font and size switching and one-click font installation. */
fun showSessionFontPopup(anchor: Component?, dataContext: DataContext? = null, project: Project? = null) {
    val session = FontSession(currentTerminalFont())
    var allFonts = installedConsoleFonts(session.initial.family)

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
        textEditor.emptyText.text = "Filter console fonts..."
    }

    val suggestedContainer = JPanel(BorderLayout()).apply { isOpaque = false }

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

    lateinit var rebuildSuggested: () -> Unit

    fun startInstall(font: SuggestedFont, link: ActionLink) {
        link.isEnabled = false
        link.text = "Installing ${font.name}..."
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Installing ${font.name}", false) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    val result = downloadAndInstallFont(font) { indicator.text = it }
                    ApplicationManager.getApplication().invokeLater {
                        allFonts = installedConsoleFonts(result.primaryFamily)
                        applyTerminalFont(session.withFamily(result.primaryFamily))
                        refillFontList()
                        syncUi()
                        rebuildSuggested()
                        NotificationGroupManager.getInstance().getNotificationGroup("My Air")
                            .createNotification(
                                "Installed ${font.name} (${result.files.size} files) and applied '${result.primaryFamily}'.",
                                NotificationType.INFORMATION,
                            ).notify(project)
                    }
                } catch (t: Throwable) {
                    ApplicationManager.getApplication().invokeLater {
                        link.isEnabled = true
                        link.text = font.name
                        NotificationGroupManager.getInstance().getNotificationGroup("My Air")
                            .createNotification(
                                "Could not install ${font.name}: ${t.message ?: t.javaClass.simpleName}",
                                NotificationType.WARNING,
                            )
                            .addAction(NotificationAction.createSimple("Open Download Page") { BrowserUtil.browse(font.url) })
                            .notify(project)
                    }
                }
            }
        })
    }

    rebuildSuggested = {
        suggestedContainer.removeAll()
        val missing = missingSuggestedFonts(allFonts)
        suggestedContainer.isVisible = missing.isNotEmpty()
        if (missing.isNotEmpty()) {
            suggestedContainer.border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()), JBUI.Borders.empty(6, 0, 4, 0))
            suggestedContainer.add(JBLabel("Install console fonts (applies immediately):").apply {
                foreground = JBColor.GRAY
                font = JBFont.small()
                border = JBUI.Borders.emptyBottom(4)
            }, BorderLayout.NORTH)
            val rows = JPanel().apply {
                isOpaque = false
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                for (font in missing) {
                    val row = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                        isOpaque = false
                        border = JBUI.Borders.empty(1, 0)
                        lateinit var installLink: ActionLink
                        installLink = ActionLink(font.name) { startInstall(font, installLink) }.apply {
                            icon = AllIcons.Actions.Download
                            toolTipText = "Download and install ${font.name}: ${font.note}"
                        }
                        val openLink = ActionLink("") { BrowserUtil.browse(font.url) }.apply {
                            icon = AllIcons.Ide.External_link_arrow
                            toolTipText = "Open ${font.url}"
                        }
                        add(installLink, BorderLayout.WEST)
                        add(openLink, BorderLayout.EAST)
                    }
                    add(row)
                }
            }
            val scroll = JBScrollPane(rows).apply {
                border = JBUI.Borders.empty()
                viewport.isOpaque = false
                isOpaque = false
                preferredSize = JBUI.size(300, minOf(missing.size * 22 + 4, 110))
            }
            suggestedContainer.add(scroll, BorderLayout.CENTER)
        }
        suggestedContainer.revalidate()
        suggestedContainer.repaint()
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
    rebuildSuggested()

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
        add(JBScrollPane(fontList).apply { preferredSize = JBUI.size(300, 210) }, BorderLayout.CENTER)
    }
    val bottom = JPanel().apply {
        isOpaque = false
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        add(suggestedContainer)
        add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
            isOpaque = false
            border = JBUI.Borders.emptyTop(2)
            add(JBLabel("Before: ${session.initial.family} ${formatFontSize(session.initial.size)}").apply {
                foreground = JBColor.GRAY
                font = JBFont.small()
            })
        })
    }
    val root = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
        border = JBUI.Borders.empty(8)
        add(topRow, BorderLayout.NORTH)
        add(center, BorderLayout.CENTER)
        add(bottom, BorderLayout.SOUTH)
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
        showSessionFontPopup(e.inputEvent?.component, e.dataContext, e.project)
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
        showSessionFontPopup(e.inputEvent?.component, e.dataContext, e.project)
    }
}
