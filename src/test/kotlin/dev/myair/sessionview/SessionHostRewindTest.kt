package dev.myair.sessionview

import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.Profile
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Goes back in a session [FakeClaude] runs. */
class SessionHostRewindTest {
    private val dir = Path.of(System.getProperty("java.io.tmpdir"))
    private val host = SessionHost(object : SessionHost.Listener {
        override fun changed(changes: List<ThreadChange>) {}
        override fun requested(request: PermissionRequest) {}
        override fun requestWithdrawn(id: String) {}
        override fun info(info: SessionInfo) {}
        override fun ended(end: ProcessEnd) {}
    }) { _, _ -> }.apply { start(FakeClaude.command, dir, streamEnv(Profile(DEFAULT_PROFILE, dir))).get(20, TimeUnit.SECONDS) }

    @AfterEach fun close() { host.close(Duration.ofMillis(100)).get(10, TimeUnit.SECONDS) }

    private fun await(condition: () -> Boolean) {
        val until = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (!condition()) check(System.nanoTime() < until) { "waited in vain" }.also { Thread.sleep(5) }
    }

    private fun begun(): String = host.send("start").also { id -> await { host.turns.any { it.id == id } } }

    @Test fun `the thread is cut once claude has gone back, and what it had not read comes back`() {
        val first = begun()
        val second = begun()
        host.send("wait")
        val done = host.rewind(second, second).get(10, TimeUnit.SECONDS)
        assertNull(done.refused)
        assertEquals(listOf("wait"), done.unread.map { it.text })
        assertEquals(listOf(first), host.turns.map { it.id })
        assertTrue(host.queued.isEmpty())
    }

    @Test fun `a refusal leaves the thread as it was, says why and loses no message`() {
        val turn = begun()
        host.send("wait")
        val done = host.rewind(turn, "gone").get(10, TimeUnit.SECONDS)
        assertEquals("Claude does not have this message any more.", assertIs<RewindRefused>(done.refused).message)
        assertEquals(listOf("wait"), done.unread.map { it.text })
        assertEquals(listOf(turn), host.turns.map { it.id })
    }

    @Test fun `claude says which files it can bring back, or why it cannot`() {
        assertEquals(FilesBack(listOf("a.kt"), null), host.process.rewindFiles("u", dryRun = true).get(10, TimeUnit.SECONDS))
        assertEquals("No file checkpoint found for this message.", host.process.rewindFiles("gone", dryRun = true).get(10, TimeUnit.SECONDS).problem)
    }
}
