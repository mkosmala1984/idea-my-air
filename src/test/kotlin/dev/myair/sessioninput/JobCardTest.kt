package dev.myair.sessioninput

import dev.myair.claude.SessionStatus
import java.awt.Rectangle
import javax.swing.JButton
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class JobCardTest {
    @Test
    fun `a job that waits says for what`() {
        assertEquals("Claude waits for your permission to use Write: C:/a.txt", jobAsks("permission prompt", "Write", "C:/a.txt"))
        assertEquals("Claude waits for your permission", jobAsks("permission prompt", null, ""))
        assertEquals("Claude waits for your answer: Which colour?", jobAsks("input needed", "AskUserQuestion", "Which colour?"))
        assertEquals("Claude waits for you: dialog open", jobAsks("dialog open", null, ""))
        assertEquals("Claude waits for you", jobAsks(null, null, ""))
    }

    @Test
    fun `what a job does is told, and where it can be answered`() {
        val asks = JobState(SessionStatus.NEEDS_INPUT, "Claude waits for your permission")
        assertEquals("Claude waits for your permission", asks.title)
        assertContains(asks.meaning, "terminal")
        assertContains(JobState(SessionStatus.WORKING).title, "in the background")
        assertContains(JobState(SessionStatus.IDLE).meaning, "Stop it to write here")
        assertContains(JobState(null).title, "starting")
        assertContains(asks.copy(stopping = true).title, "stopping")
    }

    @Test
    fun `in a narrow tab both buttons are still there, the likelier first`() {
        for ((idle, first) in listOf(false to "Open in Terminal", true to "Stop Job and Write Here")) for (width in listOf(900, 200)) {
            val row = jobButtons(idle, {}, {})
            row.setSize(width, 1000)
            row.setSize(width, row.preferredSize.height)
            row.doLayout()
            assertEquals(first, (row.getComponent(0) as JButton).text)
            for (button in row.components) assertTrue(Rectangle(row.size).contains(button.bounds), "$width: ${button.bounds} in ${row.size}")
        }
    }
}
