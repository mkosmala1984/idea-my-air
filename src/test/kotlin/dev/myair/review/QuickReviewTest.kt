package dev.myair.review

import com.google.gson.JsonParser
import dev.myair.store.QuickReviewConfig
import dev.myair.store.QuickReviewer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText

class QuickReviewTest {
    @Test
    fun `classifies lockfiles and generated files as noise while keeping source and test files as signal`() {
        val (signal, noise) = classifyQuickReviewFiles(
            listOf(
                "src/main/kotlin/App.kt",
                "src/test/kotlin/AppTest.kt",
                "package-lock.json",
                "build/generated/Schema.kt",
            ),
            filterNoise = true,
        )
        assertEquals(listOf("src/main/kotlin/App.kt", "src/test/kotlin/AppTest.kt"), signal)
        assertEquals(setOf("package-lock.json", "build/generated/Schema.kt"), noise.keys)
    }

    @Test
    fun `builds compact single-line --agents json only for enabled reviewers`() {
        val json = quickReviewAgentsJson(
            listOf(
                QuickReviewer("Logic & Bugs", "Checks logic", "Find logic bugs", model = "sonnet", effort = "high", enabled = true),
                QuickReviewer("Disabled Role", "Skipped", "Never run", enabled = false),
            ),
        )
        assertFalse(json.contains('\n'))
        val obj = JsonParser.parseString(json).asJsonObject
        assertEquals(setOf("logic-bugs"), obj.keySet())
        val entry = obj.getAsJsonObject("logic-bugs")
        assertEquals("Checks logic", entry.get("description").asString)
        assertEquals("Find logic bugs", entry.get("prompt").asString)
        assertEquals("sonnet", entry.get("model").asString)
        assertEquals("high", entry.get("effort").asString)
    }

    @Test
    fun `builds conductor args with --model, --effort, --agents, prompt file, and first message`(@TempDir dir: Path) {
        val preflight = QuickReviewPreflight(
            branch = "feat/retry",
            base = "main",
            mergeBase = "abc1234",
            head = "def5678",
            signalFiles = listOf("src/Retry.kt"),
            noiseFiles = mapOf("yarn.lock" to setOf(DiffNoiseTag.LOCKFILE)),
            prNumber = 42,
            context = "Add 429 retry",
        )
        val args = quickReviewClaudeArgs(
            config = QuickReviewConfig(model = "opus", effort = "high"),
            preflight = preflight,
            promptDir = dir,
        )
        assertEquals("--model", args[0])
        assertEquals("opus", args[1])
        assertEquals("--effort", args[2])
        assertEquals("high", args[3])
        assertEquals("--agents", args[4])
        assertEquals("--append-system-prompt-file", args[6])
        val promptFile = Path.of(args[7])
        assertTrue(promptFile.exists())
        val promptText = promptFile.readText()
        assertTrue(promptText.contains("run_in_background: true"))
        assertTrue(promptText.contains("PR #42"))
        assertTrue(promptText.contains("Add 429 retry"))
        assertTrue(promptText.contains("Deterministic prevention"))
        assertEquals("--", args[8])
        assertTrue(args[9].contains("feat/retry"))
        assertFalse(args[9].contains('\n'))
    }

    @Test
    fun `refuses quick review when no reviewer is enabled`(@TempDir dir: Path) {
        val disabled = QuickReviewConfig(
            reviewers = listOf(QuickReviewer("Only", "desc", "prompt", enabled = false)),
        )
        assertThrows(IllegalArgumentException::class.java) {
            quickReviewClaudeArgs(disabled, QuickReviewPreflight("feat/x", "main"), dir)
        }
    }
}
