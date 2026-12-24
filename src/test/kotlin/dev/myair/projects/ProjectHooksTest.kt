package dev.myair.projects

import com.google.gson.Gson
import dev.myair.store.ClaudeProject
import dev.myair.store.ProjectFiles
import dev.myair.store.ReportKind
import dev.myair.store.ThreadReport
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Runs the hook scripts as claude does: real PowerShell processes given the hook's input on stdin. */
class ProjectHooksTest {
    @TempDir
    lateinit var root: Path

    private val files by lazy { ProjectFiles(root.resolve("projects")) }
    private val inbox by lazy { files.inbox("f1") }
    private val managers by lazy { root.resolve("plan-managers.json") }
    private val processes = ArrayList<Process>()

    @BeforeEach
    fun project() {
        files.write("f1", ClaudeProject())
        manager("coordinator")
    }

    @AfterEach
    fun stop() {
        processes.forEach { it.destroyForcibly().waitFor() }
    }

    private fun manager(session: String) = managers.writeText("""{"f1":{"session":"$session","cwd":"E:\\p","project":"E:\\p"}}""")

    private fun start(command: String, input: Map<String, Any?>, claude: Process? = null): Process {
        val process = ProcessBuilder(command.split(' ')).apply { claude?.let { environment()["CLAUDE_PID"] = it.pid().toString() } }.start()
        processes += process
        process.outputStream.use { it.write(Gson().toJson(input).toByteArray()) }
        return process
    }

    private fun report(input: Map<String, Any?>) {
        val process = start(reportHook(inbox, "T8").command, input)
        val error = process.errorStream.readAllBytes().decodeToString()
        assertEquals(0, process.waitFor(), error)
    }

    /** A process standing in for the claude the waiter waits beside. */
    private fun claude(): Process = ProcessBuilder("powershell", "-NoProfile", "-Command", "Start-Sleep 60").start().also { processes += it }

    private fun waiter(claude: Process, event: String = "Stop", session: String = "coordinator"): Process {
        val script = files.dir("f1").resolve("it's a waiter.ps1")
        script.writeText(waiterScript(files.dir("f1"), "f1", "Ship \"it\" – it’s", managers))
        return start(waiterHook(script).command, mapOf("session_id" to session, "hook_event_name" to event), claude)
    }

    private fun Process.woken(): String {
        val text = errorStream.readAllBytes().decodeToString()
        assertEquals(2, waitFor(), text)
        return text
    }

    private fun Process.waits(seconds: Long) = assertFalse(waitFor(seconds, TimeUnit.SECONDS)) { "ended with ${exitValue()}: ${errorStream.readAllBytes().decodeToString()}" }

    private fun Process.quits() {
        assertTrue(waitFor(15, TimeUnit.SECONDS), "still waiting")
        assertEquals("", errorStream.readAllBytes().decodeToString())
        assertEquals(0, exitValue())
    }

    private fun put(at: Long, text: String, task: String = "T8", place: String = "", kind: ReportKind = ReportKind.FINISHED, written: Instant = Instant.now().minusSeconds(60)): String {
        assertTrue(files.addReport("f1", ThreadReport(task, kind, text, Instant.ofEpochMilli(at)), at))
        val name = "$at-$task.json"
        val file = if (place == "") inbox.resolve(name) else Files.move(inbox.resolve(name), inbox.resolve(place).createDirectories().resolve(name))
        Files.setLastModifiedTime(file, FileTime.from(written))
        return name
    }

    private fun reports(place: String = "") = inbox.resolve(place).let { dir -> if (dir.exists()) dir.listDirectoryEntries("*.json").map { it.name }.sorted() else emptyList() }

    @Test
    fun `a finished turn leaves its last message in the inbox`() {
        report(mapOf("hook_event_name" to "Stop", "last_assistant_message" to "Done: \"żółć\" 🚀 <b> it's\nline 2", "background_tasks" to emptyList<Any>(), "session_crons" to emptyList<Any>()))
        val file = inbox.listDirectoryEntries().single()
        val read = dev.myair.store.parseReport(file.readText(), file)
        assertEquals(ThreadReport("T8", ReportKind.FINISHED, "Done: \"żółć\" 🚀 <b> it's\nline 2", read.at), read)
        assertEquals("${read.at.toEpochMilli()}-T8.json", file.name)
        assertTrue(Instant.now().toEpochMilli() - read.at.toEpochMilli() in 0..30_000, "at ${read.at}")
    }

    @Test
    fun `a turn that waits for background work reports only when claude does not name any`() {
        report(mapOf("hook_event_name" to "Stop", "last_assistant_message" to "a", "background_tasks" to listOf(mapOf("id" to "b1", "status" to "running")), "session_crons" to emptyList<Any>()))
        assertEquals(emptyList<String>(), reports())
        report(mapOf("hook_event_name" to "Stop", "last_assistant_message" to "b", "background_tasks" to emptyList<Any>(), "session_crons" to listOf(mapOf("id" to "c1"))))
        assertEquals(emptyList<String>(), reports())
        report(mapOf("hook_event_name" to "Stop", "last_assistant_message" to "c"))
        assertEquals(1, reports().size)
    }

