package dev.myair.claude

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import java.io.File
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** Stands for a `claude`: a process that does nothing. */
object Sleeper {
    @JvmStatic
    fun main() = Thread.sleep(60_000)
}

class SessionProcessesTest {
    private val session = UUID.randomUUID().toString()
    private val started = ArrayList<Process>()

    private fun process(vararg args: String): Process {
        val classes = System.getProperty("java.class.path").split(File.pathSeparator).first { File(it, "dev/myair/claude/Sleeper.class").exists() }
        return ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java.exe").toString(), "-cp", classes, "dev.myair.claude.Sleeper", *args).start().also { started += it }
    }

    @AfterEach
    fun end() = started.forEach { it.destroyForcibly().waitFor() }

    private val nobody = { null }

    @Test
    fun `a start waits until the former process has ended, though the registry forgot it`() = runBlocking {
        val former = process("--resume", session)
        val processes = SessionProcesses { commandLineSessions(setOf("java.exe")) }
        val start = async { processes.free(session, live = nobody); former.isAlive }
        delay(1500)
        assertFalse(start.isCompleted, "started beside the former process")
        former.destroyForcibly()
        assertFalse(start.await(), "started before the former process had ended")
    }

    @Test
    fun `a former process that does not end stops the start, is named and left alone`() = runBlocking {
        val former = process("--session-id", session)
        val processes = SessionProcesses { commandLineSessions(setOf("java.exe")) }
        val problem = assertFailsWith<IllegalStateException> { processes.free(session, 300.milliseconds, nobody) }
        assertContains(problem.message!!, "Process ${former.pid()} ")
        assertTrue(former.isAlive)
        assertNull(processes.free(UUID.randomUUID().toString(), live = nobody), "another session is free")
    }

    @Test
    fun `what the registry said last of a process counts, not its command line`() {
        val former = process("--resume", session)
        val processes = SessionProcesses { commandLineSessions(setOf("java.exe")) }
        assertEquals(former.pid(), processes.of(session))
        processes.tell(former.pid(), "after-clear")
        assertNull(processes.of(session))
        assertEquals(former.pid(), processes.of("after-clear"))
        // Parked: it shows the job from now on.
        processes.tell(former.pid(), null)
        assertNull(processes.of("after-clear"))
        processes.tell(former.pid(), session)
        former.destroyForcibly().waitFor()
        assertNull(processes.of(session))
    }

    @Test
    fun `one that registers meanwhile is told of`() = runBlocking {
        process("--resume", session)
        val processes = SessionProcesses { commandLineSessions(setOf("java.exe")) }
        val live = LiveSession(7, "cli", SessionStatus.IDLE, null, Instant.EPOCH, Path.of("E:/p"), Instant.EPOCH)
        var looks = 0
        assertEquals(live, processes.free(session) { live.takeIf { ++looks > 2 } })
    }

    @Test
    fun `a command line names the session claude writes to`() {
        fun of(vararg args: String) = sessionOf(listOf("claude.exe", *args))
        assertEquals(session, of("-p", "--resume", session))
        assertEquals(session, of("--resume=$session"))
        assertEquals(session, of("-r", session))
        assertEquals(session, of("--name", "T1", "--session-id", session))
        assertEquals(session, of("--resume", "C:\\Users\\a b\\.claude\\projects\\p\\$session.jsonl", "--name", "T1"))
        assertEquals(session, of("--bg", "--resume", session, "--", "go on"))
        val source = UUID.randomUUID().toString()
        assertEquals(session, of("--session-id", session, "--resume", source, "--fork-session"))
        assertNull(of("--resume", source, "--fork-session"))
        assertNull(of("--resume"))
        assertNull(of("--resume", "some title"))
        assertNull(of("--", "--resume", session))
        assertNull(of("--bg-pty-host", "pipe", "200", "50", "--", "claude.exe", "--resume", session))
        assertNull(of("attach", session.take(8)))
    }
}
