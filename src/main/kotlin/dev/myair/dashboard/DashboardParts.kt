package dev.myair.dashboard

import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.myair.claude.ClaudeSession
import dev.myair.claude.ContextLevel
import dev.myair.claude.contextMeter
import dev.myair.claude.formatTokens
import dev.myair.claude.formatUsd
import dev.myair.editor.NEEDS_INPUT_AMBER
import dev.myair.editor.UNREAD_BLUE
import dev.myair.editor.projectColor
import dev.myair.planview.sessionIcon
import dev.myair.folders.PlanStatus
import dev.myair.prompt.BAR
import dev.myair.prompt.CARD
import dev.myair.prompt.Rounded
import dev.myair.toolwindow.PaneFont
import dev.myair.toolwindow.shortAge
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.time.Instant
import javax.swing.BoxLayout
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.JViewport
import javax.swing.Scrollable
import javax.swing.SwingConstants

internal val DECK_BG: Color get() = UIUtil.getEditorPaneBackground()
internal val DECK_CARD: JBColor = CARD
internal val DECK_BAR: JBColor = BAR
internal val ROW_SELECTED = JBColor(0xFFFFFF, 0x393C40)
internal val ROW_HOVER = JBColor(0xF4F6FA, 0x34373B)

internal data class SemanticTone(val fg: JBColor, val bg: JBColor)

internal val TONE_AMBER = SemanticTone(JBColor(0xB45309, 0xFBBF24), JBColor(0xFEF3C7, 0x3D2E14))
internal val TONE_BLUE = SemanticTone(JBColor(0x1D4ED8, 0x60A5FA), JBColor(0xDBEAFE, 0x1E2F4A))
internal val TONE_ORANGE = SemanticTone(JBColor(0xC2410C, 0xFB923C), JBColor(0xFFEDD5, 0x3E2716))
internal val TONE_GREEN = SemanticTone(JBColor(0x15803D, 0x4ADE80), JBColor(0xDCFCE7, 0x163322))
internal val TONE_RED = SemanticTone(JBColor(0xB91C1C, 0xF87171), JBColor(0xFEE2E2, 0x3F1B1B))
internal val TONE_NEUTRAL = SemanticTone(JBColor(0x4B5563, 0x9CA3AF), JBColor(0xE6E8EC, 0x292B2E))

internal fun chipTone(chip: Chip): SemanticTone = when (chip) {
    Chip.Uncommitted -> TONE_ORANGE
    Chip.Unpushed -> TONE_BLUE
    Chip.Asks -> TONE_AMBER
    is Chip.PlanTask -> if (chip.status == PlanStatus.WAITING || chip.status == PlanStatus.BLOCKED) TONE_AMBER else TONE_BLUE
    is Chip.Merged -> TONE_GREEN
    is Chip.GitError -> TONE_RED
    is Chip.Verdict -> when (chip.verdict) {
        Verdict.DONE -> TONE_GREEN
        Verdict.OPEN -> TONE_AMBER
        Verdict.UNCLEAR -> TONE_NEUTRAL
    }
    is Chip.BriefTasks -> TONE_NEUTRAL
    is Chip.AnalysisFailed -> TONE_RED
    Chip.Pending -> TONE_NEUTRAL
}

/** A scroll-aware vertical container whose width tracks its viewport so text wraps without horizontal scroll. */
internal class VerticalScrollPanel(private val fillHeight: Boolean = false) : JPanel(), Scrollable {
    init {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
    }

    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() =
        fillHeight && (parent as? JViewport)?.let { it.height > preferredSize.height } == true
    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableUnitIncrement(visible: Rectangle, orientation: Int, direction: Int) = JBUI.scale(16)
    override fun getScrollableBlockIncrement(visible: Rectangle, orientation: Int, direction: Int) =
        if (orientation == SwingConstants.VERTICAL) visible.height else visible.width
}

/** A compact rounded semantic pill showing [text] in [tone] colors. */
internal class StatusPill(
    text: String,
    private val tone: SemanticTone,
    tooltip: String? = null,
    icon: Icon? = null,
) : JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)) {
    init {
        isOpaque = false
        border = JBUI.Borders.empty(2, 6)
        toolTipText = tooltip
        val label = JBLabel(text, icon, SwingConstants.LEFT).apply {
            foreground = tone.fg
            font = JBUI.Fonts.smallFont()
            toolTipText = tooltip
        }
        add(label)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = tone.bg
        val arc = JBUI.scale(10)
        g2.fillRoundRect(0, 0, width, height, arc, arc)
        g2.dispose()
    }
}

