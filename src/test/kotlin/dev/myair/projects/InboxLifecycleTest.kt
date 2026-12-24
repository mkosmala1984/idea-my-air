package dev.myair.projects

import com.google.gson.JsonParser
import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import dev.myair.folders.Milestone
import dev.myair.folders.Plan
import dev.myair.folders.PlanStatus
import dev.myair.folders.PlanTask
import dev.myair.mcp.projectJson
import dev.myair.store.ClaudeProject
import dev.myair.store.ProjectFiles
import dev.myair.store.ProjectNote
import dev.myair.store.ReportKind
import dev.myair.store.ThreadRecord
import dev.myair.store.ThreadReport
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import kotlin.io.path.createDirectories
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/** What the refresh does with threads whose jobs come, change and go. */
class InboxLifecycleTest {
    @TempDir
    lateinit var root: Path

    private val files by lazy { ProjectFiles(root) }
    private val started = Instant.parse("2026-12-24T10:00:00.500Z")
    private val late = started.plusSeconds(120)
    private val thread = ThreadRecord("T8", "T8 Fix", Path.of("E:/p"), started, job = "abcdef12")
    private val plan = Plan(milestones = listOf(Milestone("M1", "m", tasks = listOf(PlanTask("T8", "Fix", PlanStatus.IN_PROGRESS), PlanTask("T9", "Next", dependsOn = listOf("T8")), PlanTask("T10", "Free"), PlanTask("T11", "Done", PlanStatus.DONE)))))

    @BeforeEach
    fun project() = files.write("f", ClaudeProject())

    private fun live(status: SessionStatus = SessionStatus.WORKING, job: String? = "abcdef12") = LiveSession(1, "cli", status, null, started, Path.of("E:/p"), started, job)

    private fun settle(live: Map<String, LiveSession>, at: Instant = late) = settleThreads(files, "f", files.snapshot("f"), plan, live, at)

    private fun reports() = files.snapshot("f").reports.mapValues { it.value.kind to it.value.text }

    @Test
    fun `a thread gets the session its job runs, also when that changes`() {
        files.writeThread("f", thread)
        assertEquals(listOf("s8"), settle(mapOf("s8" to live(), "other" to live(job = null))))
        assertEquals("s8", files.thread("f", "T8")?.session)
        assertEquals(emptyList<String>(), settle(mapOf("s8" to live())))
        assertEquals(listOf("s9"), settle(mapOf("s9" to live())))
        assertEquals("s9", files.thread("f", "T8")?.session)
    }

    @Test
    fun `a thread that ends without a report is reported once as failed`() {
        files.writeThread("f", thread.copy(session = "s8"))
        settle(emptyMap(), started.plusSeconds(119))
        assertEquals(emptyMap<String, Any>(), reports())
        settle(emptyMap())
        settle(emptyMap(), late.plusSeconds(60))
        assertEquals(mapOf("T8" to (ReportKind.FAILED to "ended without a report")), reports())
        assertEquals(1, files.snapshot("f").waiting)
    }

    @Test
    fun `a job that never shows up is reported as not started`() {
        files.writeThread("f", thread)
        settle(emptyMap())
        assertEquals(mapOf("T8" to (ReportKind.FAILED to "did not start within 120 s")), reports())
    }

    @Test
    fun `a thread that runs, reported, was stopped or failed to start gets no report of its end`() {
        files.writeThread("f", thread)
        settle(mapOf("s8" to live(SessionStatus.IDLE)))
        assertEquals(emptyMap<String, Any>(), reports())
        files.writeThread("f", thread.copy(stopped = true))
        settle(emptyMap())
        files.writeThread("f", thread.copy(error = "git: no"))
        settle(emptyMap())
        assertEquals(emptyMap<String, Any>(), reports())
        files.writeThread("f", thread)
        files.addReport("f", ThreadReport("T8", ReportKind.FINISHED, "done", late), late.toEpochMilli())
        settle(emptyMap(), late.plusSeconds(600))
        assertEquals(mapOf("T8" to (ReportKind.FINISHED to "done")), reports())
    }

    @Test
    fun `a coordinator without a tab is kept while a thread works and until the last report is delivered`() {
        fun held(live: Map<String, LiveSession> = emptyMap(), at: Instant = late) = files.snapshot("f").let { holdsCoordinator(it, threadViews(it, plan, live, at), unread = false) }
        assertEquals(false, held())
        files.writeThread("f", thread.copy(session = "s8"))
        assertEquals(true, held(at = started.plusSeconds(5)))
        assertEquals(true, held(mapOf("s8" to live())))
        assertEquals(false, held(mapOf("s8" to live(SessionStatus.IDLE))))
        // Ended silently: not reported yet, then the report waits, then it is delivered.
        assertEquals(true, held())
        settle(emptyMap())
        assertEquals(true, held())
        files.write("f", ClaudeProject(paused = true))
        assertEquals(false, held())
        files.write("f", ClaudeProject())
        val report = files.inbox("f").listDirectoryEntries("*.json").single()
        Files.move(report, files.inbox("f").resolve("delivered").createDirectories().resolve(report.name))
        assertEquals(false, held())
    }

    @Test
    fun `a coordinator without a tab stays until its answer is seen, and one that gets no reports waits for none`() {
        fun held(unread: Boolean, hears: Boolean) = files.snapshot("f").let { holdsCoordinator(it, threadViews(it, plan, mapOf("s8" to live()), late), unread, hears) }
        files.writeThread("f", thread.copy(session = "s8"))
        assertEquals(true, held(unread = false, hears = true))
        assertEquals(false, held(unread = false, hears = false))
        assertEquals(true, held(unread = true, hears = false))
        files.write("f", ClaudeProject(paused = true))
        assertEquals(false, held(unread = false, hears = true))
        assertEquals(true, held(unread = true, hears = true))
    }

    @Test
    fun `the overview shows what each thread does and which tasks may start`() {
        files.writeThread("f", thread.copy(session = "s8", worktree = Path.of("E:/w"), branch = "T8-fix", base = "main"))
        files.addReport("f", ThreadReport("T8", ReportKind.FINISHED, "x".repeat(301), late), late.toEpochMilli())
        val snapshot = files.snapshot("f")
        val json = JsonParser.parseString(
            projectJson("my/app", plan, snapshot, threadViews(snapshot, plan, emptyMap(), late) { true }, "c1", listOf(ProjectNote("a", "about a", "x")), Path.of("E:/m"), ZoneOffset.UTC),
        ).asJsonObject
        val shown = json.getAsJsonArray("threads").single().asJsonObject
        assertEquals(listOf("T8", "in_progress", "ready", "Ready for review", "T8-fix", "main"), listOf("task", "taskStatus", "state", "group", "branch", "base").map { shown[it].asString })
        assertEquals("x".repeat(300) + "…", shown.getAsJsonObject("report")["text"].asString)
        assertEquals("""[{"task":"T9","title":"Next","waitsFor":["T8"]},{"task":"T10","title":"Free"}]""", json["suggested"].toString())
        assertEquals("""[{"name":"a","description":"about a"}]""", json["memory"].toString())
        assertEquals(listOf("c1", "0", "1", "false"), listOf("coordinator", "working", "undeliveredReports", "paused").map { json[it].asString })
    }
}
