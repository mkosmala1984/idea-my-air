package dev.myair.store

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

class ClaudeProjectsTest {
    @TempDir
    lateinit var root: Path

    private val files by lazy { ProjectFiles(root) }
    private val started = Instant.parse("2026-12-24T10:00:00.123Z")
    private val thread = ThreadRecord("T8", "T8 Fix \"it\"", Path.of("E:/p"), started, Path.of("E:/w/T8"), "T8-fix", "main", "work", "abcdef12", "s8", true, "no")
    private val source = Path.of("x.json")

    private fun refused(message: String, block: () -> Unit) = assertTrue(message in assertThrows(IllegalArgumentException::class.java) { block() }.message!!)

    @Test
    fun `a project, a thread and a report read back as written`() {
        val project = ClaudeProject(ThreadStartMode.PROPOSE, 10, "develop", "opus", "max", "plan", listOf("E:/a"), listOf("jira"), true)
        assertEquals(project, parseProject(project.toJson(), source))
        assertEquals(ClaudeProject(), parseProject(ClaudeProject().toJson(), source))
        assertEquals(thread, parseThread(thread.toJson(), source))
        val bare = ThreadRecord("T1", "T1 x", Path.of("E:/p"), started)
        assertEquals(bare, parseThread(bare.toJson(), source))
        val report = ThreadReport("T8", ReportKind.FAILED, "", started)
        assertEquals(report, parseReport(report.toJson(), source))
    }

    @Test
    fun `a file with a missing key, an unknown one or a bad value is refused by name`() {
        fun error(text: String) = assertThrows(IllegalStateException::class.java) { parseProject(text, source) }.message!!
        val json = ClaudeProject().toJson()
        assertEquals("x.json: project lacks keys [paused]", error(json.replace(Regex(",\\s*\"paused\": false"), "")))
        assertEquals("x.json: unexpected keys in project: [colour]", error(json.replaceFirst("{", "{\"colour\": 1,")))
        assertEquals("x.json: format is 2, not 1", error(json.replace("\"format\": 1", "\"format\": 2")))
        assertEquals("x.json: maxThreads must be in 1..10, was 11", error(json.replace("\"maxThreads\": 3", "\"maxThreads\": 11")))
        assertEquals("x.json: unknown start 'now', expected one of [auto, propose]", error(json.replace("\"auto\",\n  \"max", "\"now\",\n  \"max")))
    }

    @Test
    fun `settings outside their range are refused`() {
        ClaudeProject(maxThreads = 1)
        ClaudeProject(maxThreads = 10)
        refused("maxThreads must be in 1..10, was 0") { ClaudeProject(maxThreads = 0) }
        refused("unknown effort 'huge'") { ClaudeProject(effort = "huge") }
        refused("unknown permissionMode 'yolo'") { ClaudeProject(permissionMode = "yolo") }
        refused("blank base") { ClaudeProject(base = " ") }
        refused("bad task id 'T0'") { thread.copy(task = "T0") }
        refused("has worktree null, branch T8-fix") { thread.copy(worktree = null) }
    }

    @Test
    fun `a note is named in lowercase words and described in one line`() {
        ProjectNote("a".repeat(60), "d".repeat(150), "x")
        for (name in listOf("", " ", "Retry Limits", "a".repeat(61), "memory", "a/b", "a.b")) refused("bad note name '$name'") { ProjectNote(name, "d", "x") }
        for (description in listOf("", " ", "a\nb", "d".repeat(151))) refused("the description of note 'n'") { ProjectNote("n", description, "x") }
        refused("note 'n' is blank") { ProjectNote("n", "d", " \n") }
    }

    @Test
    fun `remembering writes the note and the index, forgetting takes both away`() {
        val note = ProjectNote("retry-limits", "How often: \"twice\"", "Twice.\n\n---\n\n- żółć")
        files.remember("f", note)
        files.remember("f", ProjectNote("api", "Old", "old"))
        files.remember("f", ProjectNote("api", "Dates are local", "new"))
        assertEquals(listOf(ProjectNote("api", "Dates are local", "new"), note), files.notes("f"))
        assertEquals("- [api](api.md): Dates are local\n- [retry-limits](retry-limits.md): How often: \"twice\"\n", files.memoryDir("f").resolve("MEMORY.md").readText())
        files.forget("f", "api")
        assertEquals(listOf(note), files.notes("f"))
        assertEquals("- [retry-limits](retry-limits.md): How often: \"twice\"\n", files.memoryDir("f").resolve("MEMORY.md").readText())
        refused("no note 'api'") { files.forget("f", "api") }
    }