/** Small colored square dot matching the session's project palette. */
internal class ProjectDot(private val color: Color) : JComponent() {
    override fun getPreferredSize() = Dimension(JBUI.scale(8), JBUI.scale(8))
    override fun getMinimumSize() = preferredSize
    override fun getMaximumSize() = preferredSize

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = color
        g2.fillOval(0, 0, width, height)
        g2.dispose()
    }
}

/** Segmented lens tab in the top header with label and count badge. */
internal class LensTabButton(
    label: String,
    count: Int,
    private var active: Boolean,
    private val onClick: () -> Unit,
) : JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)) {
    private var hovered = false

    init {
        isOpaque = false
        border = JBUI.Borders.empty(5, 10)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        val titleLabel = JBLabel(label).apply {
            font = if (active) JBUI.Fonts.label().asBold() else JBUI.Fonts.label()
            foreground = if (active) UIUtil.getLabelForeground() else UIUtil.getContextHelpForeground()
        }
        val countLabel = JBLabel(count.toString()).apply {
            font = JBUI.Fonts.smallFont()
            foreground = if (active) UIUtil.getLabelForeground() else UIUtil.getContextHelpForeground()
        }
        add(titleLabel)
        add(countLabel)
        val mouse = object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) { hovered = true; repaint() }
            override fun mouseExited(e: MouseEvent) { hovered = false; repaint() }
            override fun mousePressed(e: MouseEvent) { onClick() }
        }
        addMouseListener(mouse)
        titleLabel.addMouseListener(mouse)
        countLabel.addMouseListener(mouse)
    }

    override fun paintComponent(g: Graphics) {
        if (!active && !hovered) return
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val arc = JBUI.scale(8)
        if (active) {
            g2.color = ROW_SELECTED
            g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
            g2.color = JBColor.border()
            g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
        } else {
            g2.color = JBUI.CurrentTheme.ActionButton.hoverBackground()
            g2.fillRoundRect(0, 0, width, height, arc, arc)
        }
        g2.dispose()
    }
}

/** Clickable counter chip in the Flight Strip: dimmed when zero, semantically tinted when non-zero. */
internal class FlightCounterChip(
    label: String,
    count: Int,
    private val tone: SemanticTone,
    tooltip: String? = null,
    private val onClick: () -> Unit,
) : JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(5), 0)) {
    private val active = count > 0
    private var hovered = false

    init {
        isOpaque = false
        border = JBUI.Borders.empty(3, 8)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        toolTipText = tooltip
        val countLbl = JBLabel(count.toString()).apply {
            font = JBUI.Fonts.smallFont().asBold()
            foreground = if (active) tone.fg else UIUtil.getContextHelpForeground()
            toolTipText = tooltip
        }
        val textLbl = JBLabel(label).apply {
            font = JBUI.Fonts.smallFont()
            foreground = if (active) tone.fg else UIUtil.getContextHelpForeground()
            toolTipText = tooltip
        }
        add(countLbl)
        add(textLbl)
        val mouse = object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) { hovered = true; repaint() }
            override fun mouseExited(e: MouseEvent) { hovered = false; repaint() }
            override fun mousePressed(e: MouseEvent) { onClick() }
        }
        addMouseListener(mouse)
        countLbl.addMouseListener(mouse)
        textLbl.addMouseListener(mouse)
    }

    override fun paintComponent(g: Graphics) {
        if (!active && !hovered) return
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val arc = JBUI.scale(10)
        g2.color = if (active) tone.bg else JBUI.CurrentTheme.ActionButton.hoverBackground()
        g2.fillRoundRect(0, 0, width, height, arc, arc)
        if (hovered && active) {
            g2.color = tone.fg
            g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
        }
        g2.dispose()
    }
}

