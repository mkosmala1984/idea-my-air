package dev.myair.sessioninput

import dev.myair.sessionview.ModelChoice
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RunningSettingsTest {
    private val levels = listOf("low", "high")
    private val models = listOf(
        ModelChoice("default", "Default", "", "claude-opus-5-6", levels), ModelChoice("opus", "Opus 5.6", "", "claude-opus-5-6", levels),
        ModelChoice("claude-haiku-4-5", "Haiku 4.5", "", "claude-haiku-4-5", emptyList()),
    )

    @Test fun `the running model goes by its own name, not as the default`() {
        val running = RunningSettings(models, "claude-opus-5-6", "high", "default")
        assertEquals("Opus 5.6" to "Effort: High", running.modelText to running.effortText)
        assertNull(running.noEffort)
    }

    @Test fun `the effort cannot be changed without levels, and the reason is told`() {
        assertEquals("Haiku 4.5 has no effort levels", RunningSettings(models, "claude-haiku-4-5", null, null).noEffort)
        assertContains(RunningSettings(models, "someone-elses", null, null).noEffort!!, "someone-elses")
        assertEquals("Not known yet", RunningSettings(emptyList(), null, null, null).noEffort)
    }
}
