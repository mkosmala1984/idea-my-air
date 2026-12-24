package dev.myair.sessioninput

import com.google.gson.JsonObject
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import dev.myair.sessionview.PermissionRequest
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.Graphics
import javax.swing.JButton
import javax.swing.JPanel

/**
 * A tool claude wants to use, what it would do, and the answers: allow it once, allow it with one of the changes claude
 * suggests, or deny it. It can be answered once [show] told what it would do.
 */
internal class PermissionCard(
    private val request: PermissionRequest, private val allow: (List<JsonObject>) -> Unit, private val deny: (String) -> Unit, leave: () -> Unit,
) : RequestCard("Claude asks for a permission", leave) {
    private val content = clear(VerticalLayout(JBUI.scale(6)))
    private var shown = false
    private val reason = JBTextField().apply {
        emptyText.text = "Reason for the denial, optional"
        isOpaque = false
        accessibleContext.accessibleName = "Reason for the denial"
    }

    /** In the order of the number keys. */
    private val buttons: List<JButton> = buildList {
        add(button("1  Allow", primary = true) { allow(emptyList()) })
        request.suggestions.forEach { suggestion ->
            val text = suggestionText(suggestion)
            add(button("${size + 1}  ${shortened(text, 90)}", tooltip = StringUtil.escapeXmlEntities(text)) { allow(listOf(suggestion)) })
        }
        add(button("${size + 1}  Deny") { deny(reason.text) })
    }

    init {
        add(content, BorderLayout.CENTER)
        add(clear(VerticalLayout(JBUI.scale(6))).apply {
            add(JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(4))).apply {
                isOpaque = false
                buttons.dropLast(1).forEach(::add)
            })
            add(clear(BorderLayout(JBUI.scale(6), 0)).apply {
                border = JBUI.Borders.empty(0, 6)
                add(buttons.last(), BorderLayout.WEST)
                add(reason, BorderLayout.CENTER)
            })
        }, BorderLayout.SOUTH)
        content.add(wrapped("Reading what it would change...", color = MUTED))
        listenToKeys()
        update()
    }

    fun show(text: PermissionText) {
        title.text = text.title
        content.removeAll()
        text.notes.forEach { content.add(wrapped(it, { JBUI.Fonts.label() }, MUTED)) }
        content.add(body(text.body))
        listenToKeys(content)
        shown = true
        update()
        revalidate()
        repaint()
    }

    private fun body(body: PermissionText.Body): Component = when (body) {
        is PermissionText.Plain -> framed(wrapped(body.text, if (body.mono) SessionLooks::monoFont else SessionLooks::font))
        is PermissionText.FileDiff -> clear(VerticalLayout(JBUI.scale(4))).apply {
            add(wrapped(body.file, SessionLooks::monoFont, MUTED))
            add(framed(DiffArea(body.lines.ifEmpty { listOf(" No change of the text") })))
        }
    }

    private fun framed(view: Component): Component = JPanel(BorderLayout()).apply {
        background = CODE
        border = JBUI.Borders.compound(JBUI.Borders.customLine(com.intellij.ui.JBColor.border()), JBUI.Borders.empty(6, 8))
        add(CappedScroll(view) { JBUI.scale(BODY_HEIGHT) }, BorderLayout.CENTER)
        (view as? javax.swing.text.JTextComponent)?.caretPosition = 0
    }

    override fun isReady() = shown

    override fun update() {
        buttons.forEach { it.isEnabled = armed }
        reason.isEnabled = armed
    }

    override fun chosen(number: Int) {
        if (armed) buttons.getOrNull(number - 1)?.doClick(0)
    }

    /** Enter answers nothing but in the field of the reason, which only a denial has. */
    override fun entered(from: Component) {
        if (from === reason && armed) deny(reason.text)
    }

    private companion object {
        const val BODY_HEIGHT = 240
    }
}

/** The lines of a diff on the colours of what they add and remove. */
private class DiffArea(private val lines: List<String>) : com.intellij.ui.components.JBTextArea(lines.joinToString("\n")) {
    init {
        inFont(SessionLooks::monoFont)
        isEditable = false
        isOpaque = false
        border = JBUI.Borders.empty()
    }

    override fun paintComponent(g: Graphics) {
        val clip = g.clipBounds
        for (line in clip.y / rowHeight..(clip.y + clip.height) / rowHeight) {
            g.color = when (lines.getOrNull(line)?.firstOrNull()) {
                '+' -> ADDED
                '-' -> REMOVED
                else -> continue
            }
            g.fillRect(clip.x, line * rowHeight, clip.width, rowHeight)
        }
        super.paintComponent(g)
    }
}
