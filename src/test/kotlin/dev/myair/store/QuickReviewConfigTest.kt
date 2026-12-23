package dev.myair.store

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class QuickReviewConfigTest {
    @Test
    fun `missing config file returns default 3-role configuration`(@TempDir dir: Path) {
        val store = QuickReviewConfigStore(dir.resolve("quick-review.json"))
        val config = store.read().getOrThrow()
        assertEquals("high", config.effort)
        assertTrue(config.includePrevention)
        assertTrue(config.filterNoise)
        assertEquals(3, config.reviewers.size)
        assertEquals(
            listOf("correctness-completeness", "architecture-security", "tests-regressions"),
            config.reviewers.map { quickReviewerSlug(it.name) },
        )
    }

    @Test
    fun `round-trips custom reviewers with model, effort, and enabled flags`(@TempDir dir: Path) {
        val store = QuickReviewConfigStore(dir.resolve("quick-review.json"))
        val custom = QuickReviewConfig(
            model = "opus",
            effort = "xhigh",
            includePrevention = false,
            filterNoise = true,
            reviewers = listOf(
                QuickReviewer("Logic", "Checks logic", "Find bugs", model = "sonnet", effort = "high", enabled = true),
                QuickReviewer("Sec", "Checks security", "Find vulns", model = null, effort = "low", enabled = false),
            ),
        )
        store.write(custom)
        assertEquals(custom, store.read().getOrThrow())
        assertFalse(store.read().getOrThrow().includePrevention)
    }

    @Test
    fun `rejects unknown keys and colliding reviewer slugs`() {
        assertThrows(IllegalStateException::class.java) {
            parseQuickReviewConfig("""{"bogus": true}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            QuickReviewConfig(
                reviewers = listOf(
                    QuickReviewer("Logic Check", "a", "p1"),
                    QuickReviewer("logic-check", "b", "p2"),
                ),
            )
        }
    }
}
