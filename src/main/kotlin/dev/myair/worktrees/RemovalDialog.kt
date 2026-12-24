package dev.myair.worktrees

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.text.HtmlBuilder
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Font
import javax.swing.Action
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * Shows [text] with its list in a scroll pane of its own, so the headline and what follows the list are always in sight:
 * the platform's message dialog squeezes everything into a few lines. [yes] names the OK button; null leaves only Close.
 */
class RemovalDialog(
    project: Project, title: String, private val icon: Icon, private val text: RemovalText, private val yes: String?,
) : DialogWrapper(project) {
    init {
        this.title = title
        yes?.let(::setOKButtonText)
        setCancelButtonText(if (yes == null) "Close" else "Cancel")
        init()
    }

    override fun createActions(): Array<Action> = if (yes == null) arrayOf(cancelAction) else arrayOf(okAction, cancelAction)

    override fun createCenterPanel(): JComponent {
        val above = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            add(JBLabel(text.headline).apply { font = JBUI.Fonts.label().deriveFont(Font.BOLD) }, BorderLayout.NORTH)
            text.lead?.let { add(JBLabel(it), BorderLayout.SOUTH) }
        }
        val content = JPanel(BorderLayout(0, JBUI.scale(10))).apply {
            add(above, BorderLayout.NORTH)
            add(rows(), BorderLayout.CENTER)
            if (text.after.isNotEmpty()) add(html(HtmlBuilder().apply { text.after.forEach { append(HtmlChunk.div().addText(it)) } }), BorderLayout.SOUTH)
        }
        return JPanel(BorderLayout(JBUI.scale(12), 0)).apply {
            add(JBLabel(icon).apply { verticalAlignment = SwingConstants.TOP }, BorderLayout.WEST)
            add(content, BorderLayout.CENTER)
        }
    }

    private fun rows(): JComponent {
        val list = html(HtmlBuilder().apply {
            for (row in text.rows) {
                append(HtmlChunk.div("margin-top: 6px").child(HtmlChunk.text(row.title).bold()))
                row.notes.forEach { append(HtmlChunk.div("margin-left: 16px").addText(it)) }
            }
        })
        return JBScrollPane(list).apply {
            border = JBUI.Borders.customLine(JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground(), 1)
            preferredSize = Dimension(JBUI.scale(WIDTH), (list.preferredSize.height + JBUI.scale(8)).coerceAtMost(JBUI.scale(MAX_LIST_HEIGHT)))
        }
    }

    /** Laid out at the dialog's width, so that its preferred height counts the wrapped lines. */
    private fun html(content: HtmlBuilder) = JEditorPane().apply {
        editorKit = HTMLEditorKitBuilder.simple()
        isEditable = false
        isOpaque = false
        font = UIUtil.getLabelFont()
        putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
        border = JBUI.Borders.empty(2, 8)
        text = content.wrapWithHtmlBody().toString()
        caretPosition = 0
        setSize(JBUI.scale(WIDTH - SCROLL_BAR), Short.MAX_VALUE.toInt())
        preferredSize = Dimension(JBUI.scale(WIDTH - SCROLL_BAR), preferredSize.height)
    }

    private companion object {
        const val WIDTH = 640
        const val MAX_LIST_HEIGHT = 380
        const val SCROLL_BAR = 20
    }
}
