package dev.myair.planview

import javax.swing.SwingConstants
import javax.swing.JEditorPane
import java.awt.Point
import javax.swing.text.html.HTML
import javax.swing.text.html.HTMLDocument
import kotlin.math.abs
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.myair.editor.NEEDS_INPUT_AMBER
import dev.myair.folders.Blocker
import dev.myair.folders.Decision
import dev.myair.folders.DecisionStatus
import dev.myair.folders.EvalKind
import dev.myair.folders.Plan
import dev.myair.folders.PlanQuestion
import dev.myair.folders.Requirement
import dev.myair.folders.RequirementStatus
import dev.myair.folders.ReviewStatus
import dev.myair.folders.parseTraceEvidence
import dev.myair.projects.threadsSummary
import dev.myair.prompt.Rounded
import dev.myair.prompt.onTextClick
import dev.myair.toolwindow.Chip
import dev.myair.toolwindow.commentLabel
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.time.LocalDate
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.event.DocumentEvent

/**
 * The grey card of [section] of [plan]: a head with its chevron, name, a summary and a `...` menu, folding on a click as
 * a milestone's; open per [Folding] or while one of its edits is ([PlanEdit.section]).
 */
internal fun PlanPanel.sectionCard(section: Section, plan: Plan): JComponent {
    val unfolded = folding.open(section, plan) || open?.edit?.section == section
    val name = JBLabel(section.title).apply { font = JBFont.label().asBold() }
    val rows = JPanel(VerticalLayout(0)).apply {
        isOpaque = false
        add(head(section.id, chevron(unfolded), name, summary(section, plan).map(::commentLabel) + buttons(*sectionActions(section, plan)), label = null))
        if (unfolded) body(section, plan).forEach(::add)
    }
    return greyCard(rows)
}

private val Section.title
    get() = when (this) {
        Section.THREADS -> "Threads"
        Section.MEMORY -> "Memory"
        Section.IDEAL -> "Ideal state"
        Section.CONSTRAINTS -> "Constraints"
        Section.QUESTIONS -> "Questions"
        Section.DECISIONS -> "Decisions"
        Section.REQUIREMENTS -> "Requirements"
        Section.REVIEW -> "Code review"
    }

private fun PlanPanel.summary(section: Section, plan: Plan): List<String> = when (section) {
    Section.THREADS -> listOfNotNull(claudeProject?.getOrNull()?.let(::threadsSummary))
    Section.MEMORY -> listOfNotNull(claudeProject?.getOrNull()?.memory?.let(::memorySummary))
    Section.IDEAL, Section.CONSTRAINTS -> emptyList()
    Section.QUESTIONS -> listOfNotNull(
        plan.questions.count { !it.resolved }.takeIf { it > 0 }?.let { "$it open" }
            ?: plan.questions.size.takeIf { it > 0 }?.toString(),
    )
    Section.DECISIONS -> listOfNotNull(decisionsSummary(plan.decisions))
    Section.REQUIREMENTS -> listOfNotNull(requirementsSummary(plan.requirements))
    Section.REVIEW -> listOf(reviewSummary(plan.review))
}

private fun PlanPanel.sectionActions(section: Section, plan: Plan): Array<AnAction> = when (section) {
    Section.THREADS -> threadsActions()
    Section.MEMORY -> emptyArray()
    else -> arrayOf(sectionMenu(section, plan))
}

private fun PlanPanel.sectionMenu(section: Section, plan: Plan) = when (section) {
    Section.THREADS, Section.MEMORY -> error("$section has no menu")
    Section.IDEAL -> more(action("Edit Ideal State") { openEdit(PlanEdit.Description(null)) })
    Section.CONSTRAINTS -> more(action("Edit Constraints") { openEdit(PlanEdit.Constraints) })
    Section.QUESTIONS -> more(action("Add Question") { openEdit(PlanEdit.NewQuestion) })
    Section.DECISIONS -> more(action("Add Decision") { openEdit(PlanEdit.NewDecision) })
    Section.REQUIREMENTS -> more(action("Add Requirement") { openEdit(PlanEdit.NewRequirement) })
    Section.REVIEW -> more(
        toggles("Status", ReviewStatus.entries, { it.label.replace('_', ' ') }, { it == (plan.review?.status ?: ReviewStatus.NOT_DONE) }) { s ->
            change { it.setReview(folderId, s, it.find(folderId)?.plan?.review?.commit, LocalDate.now()) }
        },
        action("Add Blocker") { openEdit(PlanEdit.NewBlocker) },
    )
}

