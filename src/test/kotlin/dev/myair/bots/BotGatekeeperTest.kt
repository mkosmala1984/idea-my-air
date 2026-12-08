package dev.myair.bots

import dev.myair.store.BotConfig
import dev.myair.store.BotGatekeeper
import dev.myair.store.BotTrigger
import dev.myair.store.GatekeeperKind
import dev.myair.store.ShellCondition
import dev.myair.store.TriggerKind
import dev.myair.store.parseBot
import dev.myair.store.toJson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

class BotGatekeeperTest {
    private val now = Instant.parse("2026-12-08T10:00:00Z")

    @Test
    fun `BotGatekeeper validates shell and haiku invariants and round-trips through bot json`() {
        assertThrows(IllegalArgumentException::class.java) { BotGatekeeper(GatekeeperKind.SHELL, command = null) }
        assertThrows(IllegalArgumentException::class.java) { BotGatekeeper(GatekeeperKind.SHELL, command = "echo hi", question = "bad") }
        assertThrows(IllegalArgumentException::class.java) { BotGatekeeper(GatekeeperKind.HAIKU, question = null) }
        assertThrows(IllegalArgumentException::class.java) { BotGatekeeper(GatekeeperKind.SHELL, command = "echo hi", timeoutSeconds = 2) }

        val shellGate = BotGatekeeper(GatekeeperKind.SHELL, command = "./gradlew test", condition = ShellCondition.NON_ZERO_EXIT, timeoutSeconds = 120)
        val haikuGate = BotGatekeeper(GatekeeperKind.HAIKU, command = "git status -s", question = "Anything urgent?", timeoutSeconds = 45)
        val bot = BotConfig(
            triggers = listOf(
                BotTrigger("TR1", "Test watch", "Fix tests", TriggerKind.INTERVAL, days = setOf(DayOfWeek.MONDAY), everyMinutes = 60, from = LocalTime.of(9, 0), until = LocalTime.of(17, 0), since = now, gatekeeper = shellGate),
                BotTrigger("TR2", "Heartbeat", "Triage repo", TriggerKind.WEEKLY, days = setOf(DayOfWeek.TUESDAY), time = LocalTime.of(9, 0), since = now, gatekeeper = haikuGate),
            ),
            next = 3,
        )
        assertEquals(bot, parseBot(bot.toJson(), Path.of("bot.json")))
    }

    @Test
    fun `BotChanges adds, updates, and clears trigger gatekeepers`() {
        val added = BotChanges.apply(
            BotConfig(),
            """
            [{
              "op":"add_trigger",
              "name":"Test watch",
              "prompt":"Investigate failures",
              "kind":"interval",
              "days":["MON"],
              "everyMinutes":60,
              "from":"09:00",
              "until":"17:00",
              "gatekeeper":{"kind":"shell","command":"./gradlew test","condition":"non_zero_exit","timeoutSeconds":90}
            }]
            """.trimIndent(),
            now,
        )
        val gate = added.triggers.single().gatekeeper!!
        assertEquals(GatekeeperKind.SHELL, gate.kind)
        assertEquals("./gradlew test", gate.command)
        assertEquals(ShellCondition.NON_ZERO_EXIT, gate.condition)
        assertEquals(90, gate.timeoutSeconds)

        val toHaiku = BotChanges.apply(
            added,
            """[{"op":"update_trigger","id":"TR1","gatekeeper":{"kind":"haiku","question":"Any issues?"}}]""",
            now,
        )
        assertEquals(GatekeeperKind.HAIKU, toHaiku.triggers.single().gatekeeper!!.kind)
        assertEquals("Any issues?", toHaiku.triggers.single().gatekeeper!!.question)

        val cleared = BotChanges.apply(
            toHaiku,
            """[{"op":"update_trigger","id":"TR1","gatekeeper":null}]""",
            now,
        )
        assertNull(cleared.triggers.single().gatekeeper)
    }

    @Test
    fun `evaluateShellGate handles all three shell conditions`() {
        assertEquals(GateDecision.Skip("shell check exited 0"), evaluateShellGate(ShellCondition.NON_ZERO_EXIT, 0, "ok", ""))
        assertEquals(GateDecision.Run("shell check exited 1", "FAIL: testA"), evaluateShellGate(ShellCondition.NON_ZERO_EXIT, 1, "", "FAIL: testA"))

        assertEquals(GateDecision.Run("shell check exited 0", "found"), evaluateShellGate(ShellCondition.ZERO_EXIT, 0, "found", ""))
        assertEquals(GateDecision.Skip("shell check exited 2"), evaluateShellGate(ShellCondition.ZERO_EXIT, 2, "", ""))

        assertEquals(GateDecision.Skip("shell check produced no output"), evaluateShellGate(ShellCondition.NON_EMPTY_OUTPUT, 0, "   \n ", ""))
        assertEquals(GateDecision.Run("shell check produced output", "M file.kt"), evaluateShellGate(ShellCondition.NON_EMPTY_OUTPUT, 0, "M file.kt\n", ""))
        assertTrue(evaluateShellGate(ShellCondition.NON_EMPTY_OUTPUT, 1, "", "boom") is GateDecision.Error)
    }

    @Test
    fun `parseGatekeeperReply parses Haiku structured output and rejects errors`() {
        val runJson = """{"type":"result","is_error":false,"structured_output":{"shouldRun":true,"reason":"3 failing tests detected"}}"""
        assertEquals(
            GateDecision.Run("3 failing tests detected", "probe-out"),
            parseGatekeeperReply(runJson, "probe-out"),
        )
        val skipJson = """{"type":"result","is_error":false,"structured_output":{"shouldRun":false,"reason":"Working tree is clean and no new commits"}}"""
        assertEquals(
            GateDecision.Skip("Working tree is clean and no new commits"),
            parseGatekeeperReply(skipJson, "probe-out"),
        )
        val errJson = """{"type":"result","is_error":true,"result":"auth expired"}"""
        assertTrue(parseGatekeeperReply(errJson) is GateDecision.Error)
        assertTrue(parseGatekeeperReply("not json") is GateDecision.Error)
    }

    @Test
    fun `promptWithGateContext prepends gate reason and probe output`() {
        val enriched = promptWithGateContext("Fix tests", GateDecision.Run("shell check exited 1", "AssertionError"))
        assertTrue("[Gatekeeper triggered this run: shell check exited 1]" in enriched)
        assertTrue("AssertionError" in enriched)
        assertTrue(enriched.endsWith("Fix tests"))
    }

    @Test
    fun `BotRunRecords persists GATE_SKIPPED records cleanly`(@TempDir dir: Path) {
        val records = BotRunRecords(dir, ZoneId.of("UTC"))
        val rec = BotRunRecord("b1", "TR1", "Check", now, false, 100L, now, "s1", BotRunState.GATE_SKIPPED, "shell check exited 0", false, now)
        assertTrue(records.claim(rec))
        val loaded = records.ofBot("b1").single()
        assertEquals(BotRunState.GATE_SKIPPED, loaded.state)
        assertEquals("shell check exited 0", loaded.error)
    }

    @Test
    fun `runShellProbe executes a real command in working directory`(@TempDir dir: Path) {
        val res = runShellProbe("echo hello-gatekeeper", dir, 15)
        assertEquals(0, res.exitCode)
        assertTrue("hello-gatekeeper" in res.stdout)
    }
}
