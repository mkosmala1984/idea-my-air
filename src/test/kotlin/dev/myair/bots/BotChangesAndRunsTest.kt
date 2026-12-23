package dev.myair.bots

import dev.myair.botview.botFolderName
import dev.myair.botview.botParent
import dev.myair.folders.Plan
import dev.myair.folders.SessionFolders
import dev.myair.schedule.Verdict
import dev.myair.store.BotConfig
import dev.myair.store.PlanManager
import dev.myair.store.TriggerKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId

class BotChangesAndRunsTest {
    private val t0 = Instant.parse("2026-12-08T10:00:00Z")
    private val t1 = Instant.parse("2026-12-08T11:00:00Z")

    @Test
    fun `BotChanges applies trigger and setting ops atomically`() {
        val base = BotConfig()
        val added = BotChanges.apply(
            base,
            """
            [
              {"op":"add_trigger","name":"Check","prompt":"Run tests","kind":"interval","days":["MON","WED"],"everyMinutes":60,"from":"09:00","until":"17:00"},
              {"op":"set_settings","model":"sonnet","worktree":true,"base":"main","allowedTools":["Read","Edit"]}
            ]
            """.trimIndent(),
            t0,
        )
        assertEquals(1, added.triggers.size)
        assertEquals("TR1", added.triggers[0].id)
        assertEquals(2, added.next)
        assertEquals("sonnet", added.model)
        assertTrue(added.worktree)
        assertEquals("main", added.base)

        // Changing schedule bumps `since`; changing only prompt keeps `since`.
        val promptOnly = BotChanges.apply(added, """[{"op":"update_trigger","id":"TR1","prompt":"Run fast tests"}]""", t1)
        assertEquals(t0, promptOnly.triggers[0].since)

        val scheduleChanged = BotChanges.apply(added, """[{"op":"update_trigger","id":"TR1","everyMinutes":120}]""", t1)
        assertEquals(t1, scheduleChanged.triggers[0].since)

        // Switching kind clears old schedule fields cleanly.
        val toManual = BotChanges.apply(added, """[{"op":"update_trigger","id":"TR1","kind":"manual"}]""", t1)
        assertEquals(TriggerKind.MANUAL, toManual.triggers[0].kind)
        assertTrue(toManual.triggers[0].days.isEmpty())

        // Delete keeps next counter monotonically increasing.
        val deleted = BotChanges.apply(added, """[{"op":"delete_trigger","id":"TR1"}]""", t1)
        assertTrue(deleted.triggers.isEmpty())
        assertEquals(2, deleted.next)

        // Unknown op or unknown field throws naming the 1-based change.
        val err = assertThrows(IllegalArgumentException::class.java) {
            BotChanges.apply(added, """[{"op":"set_enabled","enabled":false,"bogus":1}]""", t1)
        }.message!!
        assertTrue("change 1" in err && "bogus" in err, err)
    }

    @Test
    fun `applyMemoryUpdate supports append and replace`() {
        assertEquals("- fact 1\n", applyMemoryUpdate("", "append", "- fact 1"))
        assertEquals("- fact 1\n\n- fact 2\n", applyMemoryUpdate("- fact 1\n", "append", "- fact 2"))
        assertEquals("# Clean\n", applyMemoryUpdate("- old", "replace", "# Clean"))
        assertThrows(IllegalArgumentException::class.java) { applyMemoryUpdate("", "append", "   ") }
        assertThrows(IllegalArgumentException::class.java) { applyMemoryUpdate("", "merge", "x") }
    }

    @Test
    fun `BotRunRecords claims atomically, updates, and prunes old records`(@TempDir dir: Path) {
        val records = BotRunRecords(dir, ZoneId.of("UTC"))
        val rec = BotRunRecord("b1", "TR1", "Check", t0, false, 100L, t0, "s1", BotRunState.STARTING, null, false, t0)
        assertTrue(records.claim(rec))
        assertFalse(records.claim(rec))
        assertTrue(records.exists("b1", "TR1", t0))

        records.update(rec.copy(state = BotRunState.STARTED, worktree = "/wt/1", branch = "worktree-main"))
        val loaded = records.ofBot("b1")
        assertEquals(1, loaded.size)
        assertEquals(BotRunState.STARTED, loaded[0].state)
        assertEquals("worktree-main", loaded[0].branch)

        // Pruning > 90 days later removes the record.
        records.prune(t0.plusSeconds(91L * 86400))
        assertTrue(records.ofBot("b1").isEmpty())
    }

    @Test
    fun `botVerdict settles started, timed out, and orphaned runs`() {
        val started = BotRunRecord("b1", "TR1", "Check", t0, false, 100L, t0, "s1", BotRunState.STARTED, null, false, t0)
        assertEquals(Verdict.Ran, botVerdict(started, own = true, ideAlive = true, hasTranscript = true, processRuns = true, readAt = t0.plusSeconds(10)))
        assertNull(botVerdict(started, own = true, ideAlive = true, hasTranscript = false, processRuns = true, readAt = t0.plusSeconds(60)))
        assertEquals(
            Verdict.Failed("no first message within 5 minutes", close = true),
            botVerdict(started, own = true, ideAlive = true, hasTranscript = false, processRuns = true, readAt = t0.plusSeconds(301)),
        )
        assertEquals(
            Verdict.Failed("the IDE running it ended", close = false),
            botVerdict(started, own = false, ideAlive = false, hasTranscript = false, processRuns = false, readAt = t0.plusSeconds(10)),
        )
        // The session list was last read before the run began, so it cannot tell whether the run wrote anything.
        assertNull(botVerdict(started, own = true, ideAlive = true, hasTranscript = false, processRuns = false, readAt = t0.minusSeconds(3600)))
    }

    @Test
    fun `botParent places bots outside plans, reviews, canvases, and other bots`() {
        val s = SessionFolders()
            .createFolder(null, "proj", "proj")
            .createFolder("proj", "p", "Plan", plan = Plan())
            .createFolder("p", "inP", "child")
            .createFolder("proj", "b", "Bot: Existing")
        assertEquals("proj", botParent(s, emptySet(), emptySet(), setOf("b"), "proj"))
        assertEquals("proj", botParent(s, emptySet(), emptySet(), setOf("b"), "p"))
        assertEquals("proj", botParent(s, emptySet(), emptySet(), setOf("b"), "inP"))
        assertEquals("proj", botParent(s, emptySet(), emptySet(), setOf("b"), "b"))
        assertEquals("Bot: Repo-A", botFolderName(s, "proj", "Repo/A"))
        assertEquals("Bot: Existing (2)", botFolderName(s, "proj", "Existing"))
    }

    @Test
    fun `managedBotFolder finds the bot managed by a session`() {
        val m = PlanManager("m1", Path.of("/r"), Path.of("/r"))
        val bots = mapOf("b1" to Result.success(BotConfig()), "b2" to Result.success(BotConfig(manager = m)))
        assertEquals("b2", managedBotFolder(bots, "m1"))
        assertNull(managedBotFolder(bots, "other"))
    }

    @Test
    fun `all built-in templates produce valid BotConfigs`() {
        BOT_TEMPLATES.forEach { t ->
            val cfg = botFromTemplate(t, dir = "/repo", now = t0)
            assertTrue(cfg.enabled)
            assertEquals(t.defaultWorktree, cfg.worktree)
            assertTrue(t.soul.isNotBlank())
        }
    }
}