private fun PlanPanel.body(section: Section, plan: Plan): List<JComponent> = when (section) {
    Section.THREADS -> threadRows()
    Section.MEMORY -> memoryRows()
    Section.IDEAL -> listOf(sectionText(PlanEdit.Description(null), plan.description, "+ Add ideal state"))
    Section.CONSTRAINTS -> listOf(sectionText(PlanEdit.Constraints, plan.constraints, "+ Add constraints"))
    Section.QUESTIONS -> questionRows(plan.questions) + addLine(PlanEdit.NewQuestion, "+ Add question")
    Section.DECISIONS -> decisionRows(plan.decisions) + addLine(PlanEdit.NewDecision, "+ Add decision")
    Section.REQUIREMENTS -> unprovenFirst(plan.requirements).flatMap(::requirementRows) + addLine(PlanEdit.NewRequirement, "+ Add requirement")
    Section.REVIEW -> listOf(reviewLine(plan)) + plan.review?.blockers.orEmpty().map(::blockerRow) + addLine(PlanEdit.NewBlocker, "+ Add blocker")
}

/** A Markdown text of the plan, the area while [edit] is open; without a text, a link opening [edit]. */
private fun PlanPanel.sectionText(edit: PlanEdit, markdown: String?, add: String) = indented(card {
    if (markdown == null && open?.edit != edit) row { link(add) { openEdit(edit) } } else markdown(edit, markdown, null)
})

private fun PlanPanel.addLine(edit: PlanEdit, text: String) = indented(card { addRow(edit, text) })

private fun indented(c: JComponent) = c.apply { border = JBUI.Borders.emptyLeft(ID_COLUMN) }

/**
 * An item of a section on one line: [lead], [body] taking the width left, then [trail]; the sides at the top when
 * [top], as beside a text of several lines, else centred.
 */
internal fun itemRow(lead: List<JComponent>, body: JComponent, trail: List<JComponent>, top: Boolean = false) =
    JPanel(BorderLayout(JBUI.scale(HEAD_GAP), 0)).apply {
        isOpaque = false
        border = JBUI.Borders.empty(2, ID_COLUMN, 2, HEAD_INSET)
        val side = { parts: List<JComponent> -> group(parts).let { if (top) JPanel(BorderLayout()).apply { isOpaque = false; add(it, BorderLayout.NORTH) } else it } }
        add(side(lead), BorderLayout.WEST)
        add(body)
        add(side(trail), BorderLayout.EAST)
    }

private fun PlanPanel.questionRows(questions: List<PlanQuestion>): List<JComponent> {
    val bar = if (questions.any { !it.resolved }) listOf(questionSendBar()) else emptyList()
    val grouped = groupConsecutiveByDate(openFirst(questions)) { it.date }.flatMapIndexed { groupIndex, (date, group) ->
        listOf(dateHeader(date, first = groupIndex == 0)) + group.mapIndexed { index, q ->
            val afterResolved = index > 0 && group[index - 1].resolved
            questionRow(q, divider = q.resolved && afterResolved)
        }
    }
    return bar + grouped
}

/** Top bar of the Questions section: answered counter on the left, one batch Send button on the right. */
private fun PlanPanel.questionSendBar(): JComponent {
    val hint = commentLabel("")
    val send = JButton("Send answers").apply { addActionListener { sendQuestionAnswers() } }
    registerAnswerBar(hint, send)
    return JPanel(BorderLayout(JBUI.scale(HEAD_GAP), 0)).apply {
        isOpaque = false
        border = JBUI.Borders.empty(4, ID_COLUMN, 6, HEAD_INSET)
        add(hint, BorderLayout.WEST)
        add(send, BorderLayout.EAST)
    }
}

private fun PlanPanel.decisionRows(decisions: List<Decision>): List<JComponent> =
    groupConsecutiveByDate(newestFirst(decisions)) { it.date }.flatMapIndexed { groupIndex, (date, group) ->
        listOf(dateHeader(date, first = groupIndex == 0)) + group.mapIndexed { index, d ->
            decisionRow(d, divider = index > 0)
        }
    }

