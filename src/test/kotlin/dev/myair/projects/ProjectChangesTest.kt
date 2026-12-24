package dev.myair.projects

import dev.myair.store.ClaudeProject
import dev.myair.store.ProjectNote
import dev.myair.store.ThreadStartMode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class ProjectChangesTest {
    private val before = ClaudeProject(base = "main", model = "opus", effort = "high", addDirs = listOf("E:/a"))

    private fun edited(changes: String) = ProjectChanges.parse(changes).fold(before) { p, change -> (change as ProjectChange.Settings).edit(p) }

    private fun refusal(changes: String) = assertThrows(IllegalArgumentException::class.java) { ProjectChanges.parse(changes) }.message

    @Test
    fun `settings given replace their values, null clears one, the others stay`() {
        assertEquals(
            before.copy(start = ThreadStartMode.PROPOSE, maxThreads = 5, base = null, permissionMode = "plan", disabledMcpServers = listOf("jira")),
            edited("""[{"op":"set_settings","start":"propose","maxThreads":5,"base":null,"permissionMode":"plan","disabledMcpServers":["jira"]}]"""),
        )
        assertEquals(before.copy(model = null, effort = "low", addDirs = emptyList()), edited("""[{"op":"set_settings","model":null},{"op":"set_settings","effort":"low","addDirs":[]}]"""))
    }

    @Test
    fun `a new project has the settings given and the defaults for the rest`() {
        assertEquals(ClaudeProject(), ProjectChanges.newProject("{}"))
        assertEquals(ClaudeProject(start = ThreadStartMode.PROPOSE, base = "main"), ProjectChanges.newProject("""{"start":"propose","base":"main"}"""))
        fun refused(settings: String) = assertThrows(IllegalArgumentException::class.java) { ProjectChanges.newProject(settings) }.message
        assertEquals("maxThreads must be in 1..10, was 11", refused("""{"maxThreads":11}"""))
        assertEquals("unknown field(s) [threads]", refused("""{"threads":3}"""))
        assertEquals("unknown field(s) [op]", refused("""{"op":"pause"}"""))
        assertEquals("settings must be a JSON object", refused("[]"))
    }

    @Test
    fun `pause and resume change only that`() {
        assertEquals(before.copy(paused = true), edited("""[{"op":"pause"}]"""))
        assertEquals(before, edited("""[{"op":"pause"},{"op":"resume"}]"""))
    }

    @Test
    fun `notes and threads are named by what they are`() {
        assertEquals(
            listOf(ProjectChange.Remember(ProjectNote("retry-limits", "How often: twice", "Twice.\n\n- why")), ProjectChange.Forget("old"), ProjectChange.StopThread("T8")),
            ProjectChanges.parse("""[{"op":"remember","name":"retry-limits","description":"How often: twice","body":"\nTwice.\n\n- why\n"},{"op":"forget","name":"old"},{"op":"stop_thread","task":"T8"}]"""),
        )
    }

    @Test
    fun `a wrong change is refused by its number before any is applied`() {
        assertEquals("change 2: maxThreads must be in 1..10, was 11", refusal("""[{"op":"pause"},{"op":"set_settings","maxThreads":11}]"""))
        assertEquals("change 1: maxThreads must be in 1..10, was 0", refusal("""[{"op":"set_settings","maxThreads":0}]"""))
        assertEquals("change 1: 'maxThreads' must be a whole number", refusal("""[{"op":"set_settings","maxThreads":"3"}]"""))
        assertEquals("change 1: 'maxThreads' must be a whole number", refusal("""[{"op":"set_settings","maxThreads":2.5}]"""))
        assertEquals("change 1: unknown start 'now', expected one of [auto, propose]", refusal("""[{"op":"set_settings","start":"now"}]"""))
        assertEquals("change 1: unknown field(s) [threads]", refusal("""[{"op":"set_settings","threads":3}]"""))
        assertEquals("change 1: no setting given", refusal("""[{"op":"set_settings"}]"""))
        assertEquals("change 1: missing 'body'", refusal("""[{"op":"remember","name":"a","description":"b"}]"""))
        assertEquals("change 1: unknown op 'enable', expected set_settings, remember, forget, pause, resume or stop_thread", refusal("""[{"op":"enable"}]"""))
        assertEquals("changes must be a JSON array with at least one change", refusal("[]"))
    }
}