/** Clickable filter pill for signal filtering in Open Work. */
internal class FilterPill(
    label: String,
    private val selected: Boolean,
    private val onClick: () -> Unit,
) : JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)) {
    private var hovered = false

    init {
        isOpaque = false
        border = JBUI.Borders.empty(2, 8)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        val lbl = JBLabel(label).apply {
            font = if (selected) JBUI.Fonts.smallFont().asBold() else JBUI.Fonts.smallFont()
            foreground = if (selected) TONE_BLUE.fg else UIUtil.getContextHelpForeground()
        }
        add(lbl)
        val mouse = object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) { hovered = true; repaint() }
            override fun mouseExited(e: MouseEvent) { hovered = false; repaint() }
            override fun mousePressed(e: MouseEvent) { onClick() }
        }
        addMouseListener(mouse)
        lbl.addMouseListener(mouse)
    }

    override fun paintComponent(g: Graphics) {
        if (!selected && !hovered) return
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val arc = JBUI.scale(10)
        g2.color = if (selected) TONE_BLUE.bg else JBUI.CurrentTheme.ActionButton.hoverBackground()
        g2.fillRoundRect(0, 0, width, height, arc, arc)
        g2.dispose()
    }
}

/** Selectable row container with hover highlight, active selection background, and 3 px left accent bar. */
internal class SelectableRowPanel(
    private val accent: Color?,
    private val onSelect: () -> Unit,
    private val onOpen: () -> Unit,
) : JPanel(BorderLayout()) {
    var selected: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                repaint()
            }
        }
    private var hovered = false

    init {
        isOpaque = false
        alignmentX = 0f
        border = JBUI.Borders.empty(6, 12, 6, 10)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
    }

    fun wireInteractions() {
        val adapter = object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                hovered = true
                repaint()
            }

            override fun mouseExited(e: MouseEvent) {
                hovered = false
                repaint()
            }

            override fun mousePressed(e: MouseEvent) {
                if (e.button == MouseEvent.BUTTON1) {
                    onSelect()
                    if (e.clickCount >= 2) onOpen()
                }
            }
        }
        attachRowListeners(this, adapter)
    }

    private fun attachRowListeners(comp: Component, adapter: MouseAdapter) {
        if (comp is JButton || comp is ActionLink) return
        comp.addMouseListener(adapter)
        if (comp is java.awt.Container) {
            for (child in comp.components) attachRowListeners(child, adapter)
        }
    }

    override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)

    override fun paintComponent(g: Graphics) {
        if (!selected && !hovered) return
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = if (selected) ROW_SELECTED else ROW_HOVER
        g2.fillRect(0, 0, width, height)
        if (selected) {
            g2.color = accent ?: UIUtil.getTreeSelectionBackground(true)
            g2.fillRect(0, 0, JBUI.scale(3), height)
        }
        g2.dispose()
    }
}

/** Builds a lightweight session row for Pulse, Open Work, or Cleanup. */
internal fun sessionListRow(
    session: ClaudeSession,
    status: dev.myair.claude.SessionStatus?,
    unread: Boolean,
    pills: PillCap,
    subtitle: String?,
    accent: Color?,
    projColor: Color?,
    now: Instant,
    onSelect: () -> Unit,
    onOpen: () -> Unit,
    trailingAction: JComponent? = null,
): SelectableRowPanel {
    val row = SelectableRowPanel(accent, onSelect, onOpen)
    val left = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
    }
    val topLine = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
        isOpaque = false
        alignmentX = 0f
    }
    topLine.add(JBLabel(sessionIcon(session.id, status, unread)))
    projColor?.let { topLine.add(ProjectDot(it)) }
    val titleLabel = JBLabel(session.title).apply {
        font = if (unread) JBUI.Fonts.label().asBold() else JBUI.Fonts.label()
    }
    topLine.add(titleLabel)
    for (chip in pills.shown) {
        val tip = when (chip) {
            is Chip.GitError -> chip.message
            is Chip.AnalysisFailed -> chip.message
            else -> null
        }
        topLine.add(StatusPill(chipText(chip), chipTone(chip), tip))
    }
    if (pills.overflow > 0) {
        topLine.add(StatusPill("+${pills.overflow}", TONE_NEUTRAL))
    }
    if (pills.pending) {
        topLine.add(JBLabel("…").apply {
            foreground = UIUtil.getContextHelpForeground()
            font = JBUI.Fonts.smallFont()
            toolTipText = "Checking git…"
        })
    }
    left.add(topLine)
    if (!subtitle.isNullOrBlank()) {
        left.add(JBLabel(subtitle).apply {
            alignmentX = 0f
            border = JBUI.Borders.empty(2, 22, 0, 0)
            foreground = UIUtil.getContextHelpForeground()
            font = JBUI.Fonts.smallFont()
        })
    }
    val right = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
        isOpaque = false
        contextMeter(session)?.takeIf { it.level != ContextLevel.NORMAL }?.let { m ->
            val tone = if (m.level == ContextLevel.CRITICAL) TONE_RED else TONE_AMBER
            val label = if (m.level == ContextLevel.CRITICAL) "⚠ ${m.percent}% ctx" else "${m.percent}% ctx"
            val tip = buildString {
                append("Context: ${formatTokens(m.contextTokens)}/${formatTokens(m.window.capacity)} (${m.percent}%)")
                m.cacheHitPercent?.let { append(" · Cache hit: $it%") }
                m.estimatedCostUsd?.let { append(" · Est. ${formatUsd(it)}") }
            }
            add(StatusPill(label, tone, tip))
        }
        add(JBLabel(shortAge(session.lastMessage, now)).apply {
            foreground = UIUtil.getContextHelpForeground()
            font = JBUI.Fonts.smallFont()
        })
        trailingAction?.let(::add)
    }
    row.add(left, BorderLayout.CENTER)
    row.add(right, BorderLayout.EAST)
    row.wireInteractions()
    return row
}

