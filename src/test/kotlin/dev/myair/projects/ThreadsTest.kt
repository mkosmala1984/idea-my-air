package dev.myair.projects

import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import dev.myair.folders.PlanStatus
import dev.myair.folders.PlanTask
import dev.myair.store.ClaudeProject
import dev.myair.store.ReportKind
import dev.myair.store.ThreadRecord
import dev.myair.store.ThreadReport
import dev.myair.store.ThreadStartMode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Instant

class ThreadsTest {
    private val started = Instant.parse("2026-12-24T10:00:00Z")
    private val soon = started.plusSeconds(119)
    private val late = started.plusSeconds(120)
    private val task = PlanTask("T8", "Fix login")
    private val record = ThreadRecord("T8", "T8 Fix login", Path.of("E:/p"), started, job = "abcdef12", session = "s8")
    private val starting = record.copy(session = null)

    private fun report(kind: ReportKind = ReportKind.FINISHED, text: String = "done") = ThreadReport("T8", kind, text, soon)

    private fun state(
        thread: ThreadRecord = record, task: PlanStatus? = PlanStatus.IN_PROGRESS, live: SessionStatus? = null, report: ThreadReport? = null, changed: Boolean = false, now: Instant = late,
    ) = threadView(thread, task, live, report, changed, now).let { it.state to it.problem }

    // States

    @Test
    fun `a thread of a closed or deleted task is resolved whatever it does`() {
        for (status in listOf(PlanStatus.DONE, PlanStatus.CANCELED, null)) {
            assertEquals(ThreadState.RESOLVED to null, state(task = status, live = SessionStatus.WORKING))
            assertEquals(ThreadState.RESOLVED to null, state(record.copy(error = "no"), task = status))
        }
    }

    @Test
    fun `a running thread shows what it does, before any earlier failure`() {
        assertEquals(ThreadState.NEEDS_INPUT to null, state(live = SessionStatus.NEEDS_INPUT, report = report(ReportKind.FAILED)))
        assertEquals(ThreadState.WORKING to null, state(live = SessionStatus.WORKING, report = report(ReportKind.FAILED)))
    }

    @Test
    fun `a start that failed says why`() {
        assertEquals(ThreadState.FAILED to "git: no", state(starting.copy(error = "git: no"), now = soon))
    }

    @Test
    fun `a thread not seen since its start or wake is starting for 120 seconds, then failed`() {
        assertEquals(ThreadState.STARTING to null, state(starting, now = soon))
        assertEquals(ThreadState.STARTING to null, state(record, now = soon))
        assertEquals(ThreadState.FAILED to "did not start within 120 s", state(starting, now = late))
        assertEquals(ThreadState.FAILED to "ended without a report", state(record, now = late))
    }

    @Test
    fun `a thread stopped on purpose did not fail`() {
        assertEquals(ThreadState.IDLE to null, state(record.copy(stopped = true)))
        assertEquals(ThreadState.READY to null, state(record.copy(stopped = true), changed = true))
    }

    @Test
    fun `a failed last turn needs the user, whether claude still runs or not`() {
        assertEquals(ThreadState.FAILED to "rate_limit", state(report = report(ReportKind.FAILED, "rate_limit"), changed = true))
        assertEquals(ThreadState.FAILED to "rate_limit", state(live = SessionStatus.IDLE, report = report(ReportKind.FAILED, "rate_limit")))
    }

    @Test
    fun `a finished turn does not need the user, even when its task waits for them, and is ready when its branch has changes`() {
        assertEquals(ThreadState.READY to null, state(task = PlanStatus.WAITING, report = report(), changed = true))
        assertEquals(ThreadState.IDLE to null, state(task = PlanStatus.WAITING, report = report()))
        assertEquals(ThreadState.READY to null, state(report = report(), changed = true))
        assertEquals(ThreadState.READY to null, state(live = SessionStatus.IDLE, report = report(), changed = true))
        assertEquals(ThreadState.IDLE to null, state(report = report()))
        assertEquals(ThreadState.IDLE to null, state(live = SessionStatus.IDLE))
    }

    @Test
    fun `a thread is found in the registry by its session, before that is known by its job`() {
        fun live(job: String?, status: SessionStatus) = LiveSession(1, "cli", status, null, started, Path.of("E:/p"), started, job)
        val registry = mapOf("s8" to live(null, SessionStatus.WORKING), "s9" to live("abcdef12", SessionStatus.IDLE))
        assertEquals(SessionStatus.WORKING, registry.ofThread(record)?.status)
        assertEquals(SessionStatus.IDLE, registry.ofThread(starting)?.status)
        assertEquals(SessionStatus.IDLE, registry.ofThread(record.copy(session = "gone"))?.status)
        assertNull(registry.ofThread(starting.copy(job = null)))
    }

    // Starting and waking

    private val request = ThreadRequest("Do it")
    private val ended = ThreadView(record, ThreadState.IDLE, null)

    private fun other(id: String, state: ThreadState) = ThreadView(record.copy(task = id, name = "$id x"), state, null)

    private val two = listOf(other("T1", ThreadState.WORKING), other("T2", ThreadState.STARTING), other("T4", ThreadState.READY), other("T5", ThreadState.NEEDS_INPUT))
    private val three = two + other("T3", ThreadState.WORKING)

    private fun start(threads: List<ThreadView> = emptyList(), project: ClaudeProject = ClaudeProject(), task: PlanTask = this.task, request: ThreadRequest = this.request) =
        threadStart("my/app", project, task, threads, request)

    private fun refusal(threads: List<ThreadView> = emptyList(), project: ClaudeProject = ClaudeProject(), task: PlanTask = this.task, request: ThreadRequest = this.request) =
        (start(threads, project, task, request) as ThreadStart.Refused).reason