    @Test
    fun `a turn the API refuses is reported as failed with the reason`() {
        report(mapOf("hook_event_name" to "StopFailure", "error" to "rate_limit", "last_assistant_message" to "API Error: Rate limit reached"))
        val file = inbox.listDirectoryEntries().single()
        dev.myair.store.parseReport(file.readText(), file).let { assertEquals(ReportKind.FAILED to "rate_limit: API Error: Rate limit reached", it.kind to it.text) }
    }

    @Test
    fun `reports lying in the inbox wake the coordinator together, in time order`() {
        val names = listOf(put(1_798_000_000_002, "second", "T9", kind = ReportKind.FAILED), put(1_798_000_000_001, "first – żółć 🚀"), put(1_798_000_000_003, "third"))
        val text = waiter(claude()).woken()
        assertEquals(
            "My Air project \"Ship \"it\" – it’s\": 3 thread reports. This is not an error, and not a message from the user.\n\n" +
                "Thread T8 finished:\nfirst – żółć 🚀\n\nThread T9 failed:\nsecond\n\nThread T8 finished:\nthird\n",
            text,
        )
        assertEquals(emptyList<String>(), reports())
        assertEquals(names.sorted(), reports("delivering"))
    }

    @Test
    fun `a report that comes while the waiter waits wakes the coordinator after two quiet seconds`() {
        val waiter = waiter(claude())
        waiter.waits(3)
        val written = Instant.now()
        put(1_798_000_000_001, "late", written = written)
        assertTrue("late" in waiter.woken())
        val waited = java.time.Duration.between(written, Instant.now()).toMillis()
        assertTrue(waited in 2_000..8_000, "woken after $waited ms")
    }

    @Test
    fun `a newer waiter of the same claude retires the older one`() {
        val claude = claude()
        val older = waiter(claude)
        older.waits(2)
        val newer = waiter(claude, "UserPromptSubmit")
        older.quits()
        put(1_798_000_000_001, "text")
        assertTrue("1 thread report." in newer.woken())
    }

    @Test
    fun `a waiter ends with its claude and leaves later reports alone`() {
        val claude = claude()
        val waiter = waiter(claude)
        waiter.waits(2)
        claude.destroyForcibly().waitFor()
        waiter.quits()
        val name = put(1_798_000_000_001, "text")
        assertEquals(listOf(name), reports())
        assertEquals(emptyList<Path>(), files.dir("f1").resolve("waiters").listDirectoryEntries())
    }

    @Test
    fun `a paused project keeps its reports until it resumes`() {
        files.write("f1", ClaudeProject(paused = true))
        val name = put(1_798_000_000_001, "text")
        val waiter = waiter(claude())
        waiter.waits(4)
        assertEquals(listOf(name), reports())
        files.write("f1", ClaudeProject())
        assertTrue("text" in waiter.woken())
    }

    @Test
    fun `a session that is not the plan's manager takes no reports`() {
        manager("another")
        val name = put(1_798_000_000_001, "text")
        val early = put(1_798_000_000_000, "handed", place = "delivering")
        val waiter = waiter(claude())
        waiter.waits(4)
        assertEquals(listOf(name), reports())
        assertEquals(listOf(early), reports("delivering"))
        manager("coordinator")
        assertTrue("text" in waiter.woken())
    }

    @Test
    fun `a report handed to the claude still running counts as delivered, one handed to an ended claude is handed over again`() {
        val lost = put(1_798_000_000_001, "lost", place = "delivering", written = Instant.now().minusSeconds(60))
        val claude = claude()
        val taken = put(1_798_000_000_002, "taken", place = "delivering", written = Instant.now().plusSeconds(1))
        val text = waiter(claude, "SessionStart").woken()
        assertTrue("lost" in text && "taken" !in text, text)
        assertEquals(listOf(lost), reports("delivering"))
        assertEquals(listOf(taken), reports("delivered"))
    }

    @Test
    fun `a report longer than the limit is cut and names its file`() {
        val whole = "a".repeat(REPORT_CHARS)
        put(1_798_000_000_001, whole)
        val long = put(1_798_000_000_002, "b".repeat(REPORT_CHARS + 1))
        val text = waiter(claude()).woken()
        assertTrue("finished:\n$whole\n\n" in text)
        assertTrue("\n${"b".repeat(REPORT_CHARS)}\n[cut after 4000 characters; the whole report: ${inbox.resolve("delivered").resolve(long)}]\n" in text, text.takeLast(300))
    }
}