/** A date label followed by a thin rule, separating consecutive date groups in Questions and Decisions. */
private fun dateHeader(date: String, first: Boolean): JComponent = JPanel(BorderLayout(JBUI.scale(HEAD_GAP), 0)).apply {
    isOpaque = false
    border = JBUI.Borders.empty(if (first) 2 else 10, ID_COLUMN, 4, HEAD_INSET)
    add(commentLabel(date), BorderLayout.WEST)
    add(hairline(), BorderLayout.CENTER)
}

/** A 1px horizontal line centred vertically, matching the theme's border colour. */
private fun hairline(): JComponent = object : JComponent() {
    override fun getPreferredSize() = Dimension(0, JBUI.scale(1))
    override fun paintComponent(g: Graphics) {
        g.color = JBColor.border()
        g.fillRect(0, height / 2, width, JBUI.scale(1))
    }
}

/**
 * A stacked section entry: metadata [lead] and [trail] on one line above a full-width Markdown [body], avoiding the
 * empty left gutter under multi-line items.
 */
private fun entryBlock(lead: List<JComponent>, trail: List<JComponent>, body: JComponent): JComponent {
    val meta = JPanel(BorderLayout(JBUI.scale(HEAD_GAP), 0)).apply {
        isOpaque = false
        add(group(lead), BorderLayout.WEST)
        add(group(trail), BorderLayout.EAST)
    }
    return JPanel(VerticalLayout(0)).apply {
        isOpaque = false
        add(meta)
        add(body)
    }
}

private fun PlanPanel.questionRow(q: PlanQuestion, divider: Boolean): JComponent {
    val edit = PlanEdit.Title(q.id)
    val idLabel = commentLabel(q.id).apply { if (!q.resolved) font = JBFont.label().asBold() }
    val content = entryBlock(
        listOf(glyph(q.glyph, if (q.resolved) SUCCESS else NEEDS_INPUT_AMBER), idLabel),
        listOf(buttons(more(
            action(if (q.resolved) "Reopen" else "Resolve") { change { it.editQuestion(folderId, q.id) { x -> x.copy(resolved = !q.resolved) } } },
            action("Edit") { openEdit(edit) },
            action("Delete") { change { it.deleteEntry(folderId, q.id) } },
        ))),
        card { markdown(edit, stripLeadingDate(q.text, q.date), null) },
    )
    if (!q.resolved) {
        val cardContent = JPanel(VerticalLayout(0)).apply {
            isOpaque = false
            add(content)
            if (open?.edit != edit) add(questionAnswerBox(q))
        }
        val whiteCard = Rounded(PAGE, JBUI.scale(ITEM_ARC), squareTop = false).apply {
            layout = BorderLayout()
            border = JBUI.Borders.empty(4, 10, 8, 6)
            add(cardContent)
        }
        return JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(0, ID_COLUMN, ITEM_GAP, HEAD_INSET)
            add(whiteCard)
        }
    }
    return separatedEntry(content, divider)
}

/** Suggested option radio buttons (when provided) and a custom answer text field for an open question. */
private fun PlanPanel.questionAnswerBox(q: PlanQuestion): JComponent {
    val draft = questionDrafts[q.id] ?: QuestionDraft()
    val panel = JPanel(VerticalLayout(JBUI.scale(4))).apply {
        isOpaque = false
        border = JBUI.Borders.emptyTop(6)
    }
    if (q.options.isNotEmpty()) {
        val radios = mutableListOf<Pair<String, JRadioButton>>()
        for (option in q.options) {
            val radio = JRadioButton("<html>${StringUtil.escapeXmlEntities(option)}</html>", draft.selectedOption == option).apply {
                isOpaque = false
            }
            radios += option to radio
            panel.add(radio)
        }
        for ((option, radio) in radios) {
            radio.addActionListener {
                // Clicking an already-selected option deselects it; selecting another clears the rest.
                val picked = if (radio.isSelected) option else null
                radios.forEach { (other, btn) -> if (other != option) btn.isSelected = false }
                updateQuestionDraft(q.id) { it.copy(selectedOption = picked) }
            }
        }
    }
    val customField = JBTextField(draft.customText).apply {
        emptyText.text = if (q.options.isNotEmpty()) "Or type your own answer..." else "Type your answer..."
        document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                updateQuestionDraft(q.id) { it.copy(customText = text) }
            }
        })
    }
    registerAnswerField(q.id, customField)
    panel.add(JPanel(BorderLayout()).apply {
        isOpaque = false
        border = JBUI.Borders.empty(if (q.options.isNotEmpty()) 2 else 0, 0, 0, 4)
        add(customField, BorderLayout.CENTER)
    })
    return panel
}

