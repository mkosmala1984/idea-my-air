package dev.myair.worktrees

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

class WorktreeDiffAnalyzerTest {

    @Test
    fun `parses valid Haiku structured output envelope`() {
        val stdout = """
            {"type":"result","is_error":false,"structured_output":{"importance":"disposable","summary":"Only temporary debug logging in a single scratch file."}}
        """.trimIndent()
        val now = Instant.parse("2026-10-10T10:00:00Z")
        val result = parseDiffAssessment(stdout, "sig-1", now)

        assertEquals(DiffImportance.DISPOSABLE, result.importance)
        assertEquals("Only temporary debug logging in a single scratch file.", result.summary)
        assertEquals("sig-1", result.signature)
        assertEquals(now, result.assessedAt)
    }

    @Test
    fun `fails loudly on error envelope or unknown importance`() {
        val errStdout = """{"is_error":true,"result":"rate limited"}"""
        assertThrows(IllegalStateException::class.java) {
            parseDiffAssessment(errStdout, "sig")
        }

        val badImportance = """{"is_error":false,"structured_output":{"importance":"maybe","summary":"x"}}"""
        assertThrows(IllegalStateException::class.java) {
            parseDiffAssessment(badImportance, "sig")
        }
    }

    @Test
    fun `prompt includes worktree metadata and diff excerpt`() {
        val prompt = diffAssessmentPrompt(
            worktreeName = "auth-fix",
            branch = "feat/auth-fix",
            merged = true,
            commitsAhead = 0,
            diffExcerpt = "M src/Auth.kt",
        )
        assertTrue(prompt.contains("auth-fix"))
        assertTrue(prompt.contains("feat/auth-fix"))
        assertTrue(prompt.contains("Branch merged into base: true"))
        assertTrue(prompt.contains("M src/Auth.kt"))
    }
}