    @Test
    fun `a blank prompt, a paused project and a closed task start no thread`() {
        assertEquals("prompt is blank", refusal(project = ClaudeProject(paused = true), request = ThreadRequest(" \n")))
        assertEquals("project 'my/app' is paused", refusal(project = ClaudeProject(paused = true), task = task.copy(status = PlanStatus.DONE)))
        assertEquals("task T8 is done", refusal(task = task.copy(status = PlanStatus.DONE)))
        assertEquals("task T8 is canceled", refusal(task = task.copy(status = PlanStatus.CANCELED)))
    }

    @Test
    fun `a project that proposes threads starts one only the user agreed to or started`() {
        val proposing = ClaudeProject(start = ThreadStartMode.PROPOSE)
        assertEquals("this project proposes threads: leave T8 pending and ask the user", refusal(project = proposing))
        assertEquals(ThreadStart.New(null), start(project = proposing, request = request.copy(approved = true)))
        assertEquals(ThreadStart.New(null), start(project = proposing, request = request.copy(byUser = true)))
    }

    @Test
    fun `a running thread is written to, not started`() {
        fun running(state: ThreadState, live: SessionStatus) = refusal(three + ThreadView(record, state, live))
        assertEquals("thread T8 is running (idle); send it a message with SendMessage to 'T8 Fix login'", running(ThreadState.READY, SessionStatus.IDLE))
        assertEquals("thread T8 is running (working); send it a message with SendMessage to 'T8 Fix login'", running(ThreadState.WORKING, SessionStatus.WORKING))
        assertEquals("thread T8 is running (needs input); send it a message with SendMessage to 'T8 Fix login'", running(ThreadState.NEEDS_INPUT, SessionStatus.NEEDS_INPUT))
        assertEquals("thread T8 is starting", refusal(three + ThreadView(record, ThreadState.STARTING, null)))
    }

    @Test
    fun `a start beyond the limit is refused naming the threads that work`() {
        assertEquals("3 of 3 threads are working: T1, T2, T3", refusal(three))
        assertEquals("3 of 3 threads are working: T1, T2, T3", refusal(three + ended))
        assertEquals("3 of 2 threads are working: T1, T2, T3", refusal(three, ClaudeProject(maxThreads = 2)))
        assertEquals(ThreadStart.New(null), start(two))
        assertEquals(ThreadStart.New(null), start(three, ClaudeProject(maxThreads = 4)))
    }

    @Test
    fun `a thread that ended is woken under its session, with no new setup`() {
        assertEquals(ThreadStart.Wake(record), start(two + ended))
        val failed = ThreadView(record.copy(error = "no"), ThreadState.FAILED, null)
        assertEquals(ThreadStart.Wake(failed.record), start(listOf(failed)))
        for (setup in listOf(request.copy(model = "opus"), request.copy(effort = "high"), request.copy(base = "main"), request.copy(branch = "b"), request.copy(dir = Path.of("E:/q")))) {
            assertEquals("T8 has a thread already; model, effort, base, branch and dir are for new threads", refusal(two + ended, request = setup))
        }
    }

    @Test
    fun `a start that never got a session is tried again with its record`() {
        val failed = ThreadView(starting.copy(error = "no"), ThreadState.FAILED, null)
        assertEquals(ThreadStart.New(failed.record), start(two + failed, request = request.copy(model = "opus")))
        assertEquals("3 of 3 threads are working: T1, T2, T3", refusal(three + failed))
    }

    // Names and arguments

    @Test
    fun `a branch is named after its task in plain letters`() {
        assertEquals("T8-napraw-zolty-blad", threadBranch("T8", "Napraw żółty błąd"))
        assertEquals("T8-lodz-cafe-2-0", threadBranch("T8", "  Łódź: \"Café\" 2.0! "))
        assertEquals("T8", threadBranch("T8", "???"))
        assertEquals("T8-" + "a".repeat(40), threadBranch("T8", "a".repeat(40)))
        assertEquals("T8-" + "a".repeat(40), threadBranch("T8", "a".repeat(41)))
        assertEquals("T8-" + "a".repeat(36), threadBranch("T8", "a".repeat(36) + " bcdefgh"))
        assertEquals("T8-" + "a".repeat(35) + "-bcde", threadBranch("T8", "a".repeat(35) + " bcde fgh"))
    }

    @Test
    fun `a thread gets the project's model, effort and directories unless its start names others`() {
        val project = ClaudeProject(model = "opus", effort = "high", permissionMode = "acceptEdits", addDirs = listOf("E:/a", "E:/b c"))
        val (prompt, settings) = Path.of("prompt.md") to Path.of("settings.json")
        assertEquals(
            listOf(
                "--bg", "--name", "T8 Fix login", "--settings", "settings.json", "--append-system-prompt-file", "prompt.md", "--permission-mode", "acceptEdits",
                "--model", "opus", "--effort", "high", "--add-dir", "E:/a", "--add-dir", "E:/b c", "--", "Do it",
            ),
            threadArgs(project, record, request, prompt, settings),
        )
        val own = threadArgs(project, record, request.copy(model = "haiku", effort = "low"), prompt, settings)
        assertEquals(listOf("--model", "haiku", "--effort", "low"), own.subList(own.indexOf("--model"), own.indexOf("--add-dir")))
        assertEquals(emptyList<String>(), threadArgs(ClaudeProject(), record, request, prompt, settings).filter { it == "--model" || it == "--effort" || it == "--add-dir" })
    }

    @Test
    fun `waking passes no flag that would make claude copy the session`() {
        assertEquals(listOf("--bg", "--resume", "s8", "--", "Go on"), wakeArgs("s8", "Go on"))
    }
}
