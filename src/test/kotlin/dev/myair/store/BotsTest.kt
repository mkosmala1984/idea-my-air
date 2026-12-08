package dev.myair.store

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.writeText

class BotsTest {
    private val now = Instant.parse("2026-12-08T10:00:00Z")

    private val sample = BotConfig(
        enabled = true,
        profile = "work",
        model = "sonnet",
        effort = "high",
        dir = "/repo",
        addDirs = listOf("/shared"),
        worktree = true,
        base = "main",
        allowedTools = listOf("Read", "Edit", "Bash(git:*)"),
        disabledMcpServers = listOf("noisy"),
        manager = PlanManager("mgr-1", Path.of("/repo"), Path.of("/repo"), "work"),
        triggers = listOf(
            BotTrigger("TR1", "Morning check", "Check build", TriggerKind.WEEKLY, true, setOf(DayOfWeek.MONDAY, DayOfWeek.FRIDAY), LocalTime.of(9, 0), since = now),
            BotTrigger("TR2", "Heartbeat", "Scan PRs", TriggerKind.INTERVAL, false, setOf(DayOfWeek.TUESDAY), everyMinutes = 120, from = LocalTime.of(9, 0), until = LocalTime.of(17, 0), worktree = false, since = now),
            BotTrigger("TR3", "Ad hoc", "Run report", TriggerKind.MANUAL, true, since = now),
        ),
        next = 4,
    )

    @Test
    fun `round-trips bot config through json`() {
        val json = sample.toJson()
        val parsed = parseBot(json, Path.of("bot.json"))
        assertEquals(sample, parsed)
    }

    @Test
    fun `rejects unknown keys and newer format versions`() {
        val unknown = sample.toJson().replace("\"next\": 4", "\"next\": 4, \"extra\": true")
        assertThrows(IllegalStateException::class.java) { parseBot(unknown, Path.of("bot.json")) }
        val newer = sample.toJson().replace("\"format\": 1", "\"format\": 99")
        val msg = assertThrows(IllegalStateException::class.java) { parseBot(newer, Path.of("bot.json")) }.message!!
        assertTrue("newer than" in msg, msg)
    }

    @Test
    fun `validates trigger schedule invariants`() {
        assertThrows(IllegalArgumentException::class.java) {
            BotTrigger("TR1", "Bad weekly", "p", TriggerKind.WEEKLY, days = emptySet(), time = LocalTime.of(9, 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BotTrigger("TR1", "Bad interval", "p", TriggerKind.INTERVAL, days = setOf(DayOfWeek.MONDAY), everyMinutes = 2, from = LocalTime.of(9, 0), until = LocalTime.of(17, 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BotTrigger("TR1", "Bad window", "p", TriggerKind.INTERVAL, days = setOf(DayOfWeek.MONDAY), everyMinutes = 30, from = LocalTime.of(18, 0), until = LocalTime.of(9, 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BotTrigger("TR1", "Bad manual", "p", TriggerKind.MANUAL, days = setOf(DayOfWeek.MONDAY))
        }
    }

    @Test
    fun `BotFiles reads, writes, snapshots memory history, and keeps broken bots as failures`(@TempDir dir: Path) {
        val files = BotFiles(dir, keepMemorySnapshots = 2)
        files.write("b1", sample)
        files.writeSoul("b1", "# Soul\nBe helpful.\n")
        files.writeMemory("b1", "# Memory\nv1\n", now)
        files.writeMemory("b1", "# Memory\nv2\n", now.plusSeconds(1))
        files.writeMemory("b1", "# Memory\nv3\n", now.plusSeconds(2))
        files.writeMemory("b1", "# Memory\nv4\n", now.plusSeconds(3))

        assertEquals("# Soul\nBe helpful.\n", files.readSoul("b1"))
        assertEquals("# Memory\nv4\n", files.readMemory("b1"))
        // Only the newest 2 snapshots are kept.
        assertEquals(2, files.memoryHistoryDir("b1").listDirectoryEntries("memory-*.md").size)

        // Broken bot.json stays in readAll() as a failure.
        val brokenFile = files.file("broken")
        brokenFile.parent.toFile().mkdirs()
        brokenFile.writeText("{ not valid json")
        val all = files.readAll()
        assertEquals(setOf("b1", "broken"), all.keys)
        assertTrue(all["b1"]!!.isSuccess)
        assertFalse(all["broken"]!!.isSuccess)
    }

    @Test
    fun `claudeArgs builds expected flags and prompt`() {
        val args = sample.claudeArgs("sess-1", "Run check")
        assertEquals(
            listOf("--session-id", "sess-1", "--model", "sonnet", "--effort", "high", "--add-dir", "/shared", "--allowedTools", "Read,Edit,Bash(git:*)", "--", "Run check"),
            args,
        )
    }
}
