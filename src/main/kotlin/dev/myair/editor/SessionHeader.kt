package dev.myair.editor

import dev.myair.store.DEFAULT_PROFILE
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.impl.ActionButton
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.myair.claude.ClaudeSession
import dev.myair.claude.ContextLevel
import dev.myair.claude.contextMeter
import dev.myair.claude.formatTokens
import dev.myair.claude.formatUsd
import dev.myair.claude.subagentTokens
import dev.myair.toolwindow.briefCount
import dev.myair.toolwindow.projectName
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.GraphicsUtil
import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.nio.file.Path
import javax.swing.JPanel

/** Compact context-window meter shown in [SessionHeader]: short label [text], warning [level], and HTML [tooltip]. */
data class HeaderMeter(val text: String, val level: ContextLevel, val tooltip: String)

/** What the bar above a session tab's terminal says: the session's [title], [project] and [branch], what it is for ([about]), its brief's [count], its [profile] (null for default), and its context [meter]. */
data class HeaderText(
    val title: String,
    val project: Path,
    val branch: String?,
    val about: String?,
    val count: String?,
    val profile: String?,
    val meter: HeaderMeter? = null,
)

/** Compact context-window badge and breakdown tooltip for [session], or null when no usage has been scanned. */
fun headerMeter(session: ClaudeSession): HeaderMeter? {
    val meter = contextMeter(session) ?: return null
    val usage = session.usage ?: return null
    val cap = formatTokens(meter.window.capacity)
    val text = when {
        meter.compactedSinceLastReply -> "Compacted · $cap"
        meter.level == ContextLevel.CRITICAL -> "⚠ ${formatTokens(meter.contextTokens)}/$cap (${meter.percent}%)"
        else -> "${formatTokens(meter.contextTokens)}/$cap (${meter.percent}%)"
    }
    val lines = buildList {
        if (meter.compactedSinceLastReply) {
            val pre = meter.lastCompactionPreTokens?.let { " (was ${formatTokens(it)})" }.orEmpty()
            add("Context: compacted$pre · window $cap")
        } else {
            val suffix = if (meter.window.explicit1m || meter.window.inferred1m) " (1M)" else ""
            add("Context: ${formatTokens(meter.contextTokens)} / $cap (${meter.percent}%)$suffix")
        }
        meter.cacheHitPercent?.let { add("Cache hit: $it%") }
        meter.estimatedCostUsd?.let { add("Est. API cost: ${formatUsd(it)}") }
        add(
            "Tokens (${usage.apiCalls} calls): ${formatTokens(usage.inputTokens)} in · " +
                "${formatTokens(usage.outputTokens)} out · ${formatTokens(usage.cacheReadTokens)} cache read · " +
                "${formatTokens(usage.cacheCreationTokens)} cache write",
        )
        val sub = subagentTokens(session)
        if (sub > 0L) add("Subagents: ${formatTokens(sub)} tokens")
        if (meter.compactions > 0) {
            val pre = meter.lastCompactionPreTokens?.let { " (last at ${formatTokens(it)})" }.orEmpty()
            add("Compactions: ${meter.compactions}$pre")
        }
        when (meter.level) {
            ContextLevel.CRITICAL -> add("Near auto-compaction — consider Distill & Continue")
            ContextLevel.HIGH -> add("Heavy context — consider Distill & Continue")
            ContextLevel.NORMAL -> {}
        }
    }
    val html = lines.joinToString("<br>", "<html>", "</html>") { StringUtil.escapeXmlEntities(it) }
    return HeaderMeter(text, meter.level, html)
}

/** [about] is the brief's goal, else its task in progress (a Desktop plan has no goal). */
fun headerText(session: ClaudeSession, branch: String?) = HeaderText(
    session.title, session.project, branch, session.brief?.let { it.goal ?: it.current?.content }, briefCount(session.brief),
    session.profile.takeIf { it != DEFAULT_PROFILE }, headerMeter(session),
)

