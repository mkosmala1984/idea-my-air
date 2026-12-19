package dev.myair.worktrees

import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.myair.prompt.BAR
import dev.myair.prompt.CARD
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Insets
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JViewport
import javax.swing.Scrollable

internal val WT_BG: Color get() = UIUtil.getEditorPaneBackground()
internal val WT_CARD: JBColor = CARD
internal val WT_BAR: JBColor = BAR
internal val WT_ROW_SELECTED = JBColor(0xFFFFFF, 0x393C40)
internal val WT_ROW_HOVER = JBColor(0xF4F6FA, 0x34373B)

internal data class PillTone(val fg: JBColor, val bg: JBColor)

internal val WT_GREEN = PillTone(JBColor(0x15803D, 0x4ADE80), JBColor(0xDCFCE7, 0x163322))
internal val WT_AMBER = PillTone(JBColor(0xB45309, 0xFBBF24), JBColor(0xFEF3C7, 0x3D2E14))
internal val WT_ORANGE = PillTone(JBColor(0xC2410C, 0xFB923C), JBColor(0xFFEDD5, 0x3E2716))
internal val WT_BLUE = PillTone(JBColor(0x1D4ED8, 0x60A5FA), JBColor(0xDBEAFE, 0x1E2F4A))
internal val WT_RED = PillTone(JBColor(0xB91C1C, 0xF87171), JBColor(0xFEE2E2, 0x3F1B1B))
internal val WT_NEUTRAL = PillTone(JBColor(0x4B5563, 0x9CA3AF), JBColor(0xE6E8EC, 0x292B2E))

internal fun verdictTone(verdict: SafetyVerdict): PillTone = when (verdict) {
    SafetyVerdict.SAFE -> WT_GREEN
    SafetyVerdict.REVIEW -> WT_AMBER
    SafetyVerdict.ACTIVE -> WT_RED
}

internal fun importanceTone(importance: DiffImportance): PillTone = when (importance) {
    DiffImportance.DISPOSABLE -> WT_GREEN
    DiffImportance.UNCERTAIN -> WT_AMBER
    DiffImportance.IMPORTANT -> WT_RED
}

/** Vertical scrollable panel that tracks viewport width so cards and rows never trigger horizontal scrollbars. */
internal class VerticalTrackPanel(private val fillHeight: Boolean = false) : JPanel(), Scrollable {
    init {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
    }

    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() =
        fillHeight && (parent as? JViewport)?.let { it.height > preferredSize.height } == true

    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int) = JBUI.scale(28)
    override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int) = visibleRect.height
}

/** Small rounded semantic pill label (e.g. `PR #42 merged`, `2 dirty`, `1 LIVE`). */
internal class StatusPill(
    text: String,
    private val tone: PillTone,
    bold: Boolean = false,
) : JBLabel(text) {
    init {
        isOpaque = false
        foreground = tone.fg
        font = if (bold) JBUI.Fonts.smallFont().asBold() else JBUI.Fonts.smallFont()
        border = JBUI.Borders.empty(2, 7)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = tone.bg
            val arc = JBUI.scale(10)
            g2.fillRoundRect(0, 0, width, height, arc, arc)
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }
}

/** Clickable filter pill button for the top filter bar. */
internal class FilterPillButton(
    text: String,
    private val active: Boolean,
    private val accent: PillTone? = null,
    private val onClick: () -> Unit,
) : JBLabel(text) {
    private var hovered = false

    init {
        isOpaque = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        font = if (active) JBUI.Fonts.smallFont().asBold() else JBUI.Fonts.smallFont()
        foreground = when {
            active && accent != null -> accent.fg
            active -> UIUtil.getLabelForeground()
            else -> UIUtil.getContextHelpForeground()
        }
        border = JBUI.Borders.empty(4, 10)
        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                hovered = true
                repaint()
            }

            override fun mouseExited(e: MouseEvent) {
                hovered = false
                repaint()
            }

            override fun mouseClicked(e: MouseEvent) {
                if (e.button == MouseEvent.BUTTON1) onClick()
            }
        })
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(12)
            val bg = when {
                active && accent != null -> accent.bg
                active -> WT_ROW_SELECTED
                hovered -> WT_ROW_HOVER
                else -> WT_BAR
            }
            g2.color = bg
            g2.fillRoundRect(0, 0, width, height, arc, arc)
            if (active) {
                g2.color = accent?.fg ?: JBColor.border()
                g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
            }
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }
}

/** Rounded card container used inside the Inspector pane. */
internal class InspectorCard(
    private val bgColor: Color = WT_CARD,
    private val borderColor: Color = JBColor.border(),
    insets: Insets = JBUI.insets(10, 12),
) : JPanel() {
    init {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
        border = JBUI.Borders.empty(insets.top, insets.left, insets.bottom, insets.right)
    }

    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(10)
            g2.color = bgColor
            g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
            g2.color = borderColor
            g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }
}

/** Uppercase muted section header inside inspector cards. */
internal fun sectionHeaderLabel(text: String): JComponent = JBLabel(text).apply {
    font = JBFont.small().asBold()
    foreground = UIUtil.getContextHelpForeground()
    alignmentX = Component.LEFT_ALIGNMENT
    border = JBUI.Borders.emptyBottom(6)
}
