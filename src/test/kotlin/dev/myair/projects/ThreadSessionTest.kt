package dev.myair.projects

import dev.myair.claude.LiveSession
import dev.myair.claude.SessionProcesses
import dev.myair.claude.SessionStatus
import dev.myair.editor.sessionSettingsJson
import dev.myair.store.ClaudeProject
import dev.myair.store.ProjectFiles
import dev.myair.store.ReportKind
import dev.myair.store.ThreadRecord
import dev.myair.store.ThreadReport
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ThreadSessionTest {
    @TempDir lateinit var dir: Path
    private val files by lazy { ProjectFiles(dir.resolve("projects")) }
    private val session = "abcdef12-0000-4000-8000-000000000000"
    private val project = ClaudeProject(permissionMode = "auto", effort = "low")
    private val live = LiveSession(7, "sdk-cli", SessionStatus.IDLE, null, Instant.now(), Path.of("E:/p"), Instant.now())

    private fun session(started: Instant = Instant.now().minusSeconds(600), change: (ThreadRecord) -> ThreadRecord = { it }): ThreadSession {
        files.dir("f").createDirectories()
        files.write("f", project)
        val record = change(ThreadRecord("T8", "T8 Fix", dir, started, job = "abcdef12", session = session))
        files.writeThread("f", record)
        return ThreadSession(files, "f", record, project)
    }

    @Test
    fun `a session belongs to the thread that names it, or whose job has just begun it`() {
        val record = ThreadRecord("T8", "T8 Fix", dir, Instant.now(), job = "abcdef12")
        assertTrue(record.runs(session))
        assertTrue(record.copy(session = session).runs(session))
        assertFalse(record.copy(session = "other").runs(session))
        assertFalse(record.copy(job = null).runs(session))
    }

    @Test
    fun `a thread goes on with the hook that reports, and the prompt it was started with`() {
        val thread = session()
        assertContains(assertThrows<IllegalStateException> { thread.settings }.message!!, "is gone")
        val own = files.threadDir("f", "T8")
        own.resolve("settings.json").writeText(checkNotNull(sessionSettingsJson(false, emptyList(), reportHook(files.inbox("f"), "T8"), acceptsMessages = true)))
        own.resolve("prompt.md").writeText("Working as a thread")
        val settings = thread.settings.readText()
        for (part in listOf("\"Stop\"", "\"StopFailure\"", "\"crossSessionInbound\":\"accept\"")) assertContains(settings, part)
        assertEquals("Working as a thread", thread.prompt())
    }

    @Test
    fun `a thread keeps the mode and effort of its job, and claude its model`() {
        val home = dir.resolve("claude")
        assertEquals(mapOf("--permission-mode" to "auto", "--effort" to "low"), session().flags(home))
        home.resolve("jobs/abcdef12").createDirectories().resolve("state.json")
            .writeText("""{"respawnFlags":["--name","T8 Fix","--settings","s","--permission-mode","manual","--model","haiku","--effort","high"]}""")
        assertEquals(mapOf("--permission-mode" to "manual", "--effort" to "high"), session().flags(home))
    }

    @Test
    fun `no claude starts on a thread a job runs or is about to`() {
        fun never(): Any = error("started")
        assertNull(session().alone(session, { mapOf(session to live.copy(job = "abcdef12")) }, { false }, ::never))
        val woken = session(started = Instant.now())
        assertTrue(woken.starting())
        assertNull(woken.alone(session, { emptyMap() }, { false }, ::never))
    }

    @Test
    fun `no claude starts on a thread whose former process still exits, though the registry forgot it`() {
        val record = session().record
        val exiting = SessionProcesses { mapOf(ProcessHandle.current() to session) }
        assertNull(ThreadSession(files, "f", record, project, exiting).alone<Any>(session, { emptyMap() }, { false }) { error("started") })
    }

    @Test
    fun `a thread that reported, failed to start or was stopped is not starting`() {
        val now = Instant.now()
        val record = ThreadRecord("T8", "T8 Fix", dir, now, job = "abcdef12", session = session)
        assertTrue(startsNow(record, null, now))
        assertFalse(startsNow(record, ThreadReport("T8", ReportKind.FINISHED, "done", now), now))
        assertFalse(startsNow(record.copy(error = "no"), null, now))
        assertFalse(startsNow(record.copy(stopped = true), null, now))
        assertFalse(startsNow(record, null, now + THREAD_START_LIMIT))
    }

    @Test
    fun `nobody can wake the thread before the claude started here shows in the registry`() {
        val thread = session()
        val registry: MutableMap<String, LiveSession> = java.util.concurrent.ConcurrentHashMap()
        val began = CountDownLatch(1)
        val order = java.util.Collections.synchronizedList(ArrayList<String>())
        val view = thread { thread.alone(session, { registry }, { false }) { began.countDown(); "claude" }; order += "view" }
        assertTrue(began.await(5, TimeUnit.SECONDS))
        val coordinator = thread { files.locked("f") { order += if (session in registry) "wake refused" else "woken beside it" } }
        Thread.sleep(200)
        assertTrue(order.isEmpty(), "$order")
        registry[session] = live
        listOf(view, coordinator).forEach { it.join(5_000) }
        assertEquals(setOf("view", "wake refused"), order.toSet())
    }

    @Test
    fun `a claude that ends at once keeps nobody waiting`() {
        val began = System.nanoTime()
        assertEquals("claude", session().alone(session, { emptyMap() }, { true }) { "claude" })
        assertTrue(System.nanoTime() - began < 2_000_000_000)
    }
}