private fun PlanPanel.decisionRow(d: Decision, divider: Boolean): JComponent {
    val edit = PlanEdit.Title(d.id)
    val active = d.status == DecisionStatus.ACTIVE
    val content = entryBlock(
        listOf(commentLabel(d.id).apply { font = JBFont.label().asBold() }),
        listOfNotNull(
            d.session?.let { sid ->
                card { row { link("session ${sid.take(8)} ↗") { openSessionById(sid) } } }
            },
            d.status.takeIf { !active }?.let { Chip(it.label) },
            buttons(more(
                action(if (active) "Revoke" else "Reactivate") {
                    change { it.editDecision(folderId, d.id) { x -> x.copy(status = if (active) DecisionStatus.REVOKED else DecisionStatus.ACTIVE) } }
                },
                action("Edit") { openEdit(edit) },
                action("Delete") { change { it.deleteEntry(folderId, d.id) } },
            )),
        ),
        card { markdown(edit, stripLeadingDate(d.text, d.date), null) },
    )
    return separatedEntry(content, divider)
}

private fun separatedEntry(content: JComponent, divider: Boolean): JComponent = JPanel(BorderLayout()).apply {
    isOpaque = false
    val inner = JPanel(BorderLayout()).apply {
        isOpaque = false
        border = if (divider) {
            BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(JBUI.scale(1), 0, 0, 0, JBColor.border()),
                JBUI.Borders.empty(6, 0, 4, 0),
            )
        } else {
            JBUI.Borders.empty(2, 0, 4, 0)
        }
        add(content)
    }
    border = JBUI.Borders.empty(0, ID_COLUMN, 0, HEAD_INSET)
    add(inner)
}

/** A requirement on one line, a click folding its details: the tasks delivering it, how it is evaluated and its evidence, read-only. */
private fun PlanPanel.requirementRows(r: Requirement): List<JComponent> {
    val open = folding.open(r)
    val toggle = { fold(r.id) }
    val text = card { markdown(PlanEdit.Title(r.id), r.text, null) }
    UIUtil.findComponentsOfType(text, JEditorPane::class.java).forEach { foldOnClick(it, toggle) }
    val line = Hover(toggle).apply {
        border = JBUI.Borders.empty(0, HEAD_INSET)
        add(atTop(listOf(chevron(open), statusGlyph(r), commentLabel(r.id))), BorderLayout.WEST)
        add(text)
        add(atTop(listOfNotNull(commentLabel("no evidence").takeIf { r.evidence.isEmpty() }, buttons(more(
            action("Edit") { openEdit(PlanEdit.Title(r.id)) },
            toggles("Eval", EvalKind.entries, { it.label }, { it == r.eval }) { k -> change { it.editRequirement(folderId, r.id) { x -> x.copy(eval = k) } } },
            action("Delete") { change { it.deleteEntry(folderId, r.id) } },
        )))), BorderLayout.EAST)
    }
    return if (open) listOf(line, requirementDetails(r)) else listOf(line)
}

private fun PlanPanel.requirementDetails(r: Requirement): JComponent {
    val details = card {
        row("Eval") { comment(r.eval.label) }
        if (r.tasks.isNotEmpty()) row("Tasks") { r.tasks.forEach { id -> link(id) { reveal(id) } } }
        r.evidence.forEachIndexed { i, item ->
            val trace = parseTraceEvidence(item)
            row(if (i == 0) "Evidence" else "") {
                if (trace != null) {
                    val label = "trace ${trace.session.take(8)}#${trace.event}" + (trace.quote?.let { " — \"$it\"" } ?: "") + " ↗"
                    link(label) { openSessionById(trace.session) }
                } else {
                    comment(StringUtil.escapeXmlEntities(item), MAX_LINE_LENGTH_WORD_WRAP).selectable()
                }
            }
        }
    }
    val white = Rounded(PAGE, JBUI.scale(ITEM_ARC), squareTop = false).apply {
        layout = BorderLayout()
        border = JBUI.Borders.empty(4, 10)
        add(details)
    }
    return JPanel(BorderLayout()).apply {
        isOpaque = false
        border = JBUI.Borders.empty(0, ID_COLUMN, ITEM_GAP, HEAD_INSET)
        add(white)
    }
}