/** Generic selectable row for Plans, Reviews, Scheduled Alerts, and Orphaned Worktrees. */
internal fun attentionListRow(
    icon: Icon,
    title: String,
    pills: List<Triple<String, SemanticTone, String?>>,
    subtitle: String?,
    trailingText: String?,
    accent: Color?,
    boldTitle: Boolean = false,
    trailingAction: JComponent? = null,
    onSelect: () -> Unit,
    onOpen: () -> Unit,
): SelectableRowPanel {
    val row = SelectableRowPanel(accent, onSelect, onOpen)
    val left = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
    }
    val topLine = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
        isOpaque = false
        alignmentX = 0f
    }
    topLine.add(JBLabel(icon))
    topLine.add(JBLabel(title).apply {
        font = if (boldTitle) JBUI.Fonts.label().asBold() else JBUI.Fonts.label()
    })
    for ((text, tone, tip) in pills) {
        topLine.add(StatusPill(text, tone, tip))
    }
    left.add(topLine)
    if (!subtitle.isNullOrBlank()) {
        left.add(JBLabel(subtitle).apply {
            alignmentX = 0f
            border = JBUI.Borders.empty(2, 22, 0, 0)
            foreground = UIUtil.getContextHelpForeground()
            font = JBUI.Fonts.smallFont()
        })
    }
    if (trailingText != null || trailingAction != null) {
        val right = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            trailingText?.let {
                add(JBLabel(it).apply {
                    foreground = UIUtil.getContextHelpForeground()
                    font = JBUI.Fonts.smallFont()
                })
            }
            trailingAction?.let(::add)
        }
        row.add(right, BorderLayout.EAST)
    }
    row.add(left, BorderLayout.CENTER)
    row.wireInteractions()
    return row
}

/** Section header inside the list pane. */
internal fun listSectionHeader(title: String, count: Int, tone: SemanticTone? = null, trailing: JComponent? = null): JPanel {
    return object : JPanel(BorderLayout()) {
        override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
    }.apply {
        isOpaque = false
        alignmentX = 0f
        border = JBUI.Borders.empty(12, 12, 4, 10)
        val left = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(JBLabel(title).apply {
                font = JBUI.Fonts.label(13f).asBold()
                if (tone != null) foreground = tone.fg
            })
            add(JBLabel(count.toString()).apply {
                font = JBUI.Fonts.smallFont()
                foreground = UIUtil.getContextHelpForeground()
            })
        }
        add(left, BorderLayout.WEST)
        trailing?.let { add(it, BorderLayout.EAST) }
    }
}

