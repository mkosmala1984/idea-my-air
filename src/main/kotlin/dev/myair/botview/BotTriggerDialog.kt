package dev.myair.botview

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import dev.myair.store.BotGatekeeper
import dev.myair.store.BotTrigger
import dev.myair.store.GatekeeperKind
import dev.myair.store.ShellCondition
import dev.myair.store.TriggerKind
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.format.DateTimeParseException
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel

/** Dialog to create or edit a [BotTrigger] (Weekly, Interval, or Manual) with optional cheap [BotGatekeeper] pre-check. */
class BotTriggerDialog(
    project: Project,
    private val existing: BotTrigger?,
    private val newId: String,
) : DialogWrapper(project) {
    private val nameField = JBTextField(existing?.name ?: "")
    private val enabledBox = JBCheckBox("Enabled", existing?.enabled ?: true)
    private val kindCombo = ComboBox(TriggerKind.entries.toTypedArray()).apply {
        selectedItem = existing?.kind ?: TriggerKind.INTERVAL
    }
    private val dayBoxes = DayOfWeek.entries.associateWith { day ->
        val defaultOn = existing?.days?.contains(day) ?: (day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY)
        JBCheckBox(day.name.take(3).lowercase().replaceFirstChar(Char::uppercase), defaultOn)
    }
    private val timeField = JBTextField(existing?.time?.toString() ?: "09:00", 8)
    private val everyField = JBTextField((existing?.everyMinutes ?: 120).toString(), 8)
    private val fromField = JBTextField(existing?.from?.toString() ?: "09:00", 8)
    private val untilField = JBTextField(existing?.until?.toString() ?: "18:00", 8)
    private val worktreeCombo = ComboBox(arrayOf("Inherit bot default", "Always use worktree", "No worktree")).apply {
        selectedIndex = when (existing?.worktree) {
            null -> 0
            true -> 1
            false -> 2
        }
    }
    private val baseField = JBTextField(existing?.base ?: "")

    // Gatekeeper (Heartbeat pre-check) controls
    private val gateModeCombo = ComboBox(
        arrayOf(
            "None (always start full session)",
            "Shell command (0 tokens)",
            "Haiku heartbeat (cheap AI pre-check)",
        ),
    ).apply {
        selectedIndex = when (existing?.gatekeeper?.kind) {
            null -> 0
            GatekeeperKind.SHELL -> 1
            GatekeeperKind.HAIKU -> 2
        }
    }
    private val gateCommandField = JBTextField(existing?.gatekeeper?.command ?: "")
    private val shellConditionCombo = ComboBox(
        arrayOf(
            "Non-zero exit wakes bot (e.g. failing tests)",
            "Non-empty stdout wakes bot (e.g. git status / gh)",
            "Zero exit wakes bot",
        ),
    ).apply {
        selectedIndex = when (existing?.gatekeeper?.condition) {
            ShellCondition.NON_EMPTY_OUTPUT -> 1
            ShellCondition.ZERO_EXIT -> 2
            else -> 0
        }
    }
    private val haikuQuestionField = JBTextField(
        existing?.gatekeeper?.question ?: "Is there anything actionable here worth waking the full bot session for?",
    )
    private val gateTimeoutField = JBTextField((existing?.gatekeeper?.timeoutSeconds ?: BotGatekeeper.DEFAULT_TIMEOUT_SECONDS).toString(), 6)

    private val promptArea = JBTextArea(existing?.prompt ?: "", 6, 48).apply {
        lineWrap = true
        wrapStyleWord = true
    }

    private lateinit var daysRowPanel: JPanel
    private lateinit var weeklyRowPanel: JPanel
    private lateinit var intervalRowPanel: JPanel
    private lateinit var gateDetailsPanel: JPanel
    private lateinit var shellConditionRow: JPanel
    private lateinit var haikuQuestionRow: JPanel
    private lateinit var gateCommandLabel: JBLabel

    init {
        title = if (existing == null) "Add Bot Trigger" else "Edit Trigger ${existing.id}"
        init()
        updateVisibility()
    }

    override fun createCenterPanel(): JComponent {
        daysRowPanel = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
            isOpaque = false
            dayBoxes.values.forEach(::add)
        }
        weeklyRowPanel = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(JBLabel("Time (HH:mm):"))
            add(timeField)
        }
        intervalRowPanel = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(JBLabel("Every (min):"))
            add(everyField)
            add(JBLabel("From:"))
            add(fromField)
            add(JBLabel("Until:"))
            add(untilField)
        }

        gateCommandLabel = JBLabel("Command:")
        val commandRow = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(gateCommandLabel, BorderLayout.WEST)
            add(gateCommandField, BorderLayout.CENTER)
        }
        shellConditionRow = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(JBLabel("Wake when:"))
            add(shellConditionCombo)
        }
        haikuQuestionRow = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(JBLabel("Question:"), BorderLayout.WEST)
            add(haikuQuestionField, BorderLayout.CENTER)
        }
        val timeoutRow = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(JBLabel("Timeout (s):"))
            add(gateTimeoutField)
        }
        gateDetailsPanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            border = JBUI.Borders.emptyTop(4)
            add(haikuQuestionRow)
            add(commandRow)
            add(shellConditionRow)
            add(timeoutRow)
        }

        kindCombo.addActionListener { updateVisibility() }
        gateModeCombo.addActionListener { updateVisibility() }

        return panel {
            row("Name:") {
                cell(nameField).align(AlignX.FILL).resizableColumn()
                cell(enabledBox)
            }
            row("Kind:") { cell(kindCombo) }
            row("Days:") { cell(daysRowPanel) }
            row("Schedule:") {
                cell(weeklyRowPanel)
                cell(intervalRowPanel)
            }
            row("Worktree:") {
                cell(worktreeCombo)
                label("Base override:")
                cell(baseField).align(AlignX.FILL).resizableColumn()
            }
            row("Gatekeeper:") {
                cell(gateModeCombo).align(AlignX.FILL)
            }
            row("") {
                cell(gateDetailsPanel).align(AlignX.FILL)
            }
            row("Prompt:") {
                cell(JBScrollPane(promptArea)).align(Align.FILL)
            }.resizableRow()
        }.apply {
            preferredSize = JBUI.size(640, 470)
        }
    }

    private fun updateVisibility() {
        val kind = kindCombo.selectedItem as TriggerKind
        daysRowPanel.isVisible = kind != TriggerKind.MANUAL
        weeklyRowPanel.isVisible = kind == TriggerKind.WEEKLY
        intervalRowPanel.isVisible = kind == TriggerKind.INTERVAL

        val gateMode = gateModeCombo.selectedIndex
        gateDetailsPanel.isVisible = gateMode != 0
        shellConditionRow.isVisible = gateMode == 1
        haikuQuestionRow.isVisible = gateMode == 2
        gateCommandLabel.text = if (gateMode == 2) "Probe cmd (optional):" else "Shell command:"
    }

    override fun doValidate(): ValidationInfo? {
        if (nameField.text.isBlank()) return ValidationInfo("Name cannot be empty", nameField)
        if (promptArea.text.isBlank()) return ValidationInfo("Prompt cannot be empty", promptArea)
        val kind = kindCombo.selectedItem as TriggerKind
        if (kind != TriggerKind.MANUAL && dayBoxes.none { it.value.isSelected }) {
            return ValidationInfo("Select at least one weekday", daysRowPanel)
        }
        if (kind == TriggerKind.WEEKLY) {
            if (parseTime(timeField.text) == null) return ValidationInfo("Enter a valid HH:mm time", timeField)
        }
        if (kind == TriggerKind.INTERVAL) {
            val mins = everyField.text.trim().toIntOrNull()
            if (mins == null || mins !in BotTrigger.MIN_INTERVAL_MINUTES..BotTrigger.MAX_INTERVAL_MINUTES) {
                return ValidationInfo("Minutes must be ${BotTrigger.MIN_INTERVAL_MINUTES}..${BotTrigger.MAX_INTERVAL_MINUTES}", everyField)
            }
            val from = parseTime(fromField.text) ?: return ValidationInfo("Enter a valid HH:mm time", fromField)
            val until = parseTime(untilField.text) ?: return ValidationInfo("Enter a valid HH:mm time", untilField)
            if (until.isBefore(from)) return ValidationInfo("'Until' must be at or after 'From'", untilField)
        }
        val gateMode = gateModeCombo.selectedIndex
        if (gateMode != 0) {
            val timeout = gateTimeoutField.text.trim().toIntOrNull()
            if (timeout == null || timeout !in BotGatekeeper.MIN_TIMEOUT_SECONDS..BotGatekeeper.MAX_TIMEOUT_SECONDS) {
                return ValidationInfo(
                    "Timeout must be ${BotGatekeeper.MIN_TIMEOUT_SECONDS}..${BotGatekeeper.MAX_TIMEOUT_SECONDS} seconds",
                    gateTimeoutField,
                )
            }
            if (gateMode == 1 && gateCommandField.text.isBlank()) {
                return ValidationInfo("Shell gatekeeper requires a command", gateCommandField)
            }
            if (gateMode == 2 && haikuQuestionField.text.isBlank()) {
                return ValidationInfo("Haiku gatekeeper requires a question", haikuQuestionField)
            }
        }
        return null
    }

    /** The resulting [BotTrigger], valid after OK. */
    fun result(now: Instant = Instant.now()): BotTrigger {
        val kind = kindCombo.selectedItem as TriggerKind
        val days = if (kind == TriggerKind.MANUAL) emptySet() else dayBoxes.filterValues { it.isSelected }.keys
        val wt = when (worktreeCombo.selectedIndex) {
            1 -> true
            2 -> false
            else -> null
        }
        val gatekeeper = when (gateModeCombo.selectedIndex) {
            1 -> BotGatekeeper(
                kind = GatekeeperKind.SHELL,
                command = gateCommandField.text.trim(),
                condition = when (shellConditionCombo.selectedIndex) {
                    1 -> ShellCondition.NON_EMPTY_OUTPUT
                    2 -> ShellCondition.ZERO_EXIT
                    else -> ShellCondition.NON_ZERO_EXIT
                },
                timeoutSeconds = gateTimeoutField.text.trim().toInt(),
            )
            2 -> BotGatekeeper(
                kind = GatekeeperKind.HAIKU,
                command = gateCommandField.text.trim().takeIf { it.isNotEmpty() },
                question = haikuQuestionField.text.trim(),
                timeoutSeconds = gateTimeoutField.text.trim().toInt(),
            )
            else -> null
        }
        return BotTrigger(
            id = existing?.id ?: newId,
            name = nameField.text.trim(),
            prompt = promptArea.text.trim(),
            kind = kind,
            enabled = enabledBox.isSelected,
            days = days,
            time = if (kind == TriggerKind.WEEKLY) parseTime(timeField.text) else null,
            everyMinutes = if (kind == TriggerKind.INTERVAL) everyField.text.trim().toInt() else null,
            from = if (kind == TriggerKind.INTERVAL) parseTime(fromField.text) else null,
            until = if (kind == TriggerKind.INTERVAL) parseTime(untilField.text) else null,
            worktree = wt,
            base = baseField.text.trim().takeIf { it.isNotEmpty() },
            since = existing?.since ?: now,
            gatekeeper = gatekeeper,
        )
    }

    private fun parseTime(raw: String): LocalTime? = try {
        LocalTime.parse(raw.trim())
    } catch (_: DateTimeParseException) {
        null
    }
}
