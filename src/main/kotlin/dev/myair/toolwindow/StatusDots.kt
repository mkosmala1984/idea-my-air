package dev.myair.toolwindow

import com.intellij.ui.JBColor
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.GraphicsUtil
import dev.myair.editor.NEEDS_INPUT_AMBER
import dev.myair.editor.UNREAD_BLUE
import dev.myair.folders.PlanStatus
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.geom.Arc2D
import java.awt.geom.Ellipse2D
import java.awt.geom.Line2D
import java.awt.geom.Path2D
import javax.swing.Icon

/** A tree row's status: an 8 px filled circle, or with [ring] a 10 px circle with a quarter left open. */
class StatusDot(private val color: Color, private val ring: Boolean = false) : Icon {
    override fun getIconWidth() = JBUIScale.scale(16)

    override fun getIconHeight() = JBUIScale.scale(16)

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            GraphicsUtil.setupAAPainting(g2)
            g2.color = color
            val cx = x + iconWidth / 2.0
            val cy = y + iconHeight / 2.0
            if (ring) {
                val r = JBUIScale.scale(5f).toDouble()
                g2.stroke = BasicStroke(JBUIScale.scale(1.6f))
                g2.draw(Arc2D.Double(cx - r, cy - r, 2 * r, 2 * r, 90.0, 270.0, Arc2D.OPEN))
            } else {
                val r = JBUIScale.scale(4f).toDouble()
                g2.fill(Ellipse2D.Double(cx - r, cy - r, 2 * r, 2 * r))
            }
        } finally {
            g2.dispose()
        }
    }
}

/** The colours of the session icons ([dev.myair.editor.sessionIcon]), so a group's dot names the status its rows show. */
val NEEDS_INPUT_DOT = StatusDot(NEEDS_INPUT_AMBER)
val UNREAD_DOT = StatusDot(UNREAD_BLUE)
val WORKING_DOT = StatusDot(Color(0xD97757), ring = true)

val Urgency.dot: Icon get() = when (this) {
    Urgency.NEEDS_INPUT -> NEEDS_INPUT_DOT
    Urgency.UNREAD -> UNREAD_DOT
    Urgency.WORKING -> WORKING_DOT
}

/**
 * A 16 px Linear-style outline circle for a [PlanStatus], matching the colours of [dev.myair.planview.PlanPanel]'s progress bar.
 */
private class PlanStatusIcon(private val status: PlanStatus) : Icon {
    override fun getIconWidth() = JBUIScale.scale(16)

    override fun getIconHeight() = JBUIScale.scale(16)

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            GraphicsUtil.setupAAPainting(g2)
            val cx = x + iconWidth / 2.0
            val cy = y + iconHeight / 2.0
            val r = JBUIScale.scale(5.5f).toDouble()
            val circle = Ellipse2D.Double(cx - r, cy - r, 2 * r, 2 * r)
            when (status) {
                PlanStatus.PENDING -> {
                    g2.color = PENDING_GREY
                    g2.stroke = roundStroke(1.4f)
                    g2.draw(circle)
                }
                PlanStatus.IN_PROGRESS -> {
                    g2.color = PROGRESS_TRACK
                    g2.stroke = roundStroke(1.5f)
                    g2.draw(circle)
                    g2.color = IN_PROGRESS_TERRA
                    g2.stroke = roundStroke(1.7f)
                    g2.draw(Arc2D.Double(cx - r, cy - r, 2 * r, 2 * r, 90.0, -270.0, Arc2D.OPEN))
                }
                PlanStatus.WAITING -> {
                    g2.color = NEEDS_INPUT_AMBER
                    g2.stroke = roundStroke(1.5f)
                    g2.draw(circle)
                    val dr = JBUIScale.scale(2.2f).toDouble()
                    g2.fill(Ellipse2D.Double(cx - dr, cy - dr, 2 * dr, 2 * dr))
                }
                PlanStatus.BLOCKED -> {
                    g2.color = BLOCKED_RED
                    g2.stroke = roundStroke(1.5f)
                    g2.draw(circle)
                    g2.stroke = roundStroke(1.6f)
                    val half = JBUIScale.scale(2.8f).toDouble()
                    g2.draw(Line2D.Double(cx - half, cy, cx + half, cy))
                }
                PlanStatus.DONE -> {
                    g2.color = DONE_GREEN
                    g2.stroke = roundStroke(1.5f)
                    g2.draw(circle)
                    val check = Path2D.Double().apply {
                        moveTo(cx - JBUIScale.scale(2.6f), cy + JBUIScale.scale(0.2f))
                        lineTo(cx - JBUIScale.scale(0.8f), cy + JBUIScale.scale(2.0f))
                        lineTo(cx + JBUIScale.scale(2.8f), cy - JBUIScale.scale(1.8f))
                    }
                    g2.draw(check)
                }
                PlanStatus.CANCELED -> {
                    g2.color = CANCELED_GREY
                    g2.stroke = roundStroke(1.35f)
                    g2.draw(circle)
                    val d = JBUIScale.scale(2.3f).toDouble()
                    g2.draw(Line2D.Double(cx - d, cy - d, cx + d, cy + d))
                    g2.draw(Line2D.Double(cx + d, cy - d, cx - d, cy + d))
                }
            }
        } finally {
            g2.dispose()
        }
    }

    private fun roundStroke(width: Float) = BasicStroke(JBUIScale.scale(width), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)

    private companion object {
        val PENDING_GREY = JBColor(0x8C95A2, 0x7F8590)
        val PROGRESS_TRACK = JBColor(0xD5D8DE, 0x4A4D52)
        val IN_PROGRESS_TERRA = Color(0xD97757)
        val BLOCKED_RED = JBColor(0xC75450, 0xDB5C5C)
        val DONE_GREEN = JBColor(0x4C8D5A, 0x5FA06C)
        val CANCELED_GREY = JBColor(0x9AA2AE, 0x6F737A)
    }
}

private val PLAN_STATUS_ICONS: Map<PlanStatus, Icon> = PlanStatus.entries.associateWith(::PlanStatusIcon)

internal fun planStatusIcon(status: PlanStatus): Icon = PLAN_STATUS_ICONS.getValue(status)