/** Area sub-header inside Open Work. */
internal fun areaGroupHeader(name: String, count: Int): JPanel {
    return object : JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)) {
        override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
    }.apply {
        isOpaque = false
        alignmentX = 0f
        border = JBUI.Borders.empty(10, 12, 2, 10)
        add(JBLabel(name).apply {
            font = JBUI.Fonts.smallFont().asBold()
            foreground = UIUtil.getContextHelpForeground()
        })
        add(JBLabel("($count)").apply {
            font = JBUI.Fonts.smallFont()
            foreground = UIUtil.getContextHelpForeground()
        })
    }
}

/** Rounded white/elevated card inside the Live Triage Inspector. */
internal fun inspectorCard(title: String? = null, trailing: JComponent? = null, fill: (JPanel) -> Unit): JComponent {
    val outer = Rounded(ROW_SELECTED, JBUI.scale(10), squareTop = false).apply {
        layout = BorderLayout()
        alignmentX = 0f
        border = JBUI.Borders.empty(10, 12)
    }
    val inner = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
    }
    if (title != null || trailing != null) {
        val header = object : JPanel(BorderLayout()) {
            override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
        }.apply {
            isOpaque = false
            alignmentX = 0f
            border = JBUI.Borders.emptyBottom(6)
            title?.let {
                add(JBLabel(it).apply {
                    font = JBUI.Fonts.smallFont().asBold()
                    foreground = UIUtil.getContextHelpForeground()
                }, BorderLayout.WEST)
            }
            trailing?.let { add(it, BorderLayout.EAST) }
        }
        inner.add(header)
    }
    fill(inner)
    outer.add(inner, BorderLayout.CENTER)
    return object : JPanel(BorderLayout()) {
        override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
    }.apply {
        isOpaque = false
        alignmentX = 0f
        border = JBUI.Borders.emptyBottom(8)
        add(outer, BorderLayout.CENTER)
    }
}

/** Read-only wrapped text block inside the Inspector that wraps cleanly and allows copying. */
internal fun wrappedText(text: String, muted: Boolean = false, bold: Boolean = false): JTextArea {
    return JTextArea(text).apply {
        isEditable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        border = JBUI.Borders.empty()
        alignmentX = 0f
        font = if (bold) JBUI.Fonts.label().asBold() else JBUI.Fonts.label()
        foreground = if (muted) UIUtil.getContextHelpForeground() else UIUtil.getLabelForeground()
    }
}

/** Horizontal subtle divider. */
internal fun thinDivider(): JComponent = object : JComponent() {
    override fun getPreferredSize() = Dimension(0, 1)
    override fun getMaximumSize() = Dimension(Int.MAX_VALUE, 1)
    override fun paintComponent(g: Graphics) {
        g.color = JBColor.border()
        g.fillRect(0, 0, width, height)
    }
}

/** Subscribes to font-scale and look-and-feel updates for the dashboard editor. */
internal fun subscribeAppearance(parent: Disposable, onChange: () -> Unit) {
    PaneFont.subscribe(parent) { onChange() }
    ApplicationManager.getApplication().messageBus.connect(parent).subscribe(
        LafManagerListener.TOPIC,
        LafManagerListener { onChange() },
    )
}

internal fun semanticAccentFor(row: Row): Color? = when {
    row.chips.any { it is Chip.GitError || it is Chip.AnalysisFailed } -> TONE_RED.fg
    row.chips.any { it is Chip.Uncommitted } -> TONE_ORANGE.fg
    row.chips.any { it is Chip.Asks || (it is Chip.PlanTask && (it.status == PlanStatus.WAITING || it.status == PlanStatus.BLOCKED)) } -> TONE_AMBER.fg
    row.chips.any { it is Chip.Unpushed } -> TONE_BLUE.fg
    row.chips.any { it is Chip.Merged } || (row.analysis as? RowAnalysis.Current)?.verdict == Verdict.DONE -> TONE_GREEN.fg
    else -> null
}

internal fun pulseAccentFor(item: PulseSession): Color? = when {
    item.status == dev.myair.claude.SessionStatus.NEEDS_INPUT -> NEEDS_INPUT_AMBER
    item.unread -> UNREAD_BLUE
    item.status == dev.myair.claude.SessionStatus.WORKING -> TONE_ORANGE.fg
    else -> null
}

internal fun cachedProjectColor(session: ClaudeSession, onRead: () -> Unit): Color? =
    projectColor(session.project, onRead)
