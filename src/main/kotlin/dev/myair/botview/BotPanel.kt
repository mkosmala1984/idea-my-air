package dev.myair.botview

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.myair.bots.BotChanges
import dev.myair.bots.BotRunRecord
import dev.myair.bots.BotRunState
import dev.myair.bots.BotService
import dev.myair.bots.gatekeeperSummary
import dev.myair.bots.nextSlot
import dev.myair.bots.triggerScheduleText
import dev.myair.editor.BOT_ICON
import dev.myair.editor.ClaudeSessionOpener
import dev.myair.editor.NEEDS_INPUT_AMBER
import dev.myair.editor.UNREAD_BLUE
import dev.myair.service.ClaudeSessionsService
import dev.myair.store.BotConfig
import dev.myair.store.BotTrigger
import dev.myair.store.ProfileStore
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Font
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * Left side of [BotEditor]: header with status/actions and three tabs (Overview & Runs, Soul & Memory, Triggers & Settings).
 * Disk reads (`SOUL.md`, `MEMORY.md`, run records) run off the EDT and land back on it.
 */
class BotPanel(
    private val project: Project,
    private val folderId: String,
    @Suppress("unused") parent: Disposable,
) : JPanel(BorderLayout()) {
    private val bots = BotService.getInstance()
    private val sessions = ClaudeSessionsService.getInstance()
    private val zone = ZoneId.systemDefault()

    private var currentBot: BotConfig? = null
    private var loadedSoul = ""
    private var loadedMemory = ""
    private var soulDirty = false
    private var memoryDirty = false
    private var suppressDocEvents = false
    @Volatile private var readGeneration = 0

    // Header widgets
    private val titleLabel = JBLabel().apply {
        icon = BOT_ICON
        font = JBFont.h3().asBold()
    }
    private val statusLabel = JBLabel()
    private val metaLabel = JBLabel().apply { foreground = JBColor.GRAY }
    private val toggleEnabledButton = JButton("Pause")
    private val runNowButton = JButton("Run Now…", AllIcons.Actions.Execute)

    // Error banner
    private val errorArea = JBTextArea().apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        foreground = JBColor.RED
        isOpaque = false
        isVisible = false
        border = JBUI.Borders.empty(6, 10)
    }

    // Overview tab
    private val overviewTriggersPanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
    }
    private val runsModel = DefaultListModel<BotRunRecord>()
    private val runsList = JBList(runsModel).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        emptyText.text = "No runs yet. Click Run Now or wait for a scheduled trigger."
        cellRenderer = RunRenderer()
    }

    // Soul & Memory tab
    private val soulArea = JBTextArea().apply {
        lineWrap = true
        wrapStyleWord = true
        font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.scaleFontSize(12f))
        margin = JBUI.insets(6)
    }
    private val memoryArea = JBTextArea().apply {
        lineWrap = true
        wrapStyleWord = true
        font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.scaleFontSize(12f))
        margin = JBUI.insets(6)
    }
    private val saveSoulButton = JButton("Save SOUL.md").apply { isEnabled = false }
    private val saveMemoryButton = JButton("Save MEMORY.md").apply { isEnabled = false }

    // Triggers & Settings tab
    private val triggersModel = DefaultListModel<BotTrigger>()
    private val triggersList = JBList(triggersModel).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        emptyText.text = "No triggers configured."
        cellRenderer = TriggerRenderer()
    }
    private val dirField = JBTextField()
    private val modelField = JBTextField()
    private val effortField = JBTextField()
    private val profileCombo = ComboBox<String>()
    private val worktreeCheck = JBCheckBox("Run triggers in an isolated git worktree")
    private val baseField = JBTextField()
    private val allowedToolsField = JBTextField()
    private var settingsLoadedFor: BotConfig? = null

    init {
        border = JBUI.Borders.empty()
        add(buildHeader(), BorderLayout.NORTH)
        val tabs = JBTabbedPane().apply {
            addTab("Overview & Runs", buildOverviewTab())
            addTab("Soul & Memory", buildSoulMemoryTab())
            addTab("Triggers & Settings", buildTriggersSettingsTab())
        }
        add(tabs, BorderLayout.CENTER)
        wireEvents()
    }

    private fun buildHeader(): JPanel {
        val top = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(10, 12, 6, 12)
            val left = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
                isOpaque = false
                add(titleLabel)
                add(statusLabel)
            }
            val right = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
                isOpaque = false
                add(toggleEnabledButton)
                add(runNowButton)
            }
            add(left, BorderLayout.WEST)
            add(right, BorderLayout.EAST)
        }
        val sub = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(0, 14, 8, 12)
            add(metaLabel, BorderLayout.WEST)
        }
        return JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.customLineBottom(JBColor.border())
            add(top)
            add(sub)
            add(errorArea)
        }
    }

    private fun buildOverviewTab(): JPanel {
        val triggersBox = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(8, 12, 4, 12)
            add(JBLabel("Triggers").apply { font = JBFont.regular().asBold(); border = JBUI.Borders.emptyBottom(4) }, BorderLayout.NORTH)
            add(JBScrollPane(overviewTriggersPanel).apply {
                border = JBUI.Borders.empty()
                preferredSize = JBUI.size(0, 140)
            }, BorderLayout.CENTER)
        }
        val runsBox = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(4, 12, 8, 12)
            val header = JPanel(BorderLayout()).apply {
                border = JBUI.Borders.emptyBottom(4)
                add(JBLabel("Recent Runs (double-click to open session)").apply { font = JBFont.regular().asBold() }, BorderLayout.WEST)
            }
            add(header, BorderLayout.NORTH)
            add(JBScrollPane(runsList), BorderLayout.CENTER)
        }
        return JPanel(BorderLayout()).apply {
            val split = OnePixelSplitter(true, "dev.myair.botView.overviewSplit", 0.34f).apply {
                firstComponent = triggersBox
                secondComponent = runsBox
            }
            add(split, BorderLayout.CENTER)
        }
    }

    private fun buildSoulMemoryTab(): JPanel {
        val soulPane = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(8, 12, 4, 12)
            val bar = JPanel(BorderLayout()).apply {
                border = JBUI.Borders.emptyBottom(4)
                add(JBLabel("SOUL.md — Role, rules & boundaries").apply { font = JBFont.regular().asBold() }, BorderLayout.WEST)
                val actions = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                    isOpaque = false
                    add(JButton("Open File").apply { addActionListener { openNioFile(bots.soulFile(folderId)) } })
                    add(saveSoulButton)
                }
                add(actions, BorderLayout.EAST)
            }
            add(bar, BorderLayout.NORTH)
            add(JBScrollPane(soulArea), BorderLayout.CENTER)
        }
        val memoryPane = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(4, 12, 8, 12)
            val bar = JPanel(BorderLayout()).apply {
                border = JBUI.Borders.emptyBottom(4)
                add(JBLabel("MEMORY.md — Persistent memory (snapshotted on update)").apply { font = JBFont.regular().asBold() }, BorderLayout.WEST)
                val actions = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                    isOpaque = false
                    add(JButton("Open File").apply { addActionListener { openNioFile(bots.memoryFile(folderId)) } })
                    add(saveMemoryButton)
                }
                add(actions, BorderLayout.EAST)
            }
            add(bar, BorderLayout.NORTH)
            add(JBScrollPane(memoryArea), BorderLayout.CENTER)
        }
        return JPanel(BorderLayout()).apply {
            val split = OnePixelSplitter(true, "dev.myair.botView.soulMemorySplit", 0.5f).apply {
                firstComponent = soulPane
                secondComponent = memoryPane
            }
            add(split, BorderLayout.CENTER)
        }
    }

    private fun buildTriggersSettingsTab(): JPanel {
        val addBtn = JButton("Add Trigger…", AllIcons.General.Add).apply { addActionListener { addTrigger() } }
        val editBtn = JButton("Edit…", AllIcons.Actions.Edit).apply { addActionListener { editSelectedTrigger() } }
        val toggleBtn = JButton("Enable / Disable").apply { addActionListener { toggleSelectedTrigger() } }
        val deleteBtn = JButton("Delete", AllIcons.General.Remove).apply { addActionListener { deleteSelectedTrigger() } }
        val runTriggerBtn = JButton("Run", AllIcons.Actions.Execute).apply {
            addActionListener { triggersList.selectedValue?.let { bots.launchRunNow(folderId, it.id) } }
        }
        val testGateBtn = JButton("Test Gate").apply {
            toolTipText = "Evaluate this trigger's gatekeeper pre-check first (skips full session when nothing to do)"
            addActionListener { triggersList.selectedValue?.let { bots.launchRunNow(folderId, it.id, checkGatekeeper = true) } }
        }

        val triggersToolbar = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
            isOpaque = false
            add(addBtn); add(editBtn); add(toggleBtn); add(runTriggerBtn); add(testGateBtn); add(deleteBtn)
        }
        val triggersSection = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(8, 12, 8, 12)
            add(triggersToolbar, BorderLayout.NORTH)
            add(JBScrollPane(triggersList), BorderLayout.CENTER)
        }

        val saveSettingsBtn = JButton("Save Settings").apply { addActionListener { saveSettings() } }
        val settingsForm = panel {
            row("Profile:") { cell(profileCombo).align(AlignX.FILL) }
            row("Working dir:") { cell(dirField).align(AlignX.FILL) }
            row("Model:") {
                cell(modelField).align(AlignX.FILL).resizableColumn()
                label("Effort:")
                cell(effortField).align(AlignX.FILL).resizableColumn()
            }
            row { cell(worktreeCheck) }
            row("Base branch:") { cell(baseField).align(AlignX.FILL) }
            row("Allowed tools:") { cell(allowedToolsField).align(AlignX.FILL) }
            row { cell(saveSettingsBtn) }
        }.apply {
            border = JBUI.Borders.empty(8, 12, 12, 12)
        }

        return JPanel(BorderLayout()).apply {
            val split = OnePixelSplitter(true, "dev.myair.botView.triggersSettingsSplit", 0.45f).apply {
                firstComponent = triggersSection
                secondComponent = JBScrollPane(settingsForm).apply { border = JBUI.Borders.empty() }
            }
            add(split, BorderLayout.CENTER)
        }
    }

    private fun wireEvents() {
        toggleEnabledButton.addActionListener {
            val b = currentBot ?: return@addActionListener
            bots.update(folderId) { it.copy(enabled = !b.enabled) }
        }
        runNowButton.addActionListener {
            val b = currentBot ?: return@addActionListener
            if (b.triggers.size == 1) {
                bots.launchRunNow(folderId, b.triggers.single().id)
            } else {
                val prompt = Messages.showMultilineInputDialog(
                    project,
                    "Enter a one-off prompt to run this bot right now (uses SOUL.md, MEMORY.md, and worktree settings):",
                    "Run Bot Now",
                    "",
                    BOT_ICON,
                    null,
                )?.trim()
                if (!prompt.isNullOrEmpty()) bots.launchRunNow(folderId, null, prompt)
            }
        }
        runsList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) openRunSession(runsList.selectedValue ?: return)
            }
        })
        triggersList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) editSelectedTrigger()
            }
        })
        soulArea.document.addDocumentListener(simpleDocListener {
            if (!suppressDocEvents) {
                soulDirty = soulArea.text != loadedSoul
                saveSoulButton.isEnabled = soulDirty
            }
        })
        memoryArea.document.addDocumentListener(simpleDocListener {
            if (!suppressDocEvents) {
                memoryDirty = memoryArea.text != loadedMemory
                saveMemoryButton.isEnabled = memoryDirty
            }
        })
        saveSoulButton.addActionListener {
            bots.writeSoul(folderId, soulArea.text)
            loadedSoul = soulArea.text
            soulDirty = false
            saveSoulButton.isEnabled = false
        }
        saveMemoryButton.addActionListener {
            bots.writeMemory(folderId, memoryArea.text)
            loadedMemory = memoryArea.text
            memoryDirty = false
            saveMemoryButton.isEnabled = false
        }
    }

    fun show(read: Result<BotConfig>) {
        val folderName = sessions.folders.find(folderId)?.name ?: "Bot"
        titleLabel.text = folderName
        val error = read.exceptionOrNull()
        if (error != null) {
            errorArea.text = "Cannot read bot.json: ${error.message}"
            errorArea.isVisible = true
            toggleEnabledButton.isEnabled = false
            runNowButton.isEnabled = false
            return
        }
        errorArea.isVisible = false
        val bot = read.getOrThrow()
        currentBot = bot
        toggleEnabledButton.isEnabled = true
        runNowButton.isEnabled = true
        toggleEnabledButton.text = if (bot.enabled) "Pause" else "Resume"
        statusLabel.text = if (bot.enabled) "● Active" else "○ Paused"
        statusLabel.foreground = if (bot.enabled) JBColor(0x2E7D32, 0x6AAB73) else JBColor.GRAY

        val parts = buildList {
            add("profile: ${bot.profile}")
            bot.model?.let { add("model: $it") }
            if (bot.worktree) add("worktree: ${bot.base ?: "default branch"}")
            bot.dir?.let { add("dir: $it") }
        }
        metaLabel.text = parts.joinToString("  ·  ")

        rebuildOverviewTriggers(bot)
        rebuildTriggersList(bot)
        if (settingsLoadedFor != bot) {
            populateSettings(bot)
            settingsLoadedFor = bot
        }
        reloadFilesAndRunsAsync()
    }

    private fun rebuildOverviewTriggers(bot: BotConfig) {
        overviewTriggersPanel.removeAll()
        if (bot.triggers.isEmpty()) {
            overviewTriggersPanel.add(JBLabel("No triggers yet. Add one in Triggers & Settings or ask the bot manager.").apply {
                foreground = JBColor.GRAY
                border = JBUI.Borders.empty(4, 2)
            })
        } else {
            val now = ZonedDateTime.now(zone)
            bot.triggers.forEach { t ->
                val row = JPanel(BorderLayout()).apply {
                    isOpaque = false
                    border = JBUI.Borders.empty(3, 2)
                    val next = nextSlot(t, now)?.let { TIME_FMT.format(it) } ?: "—"
                    val stateTag = if (t.enabled) "" else " [disabled]"
                    val wtTag = if (bot.usesWorktree(t)) " · worktree" else ""
                    val gateTag = t.gatekeeper?.let { " · gate: ${gatekeeperSummary(it)}" } ?: ""
                    val text = JBLabel("${t.id}  ${t.name}$stateTag").apply {
                        foreground = if (t.enabled) JBColor.foreground() else JBColor.GRAY
                    }
                    val detail = JBLabel("${triggerScheduleText(t)}$wtTag$gateTag · next: $next").apply {
                        foreground = JBColor.GRAY
                        font = JBFont.small()
                    }
                    val left = JPanel().apply {
                        layout = BoxLayout(this, BoxLayout.Y_AXIS)
                        isOpaque = false
                        add(text)
                        add(detail)
                    }
                    val runBtn = JButton("Run", AllIcons.Actions.Execute).apply {
                        addActionListener { bots.launchRunNow(folderId, t.id) }
                    }
                    add(left, BorderLayout.CENTER)
                    add(runBtn, BorderLayout.EAST)
                }
                overviewTriggersPanel.add(row)
                overviewTriggersPanel.add(Box.createVerticalStrut(JBUI.scale(2)))
            }
        }
        overviewTriggersPanel.revalidate()
        overviewTriggersPanel.repaint()
    }

    private fun rebuildTriggersList(bot: BotConfig) {
        val selectedId = triggersList.selectedValue?.id
        triggersModel.clear()
        bot.triggers.forEach(triggersModel::addElement)
        if (selectedId != null) {
            val idx = bot.triggers.indexOfFirst { it.id == selectedId }
            if (idx >= 0) triggersList.selectedIndex = idx
        }
    }

    private fun populateSettings(bot: BotConfig) {
        val profiles = ProfileStore.getInstance().all().map { it.name }
        profileCombo.removeAllItems()
        (profiles + bot.profile).distinct().forEach(profileCombo::addItem)
        profileCombo.selectedItem = bot.profile
        dirField.text = bot.dir ?: ""
        modelField.text = bot.model ?: ""
        effortField.text = bot.effort ?: ""
        worktreeCheck.isSelected = bot.worktree
        baseField.text = bot.base ?: ""
        allowedToolsField.text = bot.allowedTools.joinToString(", ")
    }

    private fun saveSettings() {
        val profile = (profileCombo.selectedItem as? String)?.trim().orEmpty().ifEmpty { "default" }
        val allowed = allowedToolsField.text.split(',').map(String::trim).filter(String::isNotEmpty)
        bots.update(folderId) {
            it.copy(
                profile = profile,
                dir = dirField.text.trim().takeIf { s -> s.isNotEmpty() },
                model = modelField.text.trim().takeIf { s -> s.isNotEmpty() },
                effort = effortField.text.trim().takeIf { s -> s.isNotEmpty() },
                worktree = worktreeCheck.isSelected,
                base = baseField.text.trim().takeIf { s -> s.isNotEmpty() },
                allowedTools = allowed,
            )
        }
    }

    private fun addTrigger() {
        val bot = currentBot ?: return
        val dialog = BotTriggerDialog(project, null, "TR${bot.next}")
        if (!dialog.showAndGet()) return
        val created = dialog.result(Instant.now())
        bots.update(folderId) { it.copy(triggers = it.triggers + created, next = it.next + 1) }
    }

    private fun editSelectedTrigger() {
        val selected = triggersList.selectedValue ?: return
        val dialog = BotTriggerDialog(project, selected, selected.id)
        if (!dialog.showAndGet()) return
        val edited = dialog.result(Instant.now())
        bots.update(folderId) { BotChanges.updateTrigger(it, selected.id, Instant.now()) { edited } }
    }

    private fun toggleSelectedTrigger() {
        val selected = triggersList.selectedValue ?: return
        bots.update(folderId) { BotChanges.updateTrigger(it, selected.id, Instant.now()) { t -> t.copy(enabled = !t.enabled) } }
    }

    private fun deleteSelectedTrigger() {
        val selected = triggersList.selectedValue ?: return
        val ok = Messages.showYesNoDialog(project, "Delete trigger \"${selected.name}\" (${selected.id})?", "Delete Trigger", Messages.getQuestionIcon())
        if (ok == Messages.YES) bots.update(folderId) { BotChanges.deleteTrigger(it, selected.id) }
    }

    private fun reloadFilesAndRunsAsync() {
        val gen = ++readGeneration
        AppExecutorUtil.getAppExecutorService().execute {
            val soul = bots.readSoul(folderId)
            val memory = bots.readMemory(folderId)
            val runs = bots.runsOf(folderId)
            ApplicationManager.getApplication().invokeLater({
                if (gen != readGeneration) return@invokeLater
                loadedSoul = soul
                loadedMemory = memory
                suppressDocEvents = true
                try {
                    if (!soulDirty && soulArea.text != soul) soulArea.text = soul
                    if (!memoryDirty && memoryArea.text != memory) memoryArea.text = memory
                } finally {
                    suppressDocEvents = false
                }
                runsModel.clear()
                runs.take(50).forEach(runsModel::addElement)
            }, ModalityState.stateForComponent(this))
        }
    }

    private fun openRunSession(record: BotRunRecord) {
        val session = sessions.listed.firstOrNull { it.id == record.session }
        if (session != null) {
            ClaudeSessionOpener.open(project, session)
        } else {
            Messages.showInfoMessage(project, "Session ${record.session} has no transcript yet (state: ${record.state}).", "Bot Run")
        }
    }

    private fun openNioFile(path: Path) {
        val vFile = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path) ?: return
        FileEditorManager.getInstance(project).openFile(vFile, true)
    }

    private inner class TriggerRenderer : ColoredListCellRenderer<BotTrigger>() {
        override fun customizeCellRenderer(
            list: JList<out BotTrigger>, value: BotTrigger, index: Int, selected: Boolean, hasFocus: Boolean,
        ) {
            val attrs = if (value.enabled) SimpleTextAttributes.REGULAR_ATTRIBUTES else SimpleTextAttributes.GRAYED_ATTRIBUTES
            append("${value.id}  ", SimpleTextAttributes.GRAYED_BOLD_ATTRIBUTES)
            append(value.name, attrs)
            append("  ·  ${triggerScheduleText(value)}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            value.gatekeeper?.let { append("  ·  gate: ${gatekeeperSummary(it)}", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
            if (!value.enabled) append("  [disabled]", SimpleTextAttributes.GRAY_ITALIC_ATTRIBUTES)
        }
    }

    private inner class RunRenderer : ColoredListCellRenderer<BotRunRecord>() {
        override fun customizeCellRenderer(
            list: JList<out BotRunRecord>, value: BotRunRecord, index: Int, selected: Boolean, hasFocus: Boolean,
        ) {
            val live = sessions.live[value.session]?.status
            val unread = value.session in sessions.unread
            val stateColor = when {
                value.state == BotRunState.FAILED -> JBColor.RED
                value.state == BotRunState.SKIPPED || value.state == BotRunState.GATE_SKIPPED -> JBColor.GRAY
                live == dev.myair.claude.SessionStatus.NEEDS_INPUT -> NEEDS_INPUT_AMBER
                unread -> UNREAD_BLUE
                value.state == BotRunState.RAN -> JBColor(0x2E7D32, 0x6AAB73)
                else -> JBColor.foreground()
            }
            val label = when {
                live != null -> live.name.lowercase().replace('_', ' ')
                unread -> "unread"
                else -> value.state.name.lowercase().replace('_', ' ')
            }
            append("[$label] ", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, stateColor))
            append(value.triggerName, SimpleTextAttributes.REGULAR_ATTRIBUTES)
            append("  ·  ${TIME_FMT.format(value.startedAt.atZone(zone))}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            if (value.manual) append("  (manual)", SimpleTextAttributes.GRAY_ITALIC_ATTRIBUTES)
            value.branch?.let { append("  ·  ⎇ $it", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
            value.error?.let {
                val errAttrs = if (value.state == BotRunState.FAILED) SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, JBColor.RED)
                else SimpleTextAttributes.GRAY_ITALIC_ATTRIBUTES
                append("  —  $it", errAttrs)
            }
        }
    }

    companion object {
        private val TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    }
}

private fun simpleDocListener(onChange: () -> Unit) = object : DocumentListener {
    override fun insertUpdate(e: DocumentEvent) = onChange()
    override fun removeUpdate(e: DocumentEvent) = onChange()
    override fun changedUpdate(e: DocumentEvent) = onChange()
}
