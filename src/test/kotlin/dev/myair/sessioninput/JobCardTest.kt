package dev.myair.sessioninput

import dev.myair.claude.SessionStatus
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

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
}
