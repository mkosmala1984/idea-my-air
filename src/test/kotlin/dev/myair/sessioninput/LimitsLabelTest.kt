package dev.myair.sessioninput

import com.intellij.openapi.util.Disposer
import com.intellij.util.ui.WrapLayout
import dev.myair.sessionview.AccountLimits
import dev.myair.sessionview.LimitWindow
import dev.myair.sessionview.ModelLimit
import dev.myair.sessionview.UsageLimits
import org.junit.jupiter.api.Test
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.time.Instant
import java.time.ZoneOffset
import javax.swing.JPanel
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LimitsLabelTest {
    private val now = Instant.parse("2026-12-25T09:00:00Z")
    private val evening = Instant.parse("2026-12-25T12:20:00Z")
    private val friday = Instant.parse("2027-01-01T03:00:00Z")

    private fun limits(fiveHour: Int, week: Int) = UsageLimits(LimitWindow(fiveHour, evening), LimitWindow(week, friday), listOf(ModelLimit("Fable", LimitWindow(2, friday))), now)

    private fun texts(limits: UsageLimits?, at: Instant = now) = limitTexts(limits, at, ZoneOffset.UTC).map { texts -> texts.joinToString(" · ") { it.text } }

    @Test fun `both windows are shown, and where there is less room the one nearer to its end`() {
        assertEquals(listOf("5h 6% · 7d 1%", "5h 6%"), texts(limits(6, 1)))
        assertEquals(listOf("5h 6% · 7d 40%", "7d 40%"), texts(limits(6, 40)))
    }

    @Test fun `a limit that comes near is marked by a sign as well as by its level`() {
        fun first(used: Int) = limitTexts(limits(used, 1), now, ZoneOffset.UTC).first().first()
        assertEquals(
            listOf(LimitText("5h 79%", LimitLevel.NORMAL), LimitText("⚠ 5h 80%", LimitLevel.HIGH), LimitText("⚠ 5h 94%", LimitLevel.HIGH), LimitText("⚠ 5h 95%", LimitLevel.CRITICAL)),
            listOf(79, 80, 94, 95).map(::first),
        )
    }

    @Test fun `a reached limit tells when it starts anew where there is room`() =
        assertEquals(listOf("⚠ 5h 100% until 12:20 · 7d 30%", "⚠ 5h 100% · 7d 30%", "⚠ 5h 100% until 12:20", "⚠ 5h 100%"), texts(limits(100, 30)))

    @Test fun `a window that is over and an unknown account show nothing`() {
        assertEquals(listOf("7d 1%"), texts(limits(85, 1), evening))
        assertEquals(emptyList(), texts(limits(85, 1), friday))
        assertEquals(emptyList(), texts(null))
    }

    @Test fun `the tooltip has every window with its reset, the day where it is another, and the time of reading`() = assertEquals(
        listOf(
            "5-hour limit: 6% used, starts anew 12:20", "Weekly limit: 1% used, starts anew Fri, Jan 1, 03:00",
            "Weekly limit of Fable: 2% used, starts anew Fri, Jan 1, 03:00", "Read 09:00",
        ),
        limitLines(limits(6, 1), now, ZoneOffset.UTC),
    )

    @Test fun `a narrow row gives up the farther window, then both, before the chips`() {
        val future = Instant.now().plusSeconds(3600)
        val account = AccountLimits({ problem, cause -> throw AssertionError(problem, cause) })
        account.tell(UsageLimits(LimitWindow(6, future), LimitWindow(40, future), emptyList(), now))
        val parent = Disposer.newDisposable()
        try {
            val limits = LimitsLabel(account, parent) { null }
            fun box(width: Int) = JPanel().apply { preferredSize = Dimension(width, 20) }
            val settings = JPanel(WrapLayout(FlowLayout.LEFT, 2, 3)).apply { repeat(3) { add(box(100)) } }
            val ending = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply { add(limits); add(box(70)) }
            val row = JPanel(LimitsRow(settings, limits, ending)).apply { add(settings, BorderLayout.CENTER); add(ending, BorderLayout.EAST) }
            fun shown(width: Int): String {
                row.setSize(width, 30)
                row.doLayout()
                // The chips keep what they need for one line whenever anything is shown beside them.
                if (limits.isVisible) assertTrue(settings.width >= 308, "chips in ${settings.width} of $width")
                return if (limits.isVisible) limits.getCharSequence(false).toString() else ""
            }
            assertEquals(listOf("5h 6% · 7d 40%", "7d 40%", ""), (700 downTo 300).map(::shown).distinct())
            assertEquals("5h 6% · 7d 40%", shown(700))
        } finally {
            Disposer.dispose(parent)
        }
    }
}
