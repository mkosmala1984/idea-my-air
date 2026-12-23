package dev.myair.service

import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import dev.myair.search.SessionIndex
import dev.myair.store.Profile
import dev.myair.store.writeAtomically
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ProfileReadsTest {
    @TempDir
    lateinit var dir: Path

    private val default = Profile("default", Path.of("/home/.claude"))
    private val test = Profile("test", Path.of("/profiles/test"))

    private fun session(id: String, at: Long) = ClaudeSession(id, Path.of("/shop"), id, Instant.ofEpochMilli(at), emptyList(), emptyList())

    private fun live(pid: Long) = LiveSession(pid, "cli", SessionStatus.IDLE, null, Instant.EPOCH, Path.of("/shop"), Instant.EPOCH)

    @Test
    fun `sessions get their profile`() {
        val merged = mergeSessions(mapOf(default to listOf(session("a", 1)), test to listOf(session("b", 2))))
        assertEquals(listOf("b" to "test", "a" to "default"), merged.map { it.id to it.profile })
    }

    @Test
    fun `one id in two profiles throws naming both dirs`() {
        val e = assertFailsWith<IllegalStateException> { mergeSessions(mapOf(default to listOf(session("s", 1)), test to listOf(session("s", 2)))) }
        assertEquals("session s is in ${default.dir} and ${test.dir}", e.message)
        val live = assertFailsWith<IllegalStateException> { mergeLive(mapOf(default to mapOf("s" to live(1)), test to mapOf("s" to live(2)))) }
        assertEquals("session s is in ${default.dir} and ${test.dir}", live.message)
    }

    @Test
    fun `merged live entries keep pid and profile`() {
        val merged = mergeLive(mapOf(default to mapOf("d" to live(7)), test to mapOf("s" to live(42))))
        assertEquals(42L, merged["s"]!!.pid)
        assertEquals("test", merged["s"]!!.profile)
        assertEquals("default", merged["d"]!!.profile)
    }

    @Test
    fun `what a refresh writes starts no other, what it reads does`() {
        val myAir = dir.resolve(".my-air").createDirectories()
        val profile = Profile("default", dir.resolve(".claude"))
        val project = profile.dir.resolve("projects/E--p").createDirectories()
        profile.dir.resolve("sessions").createDirectories()
        val transcript = project.resolve("s1.jsonl").apply { writeText("{}\n") }
        val jar = dir.resolve("my-air.jar")
        ZipOutputStream(Files.newOutputStream(jar)).use { it.putNextEntry(ZipEntry("dev/myair/claude/A.class")) }
        val index = SessionIndex(myAir.resolve("search.db"))
        val board = myAir.resolve("taskbar").createDirectories().resolve("board.json")
        val refreshes = AtomicInteger()
        fun refresh() {
            refreshes.incrementAndGet()
            index.update(listOf(transcript))
            writeAtomically(board, "{}")
        }
        fun refreshesAfter(change: () -> Unit): Int {
            refreshes.set(0)
            change()
            Thread.sleep(2_000)
            return refreshes.get()
        }
        ProfileReaders(listOf(profile), myAir, jar) { refresh() }.use {
            // Windows may still report what was written just before the watch began.
            refreshesAfter {}
            assertEquals(1, refreshesAfter(::refresh), "the one asked for")
            for (file in listOf("structure.json", "pins.json", "plans/f1.json", "seen/s1")) {
                assertEquals(1, refreshesAfter { writeAtomically(myAir.resolve(file), "{}") }, file)
            }
        }
    }

    @Test
    fun `a profile without its sessions dir throws naming it`() {
        dir.resolve("projects").createDirectories()
        val e = assertFailsWith<IllegalStateException> { requireProfileDirs(Profile("test", dir)) }
        assertTrue(dir.resolve("sessions").toString() in e.message!!, e.message)
        dir.resolve("sessions").createDirectories()
        requireProfileDirs(Profile("test", dir))
    }
}
