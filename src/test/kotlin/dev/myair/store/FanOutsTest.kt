package dev.myair.store

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FanOutsTest {
    @TempDir
    lateinit var dir: Path

    private val now = Instant.parse("2026-12-10T09:00:00Z")

    private fun sampleRun(id: String = "run-1", winner: String? = null) = FanOutRun(
        id = id,
        kind = FanOutKind.VARIANTS,
        created = now,
        title = "Fix login",
        mainRoot = Path.of("E:/repo"),
        base = "origin/main",
        baseCommit = "abc1234def5678",
        prompt = "Fix the login redirect loop",
        folderId = "folder-1",
        winnerSessionId = winner,
        entries = listOf(
            FanOutEntry("s1", "Opus · High", "opus", "high", Path.of("E:/repo/.claude/worktrees/w1"), "origin-main-2026-12-10-run1-opus-high"),
            FanOutEntry("s2", "Sonnet · Medium", "sonnet", "medium", Path.of("E:/repo/.claude/worktrees/w2"), "origin-main-2026-12-10-run1-sonnet-medium"),
        ),
    )

    @Test
    fun `fan-out runs round-trip through json and store`() {
        val store = FanOutStore(dir.resolve("fanouts.json"))
        assertEquals(emptyList(), store.read())

        val r1 = sampleRun("run-1")
        val r2 = sampleRun("run-2", winner = "s1")
        store.add(r1)
        store.add(r2)
        assertEquals(listOf(r2, r1), store.read())
        assertEquals(r2, store.findBySession("s1"))
        assertNull(store.findBySession("unknown"))
    }

    @Test
    fun `rejects unknown keys, unsupported version, fewer than 2 entries, and unknown winner`() {
        assertThrows<IllegalStateException> { parseFanOuts("""{"version": 2, "runs": []}""") }
        assertThrows<IllegalStateException> { parseFanOuts("""{"version": 1, "runs": [], "extra": true}""") }
        assertThrows<IllegalArgumentException> {
            sampleRun().copy(entries = sampleRun().entries.take(1))
        }
        assertThrows<IllegalArgumentException> {
            sampleRun(winner = "nope")
        }
        val badFile = dir.resolve("bad.json").apply { writeText("""{"version":1,"runs":[{"id":"r","kind":"variants","created":"2026-12-10T09:00:00Z","title":"t","mainRoot":"E:/r","base":"main","baseCommit":"abc","unknown":1,"entries":[]}]}""") }
        assertThrows<IllegalStateException> { FanOutStore(badFile).read() }
    }
}
