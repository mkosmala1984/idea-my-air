package dev.myair.sessionpage

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.ScreenUtil
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.myair.claude.formatTokens
import dev.myair.sessioninput.RunningSettings
import dev.myair.sessioninput.button
import dev.myair.sessioninput.clear
import dev.myair.sessioninput.modeLabel
import dev.myair.sessioninput.note
import dev.myair.sessioninput.shortened
import dev.myair.sessionview.ModelChoice
import dev.myair.sessionview.TranscriptPoint
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Point
import java.awt.Rectangle
import java.nio.file.Path
import javax.swing.ButtonGroup
import javax.swing.JComponent
import javax.swing.JPanel

private const val WIDTH = 460

/** Asks whether to go back to before the message [prompt], which has the [consequences]; [files] are those claude can bring back too. */
internal class RewindDialog(project: Project, private val prompt: String, private val consequences: List<String>, private val files: List<String>, private val dir: Path) : DialogWrapper(project) {
    private val filesToo = JBCheckBox(if (files.size == 1) "Also bring back 1 file as it was before this message" else "Also bring back ${files.size} files as they were before this message")

    /** The user wants the files back as well. */
    val withFiles: Boolean get() = filesToo.isSelected

    init {
        title = "Rewind to Before This Message"
        setOKButtonText("Rewind")
        init()
    }

    override fun createCenterPanel(): JComponent = JPanel(VerticalLayout(JBUI.scale(8))).apply {
        add(fixed(note("\"${shortened(prompt.ifBlank { "an image" }, 160)}\"")))
        consequences.forEach { add(fixed(note(it, color = UIUtil.getLabelForeground()))) }
        if (files.isEmpty()) return@apply
        add(filesToo.apply { border = JBUI.Borders.emptyTop(6) })
        val shown = JBTextArea(files.joinToString("\n") { shortPath(it, dir) }).apply { isEditable = false; accessibleContext.accessibleName = "Files" }
        add(JBScrollPane(shown).apply { preferredSize = Dimension(JBUI.scale(WIDTH), minOf(shown.preferredSize.height + JBUI.scale(8), JBUI.scale(140))) })
        add(fixed(note("Whatever you or others changed in these files since then is lost. What commands changed stays as it is.")))
    }

    override fun getPreferredFocusedComponent(): JComponent? = getButton(okAction)
}

/** [file] relative to [dir] when it lies there. */
internal fun shortPath(file: String, dir: Path): String = Path.of(file).let { if (it.startsWith(dir)) dir.relativize(it).toString() else file }

/** A wrapping text whose height is known before it is laid out. */
private fun fixed(text: JBTextArea) = text.apply { setSize(JBUI.scale(WIDTH), Short.MAX_VALUE.toInt()) }.also { it.preferredSize = Dimension(JBUI.scale(WIDTH), it.preferredSize.height) }

/**
 * Chooses how a session begins from [point] of one that runs with [from]. [answered]: the message has its whole answer.
 * [start] is told whether to begin after the answer, and the flags of the new session.
 */
internal class NewSessionPopup(
    private val from: RunningSettings, private val point: TranscriptPoint, answered: Boolean, private val start: (after: Boolean, settings: Map<String, String>) -> Unit,
) {
    private val before = JBRadioButton("Before this message, which goes into the message field", true)
    private val after = JBRadioButton("After its answer")
    private val models = ComboBox(from.models.distinctBy { it.resolved }.toTypedArray()).apply {
        isSwingPopup = false
        renderer = SimpleListCellRenderer.create("") { it.displayName }
        selectedItem = from.models.distinctBy { it.resolved }.firstOrNull { it.resolved == from.choice?.resolved }
        accessibleContext.accessibleName = "Model"
    }
    private val efforts = ComboBox<String>().apply {
        isSwingPopup = false
        renderer = SimpleListCellRenderer.create(NO_EFFORT) { it.replaceFirstChar(Char::uppercase) }
        accessibleContext.accessibleName = "Effort"
    }
    private val hint = note("")
    private var popup: JBPopup? = null

    init {
        ButtonGroup().apply { add(before); add(after) }
        after.isEnabled = answered && point.after != null
        if (!after.isEnabled) after.toolTipText = "Claude has not finished its answer"
        models.addActionListener { showEfforts(); explain() }
        listOf(before, after).forEach { it.addActionListener { explain() } }
        showEfforts()
    }

    private val model: ModelChoice? get() = models.selectedItem as ModelChoice?

    private fun showEfforts() {
        val levels = model?.efforts.orEmpty()
        val kept = keptEffort(levels, efforts.selectedItem as String? ?: from.effort)
        efforts.removeAllItems()
        // The first, of no name, leaves the level to claude.
        if (kept == null) efforts.addItem(null)
        levels.forEach(efforts::addItem)
        efforts.selectedItem = kept
        efforts.isEnabled = levels.isNotEmpty()
    }

    private fun explain() {
        val old = hint.text
        hint.text = beginningHint(before.isSelected && point.before == null, model?.resolved != from.choice?.resolved, if (after.isSelected) point.tokensAfter else point.tokensBefore)
        hint.isVisible = hint.text.isNotEmpty()
        fixedHint()
        if (old != hint.text) popup?.pack(true, true)
    }

    private fun fixedHint() {
        hint.preferredSize = null
        fixed(hint)
    }

    fun show(where: RelativePoint) {
        val cancel = button("Cancel") { popup!!.cancel() }
        val go = button("Start", primary = true) {
            val settings = newSessionSettings(from, checkNotNull(model) { "no model chosen" }.value, efforts.selectedItem as String?)
            popup!!.closeOk(null)
            start(after.isSelected, settings)
        }
        val content = FormBuilder.createFormBuilder()
            .addComponent(before).addComponent(after)
            .addLabeledComponent("Model:", models).addLabeledComponent("Effort:", efforts)
            .addLabeledComponent("Mode:", JBLabel(from.mode?.let { "${modeLabel(it)}, as in this session" } ?: "As in this session"))
            .addComponent(hint)
            .addComponent(clear(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply { add(cancel); add(go) })
            .panel.apply { border = JBUI.Borders.empty(8, 12) }
        explain()
        popup = JBPopupFactory.getInstance().createComponentPopupBuilder(content, go)
            .setTitle("New Session from Here").setRequestFocus(true).setFocusable(true).setMovable(true).setCancelOnClickOutside(true).setCancelKeyEnabled(true)
            .createPopup().also { it.showInScreenCoordinates(where.component, it.fitting(where)) }
    }

    /** At [where], moved up or left as far as the screen asks for. */
    private fun JBPopup.fitting(where: RelativePoint): Point = Rectangle(where.screenPoint, content.preferredSize).also(ScreenUtil::moveRectangleToFitTheScreen).location

    private companion object {
        const val NO_EFFORT = "Default"
    }
}

/** What to know before a session begins: [empty], with no conversation, or with one of [tokens] that [otherModel] has not read. */
internal fun beginningHint(empty: Boolean, otherModel: Boolean, tokens: Long?): String = when {
    empty -> "This is the first message, so the new session begins empty."
    otherModel -> "Another model does not have this conversation in its prompt cache: the first message reads it anew" + (tokens?.let { ", about ${formatTokens(it)} tokens." } ?: ".")
    else -> ""
}
