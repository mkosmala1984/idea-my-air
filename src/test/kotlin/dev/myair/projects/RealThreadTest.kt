package dev.myair.projects

import dev.myair.claude.LiveSessionRegistry
import dev.myair.claude.SessionStatus
import dev.myair.editor.JobSight
import dev.myair.editor.JobWatch
import dev.myair.editor.transcriptOf
import dev.myair.editor.sessionSettingsJson
import dev.myair.sessionview.PermissionRequest
import dev.myair.sessionview.ProcessEnd
import dev.myair.sessionview.SessionHost
import dev.myair.sessionview.SessionInfo
import dev.myair.sessionview.SessionStart
import dev.myair.sessionview.ThreadChange
import dev.myair.sessionview.ToolItem
import dev.myair.sessionview.ToolState
import dev.myair.sessionview.TurnState
import dev.myair.sessionview.streamArgs
import dev.myair.sessionview.streamEnv
import dev.myair.store.ClaudeProject
import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.Profile
import dev.myair.store.ProjectFiles
import dev.myair.store.ThreadRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Runs a real thread of haiku as a background job, follows it, stops it and goes on with it as the session view does, and wakes
 * it again. It spends tokens and leaves a job and a session in `~/.claude`, so it runs only on request, in a scratch directory
 * claude trusts: `MY_AIR_REAL_THREAD=<directory> ./gradlew test --tests '*RealThreadTest' -i`.
 */
@EnabledIfEnvironmentVariable(named = "MY_AIR_REAL_THREAD", matches = ".+")
class RealThreadTest {
    private val home = Path.of(System.getProperty("user.home")).resolve(".claude")
    private val claude = Path.of(System.getProperty("user.home")).resolve(".local/bin/claude.exe").toString()
    private val dir = Path.of(System.getenv("MY_AIR_REAL_THREAD")).resolve(UUID.randomUUID().toString().take(8)).createDirectories()
    private val work = dir.resolve("work").createDirectories()
    private val files = ProjectFiles(dir.resolve("projects"))
    private val inbox = files.inbox("f")
    private val began = System.nanoTime()

    private fun log(text: String) = println("%6d ms  %s".format((System.nanoTime() - began) / 1_000_000, text))
    private fun registry() = LiveSessionRegistry(home.resolve("sessions")).read()

    private fun run(vararg args: String): String {
        val process = ProcessBuilder(claude, *args).directory(work.toFile()).redirectErrorStream(true)
            .apply { environment().keys.removeIf { it.startsWith("CLAUDE") } }.start()
        process.outputStream.close()
        val out = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { out }
        return out
    }

    private fun <T : Any> await(what: String, find: () -> T?): T {
        val until = System.nanoTime() + 60_000_000_000
        while (System.nanoTime() < until) find()?.let { return it } ?: Thread.sleep(200)
        error("waited in vain for $what")
    }

    private fun reports() = if (inbox.exists()) inbox.listDirectoryEntries("*.json").map { it.readText() } else emptyList()

    private fun host() = SessionHost(object : SessionHost.Listener {
        override fun changed(changes: List<ThreadChange>) = changes.forEach { if (it is ThreadChange.TurnChanged) log("turn ${it.turn.state} ${it.turn.items.lastOrNull().toString().take(90)}") }
        override fun requested(request: PermissionRequest) = log("asks ${request.tool}")
        override fun requestWithdrawn(id: String) = Unit
        override fun info(info: SessionInfo) = log("info ${info.model} ${info.permissionMode}")
        override fun ended(end: ProcessEnd) = log("ended $end")
    }) { problem, cause -> log("PROBLEM $problem: $cause") }