private val METER_HIGH_FG = JBColor(0xB45309, 0xFBBF24)
private val METER_HIGH_BG = JBColor(0xFEF3C7, 0x3D2E14)
private val METER_CRITICAL_FG = JBColor(0xB91C1C, 0xF87171)
private val METER_CRITICAL_BG = JBColor(0xFEE2E2, 0x3F1B1B)

/** Compact context meter label/pill rendered on the right of [SessionHeader] ahead of its action buttons. */
private class MeterBadge : JBLabel() {
    private var bgFill: Color? = null

    init {
        isOpaque = false
        font = JBUI.Fonts.smallFont()
        border = JBUI.Borders.empty(2, 6)
        isVisible = false
    }

    fun show(meter: HeaderMeter?) {
        if (meter == null) {
            isVisible = false
            text = ""
            toolTipText = null
            bgFill = null
            return
        }
        isVisible = true
        text = meter.text
        toolTipText = meter.tooltip
        when (meter.level) {
            ContextLevel.NORMAL -> {
                foreground = SimpleTextAttributes.GRAYED_ATTRIBUTES.fgColor
                bgFill = null
            }
            ContextLevel.HIGH -> {
                foreground = METER_HIGH_FG
                bgFill = METER_HIGH_BG
            }
            ContextLevel.CRITICAL -> {
                foreground = METER_CRITICAL_FG
                bgFill = METER_CRITICAL_BG
            }
        }
    }

    override fun paintComponent(g: Graphics) {
        val fill = bgFill
        if (fill != null) {
            val g2 = g.create() as Graphics2D
            try {
                GraphicsUtil.setupAAPainting(g2)
                val arc = JBUI.scale(8)
                g2.color = fill
                g2.fillRoundRect(0, 0, width, height, arc, arc)
            } finally {
                g2.dispose()
            }
        }
        super.paintComponent(g)
    }
}

/** The bar above a session tab's terminal, so the tab says which session it shows and what that session is for; [actions] are buttons at its right. */
class SessionHeader(actions: List<AnAction>, private val repaintLater: () -> Unit) : JPanel(BorderLayout()) {
    private val first = SimpleColoredComponent()
    private val second = SimpleColoredComponent()
    private val meterBadge = MeterBadge()
    private val actionButtons = actions.map { ActionButton(it, it.templatePresentation.clone(), PLACE, ActionToolbar.DEFAULT_MINIMUM_BUTTON_SIZE) }

    init {
        border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(6, 12))
        listOf(first, second).forEach {
            it.isOpaque = false
            it.ipad = JBUI.emptyInsets()
        }
        add(JPanel(BorderLayout()).apply {
            isOpaque = false
            add(first, BorderLayout.NORTH)
            add(second, BorderLayout.CENTER)
        }, BorderLayout.CENTER)
        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
            isOpaque = false
            add(meterBadge)
            actionButtons.forEach { add(it) }
        }
        // Kept at the top, beside the title, when the goal adds a second line.
        add(JPanel(BorderLayout()).apply { isOpaque = false; add(buttons, BorderLayout.NORTH) }, BorderLayout.EAST)
    }

    private companion object {
        const val PLACE = "MyAirSessionHeader"
    }

    fun show(text: HeaderText) {
        first.clear()
        first.font = JBFont.label().biggerOn(1f).asBold()
        first.append(text.title)
        val color = projectColor(text.project, repaintLater) ?: SimpleTextAttributes.GRAYED_ATTRIBUTES.fgColor
        first.append("   " + projectName(text.project), SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, color))
        listOfNotNull(text.branch, text.count, text.profile).forEach { first.append(" · $it", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
        second.clear()
        second.isVisible = text.about != null
        text.about?.let { second.append(it, SimpleTextAttributes.GRAYED_ATTRIBUTES) }
        toolTipText = text.about
        meterBadge.show(text.meter)
        actionButtons.forEach { it.update() }
        revalidate()
        repaint()
    }
}