/** [parts] side by side, level with the first line of a text of several beside them. */
private fun atTop(parts: List<JComponent>) = JPanel(BorderLayout()).apply {
    isOpaque = false
    // As far down as a DSL row starts its text.
    border = JBUI.Borders.emptyTop(ROW_TEXT_INSET)
    add(group(parts), BorderLayout.NORTH)
}

/** The glyphs differ in width: a column of one keeps the texts of the requirements in line. */
private fun statusGlyph(r: Requirement) = glyph(r.status.glyph, r.status.color).apply {
    horizontalAlignment = SwingConstants.CENTER
    preferredSize = Dimension(JBUI.scale(14), preferredSize.height)
    minimumSize = preferredSize
    maximumSize = preferredSize
}

/** A click on [text] that hits no link runs [fold]: the text takes the clicks of the row it lies in. */
internal fun foldOnClick(text: JEditorPane, fold: () -> Unit) = text.onTextClick { if (!text.onLink(it.point)) fold() }

/** Asked of the document: a text without a cursor of its own reports the hand of the row around it. */
private fun JEditorPane.onLink(at: Point): Boolean {
    val html = document as? HTMLDocument ?: return false
    val offset = viewToModel2D(at)
    // Beside a line the offset is its nearest end, which may be a link the pointer is not on.
    if (abs(modelToView2D(offset).x - at.x) > getFontMetrics(font).charWidth('W')) return false
    return html.getCharacterElement(offset).attributes.getAttribute(HTML.Tag.A) != null
}

/** The review's status, then the commit and date it was set at, in grey. */
private fun PlanPanel.reviewLine(plan: Plan) = indented(card {
    row {
        label("Status: " + (plan.review?.status ?: ReviewStatus.NOT_DONE).label.replace('_', ' '))
        plan.review?.let { comment(listOfNotNull(it.commit, it.date).joinToString(" · ")) }
    }
})

private fun PlanPanel.blockerRow(b: Blocker) = itemRow(
    listOf(glyph(b.glyph, if (b.resolved) SUCCESS else UIUtil.getErrorForeground()), commentLabel(b.id)),
    card { markdown(PlanEdit.Title(b.id), b.text, null) },
    listOf(buttons(more(
        action(if (b.resolved) "Reopen" else "Resolve") { change { it.editBlocker(folderId, b.id) { x -> x.copy(resolved = !b.resolved) } } },
        action("Edit") { openEdit(PlanEdit.Title(b.id)) },
        action("Delete") { change { it.deleteEntry(folderId, b.id) } },
    ))),
    top = true,
)

private fun glyph(text: String, color: Color) = JBLabel(text).apply { foreground = color }

private val RequirementStatus.color: Color
    get() = when (this) {
        RequirementStatus.UNPROVEN -> JBUI.CurrentTheme.ContextHelp.FOREGROUND
        RequirementStatus.NOT_DONE -> UIUtil.getErrorForeground()
        RequirementStatus.PROVEN -> SUCCESS
    }

/** [values] as toggles in a submenu named [name], the [selected] one checked; picking another runs [set]. */
private fun <T> toggles(name: String, values: List<T>, label: (T) -> String, selected: (T) -> Boolean, set: (T) -> Unit) =
    DefaultActionGroup(name, values.map { v ->
        object : DumbAwareToggleAction(label(v)) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun isSelected(e: AnActionEvent) = selected(v)
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                if (!selected(v)) set(v)
            }
        }
    }).apply { isPopup = true }

private val SUCCESS = JBColor.namedColor("Label.successForeground", JBColor(0x368746, 0x50A661))

private const val ITEM_ARC = 10
private const val ITEM_GAP = 6
private const val ROW_TEXT_INSET = 4