    @Test fun `a job is followed, handed over with its report hook and mode, and woken again`() {
        val own = files.threadDir("f", "T1").createDirectories()
        val settings = own.resolve("settings.json").apply { writeText(checkNotNull(sessionSettingsJson(false, emptyList(), reportHook(inbox, "T1"), acceptsMessages = true))) }
        val prompt = own.resolve("prompt.md").apply { writeText("The secret word of this thread is heron.") }
        val project = ClaudeProject(permissionMode = "manual", model = "haiku")
        files.write("f", project)
        val record = ThreadRecord("T1", "T1 Probe", work, Instant.now())
        files.writeThread("f", record)
        val out = run(*threadArgs(project, record, ThreadRequest("Write the word hi to a.txt with the Write tool. Then answer: done."), prompt, settings).toTypedArray())
        val job = Regex("backgrounded · (\\w+)").find(out)!!.groupValues[1]
        val session = await("the job") { registry().entries.firstOrNull { it.value.job == job }?.key }
        val started = files.updateThread("f", "T1") { it.copy(job = job, session = session) }
        log("job $job, session $session")

        val watch = JobWatch(session, null)
        val followed = host()
        fun look(starting: Boolean = false, stopped: Boolean = false) = watch.look(registry(), { starting }, { stopped }, Instant.now()).also { sight ->
            transcriptOf(session, home)?.let { followed.follow(it, idle = sight is JobSight.Runs && sight.live.status == SessionStatus.IDLE) }
        }
        val waits = await("the permission") { (look() as? JobSight.Runs)?.takeIf { it.live.status == SessionStatus.NEEDS_INPUT } }
        val open = await("the call") { look(); followed.turns.last().items.filterIsInstance<ToolItem>().singleOrNull { it.state == ToolState.RUNNING } }
        log("waits for ${waits.live.waitingFor}: ${open.name} ${open.summary}")
        assertEquals("permission prompt" to "Write", waits.live.waitingFor to open.name)
        assertTrue(followed.working)
        val thread = ThreadSession(files, "f", started, project)
        assertNull(thread.alone<Any>(session, ::registry, { false }) { error("a second process") })

        run("stop", job)
        await("the end of the job") { look(stopped = true).takeIf { it == JobSight.Ended } }
        files.updateThread("f", "T1") { it.copy(stopped = true) }
        log("the job is gone")
        assertEquals(mapOf("--permission-mode" to "manual"), thread.flags(home))

        val here = host().apply { load(checkNotNull(transcriptOf(session, home))) }
        val flags = listOf("--settings", thread.settings.toString(), "--append-system-prompt-file", prompt.toString()) + thread.flags(home).flatMap { listOf(it.key, it.value) }
        val answered = assertNotNull(thread.alone(session, ::registry, { here.process.ended.isDone }) {
            here.start(listOf(claude) + streamArgs(SessionStart.Resume(session), flags), work, streamEnv(Profile(DEFAULT_PROFILE, home)))
        })
        assertEquals(here.process.pid, registry()[session]?.pid, "registered before the project is free")
        answered.get(20, TimeUnit.SECONDS)
        val before = reports().size
        val asked = here.send("Write the word ho to b.txt with the Write tool. Then answer with the secret word of this thread.")
        val request = await("the question") { here.requests.firstOrNull() }
        here.process.allow(request)
        val turn = await("the answer") { here.turns.firstOrNull { it.id == asked && it.state != TurnState.WORKING } }
        assertEquals(TurnState.DONE, turn.state)
        assertTrue(work.resolve("b.txt").exists())
        val report = await("the report") { reports().takeIf { it.size > before }?.last() }
        log("report: $report")
        assertContains(report.lowercase(), "heron")

        here.close().get(20, TimeUnit.SECONDS)
        await("the end of the claude here") { true.takeIf { session !in registry() } }
        files.updateThread("f", "T1") { it.copy(started = Instant.now(), stopped = false) }
        assertTrue(thread.starting(), "a woken thread is taken before its job registers")
        run("--bg", "--resume", session, "--", "Answer with the secret word only.")
        val again = JobWatch(session, null)
        val woken = await("the woken job") { again.look(registry(), { true }, { false }, Instant.now()) as? JobSight.Runs }
        assertEquals(job, woken.live.job)
        await("its report") { reports().takeIf { it.size > before + 1 } }
        repeat(3) { followed.follow(checkNotNull(transcriptOf(session, home)), idle = true) }
        assertEquals(TurnState.DONE, followed.turns.last().state)
        assertIs<JobSight.Runs>(again.look(registry(), { false }, { false }, Instant.now()))
        run("stop", job)
        run("rm", job)
        log("session $session")
    }
}
