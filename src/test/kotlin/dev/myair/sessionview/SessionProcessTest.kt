package dev.myair.sessionview

import com.google.gson.JsonObject
import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.Profile
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Runs [FakeClaude] as the process. */
class SessionProcessTest {
    private val dir = Path.of(System.getProperty("java.io.tmpdir"))
    private val heard = LinkedBlockingQueue<Any>()
    private val problems = LinkedBlockingQueue<String>()

    private data class Withdrawn(val id: String)
    private data class Refused(val id: String, val subtype: String)

    private val listener = object : SessionProcess.Listener {
        override fun event(line: JsonObject) { heard += line }
        override fun requested(request: PermissionRequest) { heard += request }
        override fun requestWithdrawn(id: String) { heard += Withdrawn(id) }
        override fun requestRefused(id: String, subtype: String) { heard += Refused(id, subtype) }
        override fun ended(end: ProcessEnd) { heard += end }
    }
    private val process = SessionProcess(FakeClaude.command, dir, streamEnv(Profile(DEFAULT_PROFILE, dir)), listener) { problem, _ -> problems += problem }.apply { start() }

    private inline fun <reified T> next(): T = assertIs<T>(checkNotNull(heard.poll(10, TimeUnit.SECONDS)) { "nothing came" })

    @AfterEach fun close() { process.close(grace = Duration.ofMillis(100)).get(10, TimeUnit.SECONDS) }

    @Test fun `text arrives whole and no CLAUDE variable of the IDE does`() {
        assertTrue(System.getenv().keys.any { it.startsWith("CLAUDE") }, "the test JVM has a CLAUDE variable, see build.gradle.kts")
        process.send("u", "zażółć \"gęślą\"\njaźń")
        val line = next<JsonObject>()
        assertEquals("zażółć \"gęślą\"\njaźń" to "", line.string("text") to line.string("env"))
    }

    @Test fun `another profile's directory is the only CLAUDE variable`() =
        assertEquals(mapOf("CLAUDECODE" to null, "CLAUDE_CONFIG_DIR" to "E:\\work"), streamEnv(Profile("work", Path.of("E:\\work")), setOf("CLAUDECODE", "CLAUDE_CONFIG_DIR", "PATH")))

    @Test fun `a permission is granted only by the user's answer, and once`() {
        process.send("u", "permission")
        val request = next<PermissionRequest>()
        assertEquals("ls", request.input.string("command"))
        assertEquals(null, heard.poll(300, TimeUnit.MILLISECONDS))
        assertEquals(listOf(request), process.requests)
        assertTrue(process.allow(request))
        assertEquals(emptyList(), process.requests, "an answered request still waits")
        assertEquals("""{"behavior":"allow","updatedInput":{"command":"ls"}}""", next<JsonObject>().obj("response")!!.obj("response").toString())
        assertFalse(process.deny(request, "late"))
    }

    @Test fun `a refusal carries the user's words`() {
        process.send("u", "permission")
        assertTrue(process.deny(next(), "not now"))
        assertEquals("""{"behavior":"deny","message":"not now"}""", next<JsonObject>().obj("response")!!.obj("response").toString())
    }

    @Test fun `an unknown control request gets an error and is told, never allowed`() {
        process.send("u", "unknown")
        val got = listOf(next<Any>(), next<Any>())
        assertContains(got, Refused("r1", "brand_new"))
        val answer = got.filterIsInstance<JsonObject>().single().obj("response")!!
        assertEquals("error", answer.string("subtype"))
        assertFalse(answer.has("response"))
    }

    @Test fun `a permission request that cannot be read is refused too`() {
        process.send("u", "unreadable")
        val got = listOf(next<Any>(), next<Any>())
        assertContains(got, Refused("r1", "can_use_tool"))
        assertEquals("error", got.filterIsInstance<JsonObject>().single().obj("response")!!.string("subtype"))
        assertEquals(1, problems.size)
    }

    @Test fun `an interrupt withdraws the open request`() {
        process.send("u", "permission")
        val request = next<PermissionRequest>()
        process.interrupt().get(10, TimeUnit.SECONDS)
        assertEquals(Withdrawn("r1"), next())
        assertFalse(process.allow(request))
    }

    @Test fun `a control request claude rejects fails with its words`() {
        val e = assertThrows<ExecutionException> { process.setModel("x").get(10, TimeUnit.SECONDS) }
        assertEquals("no such model", assertIs<ControlRequestFailed>(e.cause).message)
    }

    @Test fun `the effort is changed only when claude applies it`() {
        process.setEffort("high").get(10, TimeUnit.SECONDS)
        assertEquals(AppliedSettings("fake", "high"), process.settings().get(10, TimeUnit.SECONDS))
        val e = assertThrows<ExecutionException> { process.setEffort("bogus").get(10, TimeUnit.SECONDS) }
        assertContains(assertIs<ControlRequestFailed>(e.cause).message!!, "high instead of bogus")
    }

    @Test fun `the limits are asked for without the scan of transcripts and without holding up a message`() =
        assertEquals("""{"subtype":"get_usage","skip_behaviors":true,"detached":true}""", process.usage().get(10, TimeUnit.SECONDS).obj("asked").toString())

    @Test fun `messages claude never took up come back when it ends, with their images`() {
        val ended = LinkedBlockingQueue<ProcessEnd>()
        val host = SessionHost(object : SessionHost.Listener {
            override fun changed(changes: List<ThreadChange>) = Unit
            override fun requested(request: PermissionRequest) = Unit
            override fun requestWithdrawn(id: String) = Unit
            override fun info(info: SessionInfo) = Unit
            override fun ended(end: ProcessEnd) { ended += end }
        }) { problem, _ -> problems += problem }
        host.start(FakeClaude.command, dir, emptyMap()).get(10, TimeUnit.SECONDS)
        host.send("hang")
        host.send("later", listOf(ImageAttachment("image/png", byteArrayOf(1))))
        host.close(Duration.ofMillis(100)).get(10, TimeUnit.SECONDS)
        checkNotNull(ended.poll(10, TimeUnit.SECONDS))
        assertEquals(listOf("hang" to 0, "later" to 1), host.unread.map { it.text to it.images.size })
        assertEquals(emptyList(), host.queued)
    }

    @Test fun `a line that is no JSON is reported and the next one read`() {
        process.send("u", "garbage")
        next<JsonObject>()
        assertContains(problems.single(), "not json")
    }

    @Test fun `an end nobody asked for comes with its code and stderr`() {
        process.send("u", "permission")
        next<PermissionRequest>()
        process.send("u2", "crash")
        assertEquals(Withdrawn("r1"), next())
        assertEquals(ProcessEnd(7, false, "zażółć: out of luck"), next())
        assertThrows<ExecutionException> { process.interrupt().get(10, TimeUnit.SECONDS) }
        assertThrows<IllegalStateException> { process.send("u3", "hello") }
    }

    @Test fun `closing ends the process, one that hangs after the grace period`() {
        process.send("u", "hang")
        val end = process.close(grace = Duration.ofMillis(500)).get(10, TimeUnit.SECONDS)
        assertTrue(end.requested)
        assertFalse(ProcessHandle.of(process.pid).map { it.isAlive }.orElse(false))
    }
}
