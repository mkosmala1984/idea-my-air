package dev.myair.sessioninput

import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.myair.prompt.onButtonClick
import dev.myair.sessionview.PermissionRequest
import dev.myair.sessionview.Question
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.Font
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import javax.swing.JPanel
import javax.swing.JToggleButton
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent

/** The questions of one request, all at once; they are sent together when each has an answer. */
internal class QuestionCard(
    request: PermissionRequest, private val answer: (Map<String, String>) -> Unit, private val dismiss: () -> Unit, leave: () -> Unit,
) : RequestCard(heading(request), leave) {
    private val answers = QuestionAnswers(request.questions)
    private val send = button("Answer", primary = true, tooltip = "Enter") { submit() }
    private val close = button("Dismiss", tooltip = "Tell Claude there is no answer") { dismiss() }

    /** Text is being put in a field by code. */
    private var syncing = false
    private val blocks = request.questions.mapIndexed(::Block)

    init {
        val column = ScrolledColumn(VerticalLayout(JBUI.scale(12)))
        blocks.forEach(column::add)
        val scroll = CappedScroll(column) { maxOf(JBUI.scale(160), (SwingUtilities.getWindowAncestor(this)?.height ?: 0) / 2) }
        scroll.horizontalScrollBarPolicy = com.intellij.ui.components.JBScrollPane.HORIZONTAL_SCROLLBAR_NEVER
        add(scroll, BorderLayout.CENTER)
        add(clear(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply { add(send); add(close) }, BorderLayout.SOUTH)
        listenToKeys()
        update()
    }

    override fun isReady() = true

    override fun update() {
        send.isEnabled = armed && answers.complete
        close.isEnabled = armed
        syncing = true
        try {
            blocks.forEach { it.sync() }
        } finally {
            syncing = false
        }
    }

    override fun chosen(number: Int) = pick(answers.active, number - 1)

    /** Enter goes to the next question without an answer, and from the last one sends them. */
    override fun entered(from: Component) {
        if (answers.complete) return submit()
        if (answers.answered(answers.active) && answers.advance()) blocks[answers.active].scrollRectToVisible(blocks[answers.active].bounds)
        takeFocus()
        update()
    }

    private fun submit() {
        if (armed && answers.complete) answer(answers.answers())
    }

    /** [option] after the last one is the answer in the user's own words. */
    private fun pick(question: Int, option: Int) {
        if (!armed) return
        answers.activate(question)
        val asked = answers.questions[question]
        when {
            option in asked.options.indices -> {
                answers.choose(question, option)
                if (!asked.multiSelect) answers.advance()
            }
            option == asked.options.size -> blocks[question].own.requestFocusInWindow()
        }
        update()
    }

    private inner class Block(private val index: Int, private val question: Question) : JPanel(VerticalLayout(JBUI.scale(3))) {
        private val options: List<JToggleButton> = question.options.indices.map { i ->
            (if (question.multiSelect) JBCheckBox() else JBRadioButton()).plainText().apply {
                isOpaque = false
                font = SessionLooks.font
                addActionListener { pick(index, i); update() }
            }
        }
        val own = JBTextField().apply {
            isOpaque = false
            accessibleContext.accessibleName = "Your own answer"
            document.addDocumentListener(object : DocumentAdapter() {
                override fun textChanged(e: DocumentEvent) {
                    if (syncing) return
                    answers.answerOwn(index, text)
                    // The field may not be changed from its own listener.
                    SwingUtilities.invokeLater { this@QuestionCard.update() }
                }
            })
            addFocusListener(object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) { answers.activate(index); this@QuestionCard.update() }
            })
        }

        init {
            isOpaque = false
            val several = if (question.multiSelect) "  (choose any number)" else ""
            add(wrapped(question.text + several, SessionLooks.font.deriveFont(Font.BOLD)))
            question.options.forEachIndexed { i, option ->
                add(options[i])
                if (option.description.isNotBlank()) add(wrapped(option.description, JBUI.Fonts.label(), MUTED).apply {
                    border = JBUI.Borders.emptyLeft(26)
                    isFocusable = false
                    onButtonClick { pick(index, i) }
                })
            }
            add(clear(BorderLayout()).apply { border = JBUI.Borders.empty(3, 3, 0, 3); add(own, BorderLayout.CENTER) })
        }

        fun sync() {
            // The numbers stand where the keys work: at one question at a time.
            val numbered = index == answers.active
            options.forEachIndexed { i, button ->
                button.isSelected = answers.isChosen(index, i)
                button.text = if (numbered) "${i + 1}  ${question.options[i].label}" else question.options[i].label
                button.foreground = UIUtil.getLabelForeground()
            }
            own.emptyText.text = (if (numbered) "${options.size + 1}  " else "") + "Your own answer"
            if (own.text != answers.ownAnswer(index)) own.text = answers.ownAnswer(index)
        }
    }

    private companion object {
        fun heading(request: PermissionRequest): String {
            val who = if (request.agentId == null) "Claude" else "A subagent"
            return if (request.questions.size == 1) "$who has a question" else "$who has ${request.questions.size} questions"
        }
    }
}