    @Test
    fun `notes written at the same time are all kept and all in the index`() {
        val pool = Executors.newFixedThreadPool(8)
        val names = (1..40).map { "note-$it" }
        // Two instances: what one IDE does and another does.
        names.mapIndexed { i, name -> pool.submit { (if (i % 2 == 0) files else ProjectFiles(root)).remember("f", ProjectNote(name, "about $name", "x")) } }.forEach { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()
        assertEquals(names.sorted(), files.notes("f").map { it.name })
        assertEquals(memoryIndex(files.notes("f")), files.memoryDir("f").resolve("MEMORY.md").readText())
    }

    @Test
    fun `a note edited by hand into something else is refused by its file`() {
        files.remember("f", ProjectNote("a", "d", "x"))
        val file = files.memoryDir("f").resolve("a.md")
        file.writeText("just text")
        assertTrue("$file: not a note" in assertThrows(IllegalStateException::class.java) { files.notes("f") }.message!!)
        file.writeText("---\r\nname: a\r\ndescription: d\r\n---\r\n\r\nx\r\n")
        assertEquals(listOf(ProjectNote("a", "d", "x")), files.notes("f"))
    }

    @Test
    fun `a note that cannot be read leaves the others and the project readable, and can be replaced`() {
        files.write("f", ClaudeProject())
        files.remember("f", ProjectNote("a", "d", "x"))
        files.remember("f", ProjectNote("b", "e", "y"))
        files.memoryDir("f").resolve("a.md").writeText("just text")
        val memory = files.snapshot("f").memory
        assertEquals(listOf("b"), memory.notes.map { it.name })
        assertEquals(setOf("a.md"), memory.problems.keys)
        files.remember("f", ProjectNote("a", "d", "again"))
        assertEquals(ProjectMemory(listOf(ProjectNote("a", "d", "again"), ProjectNote("b", "e", "y"))), files.memory("f"))
    }

    @Test
    fun `the index follows a note edited or deleted by hand`() {
        files.remember("f", ProjectNote("a", "old", "x"))
        files.remember("f", ProjectNote("b", "e", "y"))
        val dir = files.memoryDir("f")
        dir.resolve("a.md").writeText(ProjectNote("a", "new", "x").toMarkdown())
        Files.delete(dir.resolve("b.md"))
        files.indexNotes("f")
        assertEquals("- [a](a.md): new\n", dir.resolve("MEMORY.md").readText())
        files.indexNotes("no-memory")
        assertFalse(Files.exists(files.memoryDir("no-memory")))
    }

    private fun report(at: Long, task: String = "T8", text: String = "r$at", kind: ReportKind = ReportKind.FINISHED) =
        assertTrue(files.addReport("f", ThreadReport(task, kind, text, Instant.ofEpochMilli(at)), at))

    private fun deliver(at: Long, task: String = "T8") =
        Files.move(files.inbox("f").resolve("$at-$task.json"), files.inbox("f").resolve("delivered").createDirectories().resolve("$at-$task.json"))

    @Test
    fun `a snapshot holds each thread's newest report since its start and counts those not delivered`() {
        files.write("f", ClaudeProject())
        val start = started.toEpochMilli()
        files.writeThread("f", thread)
        files.writeThread("f", thread.copy(task = "T10", name = "T10 x"))
        files.writeThread("f", thread.copy(task = "T9", name = "T9 x"))
        report(start - 1, "T9")
        report(start, "T10")
        report(start + 5)
        report(start + 7)
        deliver(start + 7)
        val snapshot = files.snapshot("f")
        assertEquals(listOf("T8", "T9", "T10"), snapshot.threads.map { it.task })
        assertEquals(mapOf("T8" to "r${start + 7}", "T10" to "r$start"), snapshot.reports.mapValues { it.value.text })
        assertEquals(3, snapshot.waiting)
    }

    @Test
    fun `a report of one thread and time is added once, also after it was delivered`() {
        val report = ThreadReport("T8", ReportKind.FAILED, "ended without a report", started)
        assertTrue(files.addReport("f", report, 5))
        assertFalse(files.addReport("f", report, 5))
        deliver(5)
        assertFalse(files.addReport("f", report, 5))
        assertEquals(listOf("delivered"), files.inbox("f").listDirectoryEntries().map { it.name })
    }

    @Test
    fun `a project that cannot be read stops no other`() {
        files.write("a", ClaudeProject())
        files.write("b", ClaudeProject())
        files.file("b").writeText("{}")
        root.resolve("not-a-project").createDirectories()
        val all = files.readAll()
        assertEquals(setOf("a", "b"), all.keys)
        assertTrue(all.getValue("a").isSuccess)
        assertTrue("project lacks keys" in all.getValue("b").exceptionOrNull()!!.message!!)
    }

    @Test
    fun `a thread changes as it is on disk`() {
        files.writeThread("f", thread)
        files.updateThread("f", "T8") { it.copy(session = "s9") }
        assertEquals(thread.copy(session = "s9", error = null), files.updateThread("f", "T8") { it.copy(error = null) })
        assertEquals(thread.copy(session = "s9", error = null), files.thread("f", "T8"))
        assertEquals("task T1 has no thread", assertThrows(IllegalStateException::class.java) { files.updateThread("f", "T1") { it } }.message)
    }
}
