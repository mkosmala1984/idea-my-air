package dev.myair.projects

import dev.myair.claude.Brief
import dev.myair.claude.BriefTask
import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import dev.myair.claude.TaskStatus
import dev.myair.folders.Milestone
import dev.myair.folders.Plan
import dev.myair.folders.PlanStatus
import dev.myair.folders.PlanTask
import dev.myair.store.ClaudeProject
import dev.myair.store.ProjectSnapshot
import dev.myair.store.ReportKind
import dev.myair.store.ThreadRecord
import dev.myair.store.ThreadReport
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Instant

class ProjectViewTest {
    private val started = Instant.parse("2026-12-24T10:00:00Z")
    private val now = started.plusSeconds(600)

    private fun record(task: String, session: String? = "s-$task", job: String? = "j-$task") = ThreadRecord(task, "$task named", Path.of("E:/p"), started, job = job, session = session)

    private fun live(status: SessionStatus, waitingFor: String? = null, job: String? = null) =
        LiveSession(1, "cli", status, waitingFor, Instant.EPOCH, Path.of("/p"), Instant.EPOCH, job = job)

    private fun plan(vararg tasks: PlanTask, done: Boolean = false) = Plan(milestones = listOf(Milestone("M1", "First", done, tasks.toList())))

    private fun view(plan: Plan, records: List<ThreadRecord>, reports: List<ThreadReport> = emptyList(), live: Map<String, LiveSession> = emptyMap(), sessions: List<ClaudeSession> = emptyList(), project: ClaudeProject = ClaudeProject()): ProjectView {
        val snapshot = ProjectSnapshot(project, records, reports.associateBy { it.task }, 0)
        return projectViewOf(snapshot, plan, threadViews(snapshot, plan, live, now), live, sessions.associateBy { it.id })
    }

    @Test
    fun `a thread's line says what it does, waits for or came to`() {
        val brief = Brief("goal", listOf(BriefTask("Read the parser", TaskStatus.IN_PROGRESS)))
        val session = ClaudeSession("s-T1", Path.of("/p"), "t", started.plusSeconds(60), emptyList(), emptyList(), brief = brief)
        val plan = plan(PlanTask("T1", "A", PlanStatus.IN_PROGRESS), PlanTask("T2", "B", PlanStatus.IN_PROGRESS), PlanTask("T3", "C", PlanStatus.WAITING, next = "Pick a colour"), PlanTask("T4", "D", PlanStatus.IN_PROGRESS), PlanTask("T5", "E", PlanStatus.IN_PROGRESS))
        val shown = view(
            plan, listOf("T1", "T2", "T3", "T4", "T5").map { record(it) },
            listOf(ThreadReport("T3", ReportKind.FINISHED, "Two colours fit", now), ThreadReport("T4", ReportKind.FINISHED, "\n## **Done**: `a.txt`\n\nAll green", now), ThreadReport("T5", ReportKind.FAILED, "rate_limit: later", now)),
            mapOf("s-T1" to live(SessionStatus.WORKING), "s-T2" to live(SessionStatus.NEEDS_INPUT, "permission to use Bash")), listOf(session),
        )
        assertEquals(listOf("Read the parser", "permission to use Bash", "Two colours fit", "Done: a.txt", "rate_limit: later"), shown.threads.map { it.note })
        assertEquals(listOf("A", "B", "C", "D", "E"), shown.threads.map { it.title })
    }

    @Test
    fun `a thread whose task was deleted keeps its own name`() {
        assertEquals(listOf("T9 named"), view(plan(), listOf(record("T9"))).threads.map { it.title })
    }

    @Test
    fun `suggested are pending tasks without a thread that wait for no other, in milestones not done`() {
        val tasks = arrayOf(
            PlanTask("T1", "Started"), PlanTask("T2", "Free"), PlanTask("T3", "After T2", dependsOn = listOf("T2")), PlanTask("T4", "Worked on", PlanStatus.IN_PROGRESS),
            PlanTask("T5", "Done", PlanStatus.DONE), PlanTask("T6", "After T5", dependsOn = listOf("T5")),
        )
        assertEquals(listOf("T2", "T6"), view(plan(*tasks), listOf(record("T1"))).suggested.map { it.id })
        assertEquals(emptyList<String>(), suggestedTasks(plan(PlanTask("T1", "Left"), done = true), emptySet()).map { it.id })
    }

    @Test
    fun `the head counts working threads and those for the user, and says when the project is paused`() {
        val plan = plan(*(1..4).map { PlanTask("T$it", "x", PlanStatus.IN_PROGRESS) }.toTypedArray())
        val live = mapOf("s-T1" to live(SessionStatus.WORKING), "s-T2" to live(SessionStatus.WORKING), "s-T3" to live(SessionStatus.NEEDS_INPUT))
        val records = listOf(record("T1"), record("T2"), record("T3"))
        assertEquals("2 working · 1 needs you · limit 3", threadsSummary(view(plan, records, live = live)))
        assertEquals("paused · 2 need you · limit 5", threadsSummary(view(plan, listOf(record("T3"), record("T4")), live = live, project = ClaudeProject(paused = true, maxThreads = 5))))
        assertEquals("limit 3", threadsSummary(view(plan(), emptyList())))
    }

    @Test
    fun `a thread's session is quiet from its start on, also before its record knows the session`() {
        val snapshot = ProjectSnapshot(ClaudeProject(), listOf(record("T1"), record("T2", session = null)), emptyMap(), 0)
        val live = mapOf("s-T1" to live(SessionStatus.IDLE), "new" to live(SessionStatus.IDLE, job = "j-T2"), "other" to live(SessionStatus.IDLE, job = "j-X"), "mine" to live(SessionStatus.IDLE))
        assertEquals(setOf("s-T1", "new"), quietSessions(listOf(snapshot), live))
    }

    @Test
    fun `git is asked about a branch again after another turn and every 30 seconds`() {
        val read = BranchRead(started, now, changed = true)
        assertFalse(read.due(started, now.plusSeconds(29)))
        assertTrue(read.due(started, now.plusSeconds(30)))
        assertTrue(read.due(started.plusSeconds(1), now))
    }
}
