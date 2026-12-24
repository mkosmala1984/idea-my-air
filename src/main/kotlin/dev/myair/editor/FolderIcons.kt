package dev.myair.editor

import com.intellij.ui.AnimatedIcon
import com.intellij.ui.JBColor
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.GraphicsUtil
import dev.myair.claude.SessionStatus
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Shape
import java.awt.geom.Arc2D
import java.awt.geom.Area
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import java.awt.geom.Rectangle2D
import java.awt.geom.RoundRectangle2D
import javax.swing.Icon

/** A folder whose tab shows more than a session, each with a glyph of its own; a [PROJECT] is a plan whose manager runs threads. */
enum class FolderKind { PROJECT, PLAN, REVIEW, CANVAS, BOT }

/** What a session's icon tells; the later, the more it matters when one icon stands for several sessions. */
enum class SessionState { OFFLINE, IDLE, UNREAD, WORKING, NEEDS_INPUT }

fun sessionState(status: SessionStatus?, unread: Boolean): SessionState = when (status) {
    null -> SessionState.OFFLINE
    SessionStatus.WORKING -> SessionState.WORKING
    SessionStatus.NEEDS_INPUT -> SessionState.NEEDS_INPUT
    SessionStatus.IDLE -> if (unread) SessionState.UNREAD else SessionState.IDLE
}

/**
 * The glyph of [kind] in the colours of [sessionIcon]: grey without a process, orange with one, a turning arc in the corner
 * while it works, an amber mark when it needs input, a blue dot when its reply is unread.
 */
fun folderIcon(kind: FolderKind, state: SessionState = SessionState.OFFLINE): Icon = ICONS.getValue(kind to state)

private const val WORKING_STEPS = 8

internal fun workingFrames(kind: FolderKind): List<Icon> = List(WORKING_STEPS) { FolderIcon(kind, SessionState.WORKING, it) }

private val ICONS: Map<Pair<FolderKind, SessionState>, Icon> = FolderKind.entries.flatMap { kind ->
    SessionState.entries.map { state ->
        (kind to state) to if (state == SessionState.WORKING) AnimatedIcon(100, *workingFrames(kind).toTypedArray()) else FolderIcon(kind, state)
    }
}.toMap()

private val GREY = JBColor(0x6C707E, 0xCED0D6)
private val AMBER = JBColor(0xC98500, 0xF2C55C)
private val WORKING_ARC = JBColor(0xC2410C, 0xFF9B73)
private val MARK = Color(0x3B2900)

/** One icon on a 16 px grid; [step] turns the arc of a working one. */
private class FolderIcon(private val kind: FolderKind, private val state: SessionState, private val step: Int = 0) : Icon {
    override fun getIconWidth() = JBUIScale.scale(16)

    override fun getIconHeight() = JBUIScale.scale(16)

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            GraphicsUtil.setupAAPainting(g2)
            g2.translate(x, y)
            g2.scale(iconWidth / 16.0, iconHeight / 16.0)
            paintGlyph(g2)
            paintBadge(g2)
        } finally {
            g2.dispose()
        }
    }

    private fun paintGlyph(g: Graphics2D) {
        g.color = when (state) {
            SessionState.OFFLINE -> GREY
            SessionState.IDLE, SessionState.WORKING -> CLAUDE_ORANGE
            SessionState.UNREAD -> UNREAD_BLUE
            SessionState.NEEDS_INPUT -> AMBER
        }
        g.stroke = BasicStroke(if (state == SessionState.OFFLINE) 1.2f else 1.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        val outline = Area()
        GLYPHS.getValue(kind).forEach { outline.add(Area(g.stroke.createStrokedShape(it))) }
        // Left clear around the badge, on whatever background: a row may be selected or hovered.
        when (state) {
            SessionState.WORKING, SessionState.NEEDS_INPUT -> outline.subtract(Area(circle(BADGE, BADGE, 4.4)))
            SessionState.UNREAD -> outline.subtract(Area(circle(DOT_X, DOT_Y, 3.5)))
            SessionState.OFFLINE, SessionState.IDLE -> {}
        }
        g.fill(outline)
    }

    private fun paintBadge(g: Graphics2D) = when (state) {
        SessionState.OFFLINE, SessionState.IDLE -> {}
        SessionState.UNREAD -> g.fill(circle(DOT_X, DOT_Y, 2.4))
        SessionState.WORKING -> {
            g.color = WORKING_ARC
            g.stroke = BasicStroke(1.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g.draw(Arc2D.Double(BADGE - 2.8, BADGE - 2.8, 5.6, 5.6, 90.0 - step * 360.0 / WORKING_STEPS, 250.0, Arc2D.OPEN))
        }
        SessionState.NEEDS_INPUT -> {
            g.color = NEEDS_INPUT_AMBER
            g.fill(circle(BADGE, BADGE, 3.6))
            g.color = MARK
            g.fill(Rectangle2D.Double(BADGE - 0.6, BADGE - 2.2, 1.2, 2.6))
            g.fill(Rectangle2D.Double(BADGE - 0.6, BADGE + 1.1, 1.2, 1.2))
        }
    }
}

private const val BADGE = 12.2
private const val DOT_X = 12.6
private const val DOT_Y = 3.4

private fun circle(x: Double, y: Double, r: Double) = Ellipse2D.Double(x - r, y - r, 2 * r, 2 * r)

/** A line through [points], x and y in turn. */
private fun line(vararg points: Double): Shape = Path2D.Double().apply {
    moveTo(points[0], points[1])
    for (i in 2 until points.size step 2) lineTo(points[i], points[i + 1])
}

private val GLYPHS: Map<FolderKind, List<Shape>> = mapOf(
    // Three joined nodes.
    FolderKind.PROJECT to listOf(
        circle(8.0, 3.4, 1.9), circle(3.4, 12.0, 1.9), circle(12.6, 12.0, 1.9),
        line(7.1, 5.1, 4.3, 10.3), line(8.9, 5.1, 11.7, 10.3), line(5.3, 12.0, 10.7, 12.0),
    ),
    // A checklist.
    FolderKind.PLAN to listOf(
        line(1.8, 3.6, 3.0, 4.8, 5.1, 2.4), line(1.8, 8.2, 3.0, 9.4, 5.1, 7.0), circle(3.3, 13.0, 1.0),
        line(7.6, 3.8, 14.2, 3.8), line(7.6, 8.4, 14.2, 8.4), line(7.6, 13.0, 14.2, 13.0),
    ),
    // A check mark under a magnifying glass.
    FolderKind.REVIEW to listOf(circle(6.8, 6.8, 4.9), line(10.4, 10.4, 14.3, 14.3), line(4.6, 6.9, 6.2, 8.5, 9.0, 5.3)),
    // A window with a chart.
    FolderKind.CANVAS to listOf(
        RoundRectangle2D.Double(1.8, 2.4, 12.4, 11.2, 3.6, 3.6), line(1.8, 6.0, 14.2, 6.0), line(4.4, 11.0, 6.6, 8.6, 8.4, 10.2, 11.2, 7.6),
    ),
    // A robot's head.
    FolderKind.BOT to listOf(
        line(8.0, 2.0, 8.0, 4.5), RoundRectangle2D.Double(2.5, 4.5, 11.0, 8.5, 4.4, 4.4),
        line(6.0, 8.3, 6.0, 8.7), line(10.0, 8.3, 10.0, 8.7), line(6.0, 11.0, 10.0, 11.0),
    ),
)
