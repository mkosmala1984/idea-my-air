package dev.myair.remote

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

class TranscriptFeedTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `reads prompts, assistant blocks, tool calls, errors, and incremental updates`() {
        val file = tempDir.resolve("session-1.jsonl")
        val initialLines = listOf(
            """{"type":"user","timestamp":"2026-12-03T10:00:00Z","message":{"role":"user","content":"Fix the bug"}}""",
            """{"type":"assistant","timestamp":"2026-12-03T10:00:02Z","message":{"model":"claude-sonnet-4","content":[{"type":"text","text":"Let me check the file."},{"type":"tool_use","id":"tool_1","name":"Read","input":{"file_path":"src/App.kt"}}]}}""",
            """{"type":"user","timestamp":"2026-12-03T10:00:03Z","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"tool_1","is_error":true,"content":"File not found"}]}}""",
            """{"type":"assistant","timestamp":"2026-12-03T10:00:05Z","message":{"model":"claude-sonnet-4","content":[{"type":"text","text":"I found the issue."}]}}""",
        ).joinToString("\n", postfix = "\n")
        Files.writeString(file, initialLines)

        val feed1 = TranscriptFeed.read(file)
        assertEquals(1, feed1.turns.size)
        val turn1 = feed1.turns.single()
        assertEquals(1, turn1.index)
        assertEquals("Fix the bug", turn1.prompt)
        assertEquals(listOf("Let me check the file.", "I found the issue."), turn1.blocks)
        assertEquals(1, turn1.tools.size)
        assertEquals("Read", turn1.tools.single().name)
        assertEquals("src/App.kt", turn1.tools.single().summary)
        assertTrue(turn1.tools.single().isError)
        assertNull(feed1.pendingPrompt)

        // Append a new human prompt without an assistant reply yet -> pendingPrompt
        val nextPrompt = """{"type":"user","timestamp":"2026-12-03T10:01:00Z","message":{"role":"user","content":"Now run tests"}}""" + "\n"
        Files.writeString(file, nextPrompt, StandardOpenOption.APPEND)

        val feed2 = TranscriptFeed.read(file, feed1)
        assertEquals(1, feed2.turns.size)
        assertEquals("Now run tests", feed2.pendingPrompt)
        assertEquals("2026-12-03T10:01:00Z", feed2.pendingPromptTimestamp)

        // Append assistant reply -> closes pendingPrompt into turn 2
        val nextReply = """{"type":"assistant","timestamp":"2026-12-03T10:01:05Z","message":{"model":"claude-sonnet-4","content":[{"type":"tool_use","id":"tool_2","name":"Bash","input":{"command":"./gradlew test"}},{"type":"text","text":"All green!"}]}}""" + "\n"
        Files.writeString(file, nextReply, StandardOpenOption.APPEND)

        val feed3 = TranscriptFeed.read(file, feed2)
        assertEquals(2, feed3.turns.size)
        assertNull(feed3.pendingPrompt)
        val turn2 = feed3.turns[1]
        assertEquals(2, turn2.index)
        assertEquals("Now run tests", turn2.prompt)
        assertEquals(listOf("All green!"), turn2.blocks)
        assertEquals("Bash", turn2.tools.single().name)
        assertEquals("./gradlew test", turn2.tools.single().summary)
        assertFalse(turn2.tools.single().isError)
    }

    @Test
    fun `skips sidechains, meta messages, and synthetic replies`() {
        val file = tempDir.resolve("session-2.jsonl")
        val lines = listOf(
            """{"type":"user","isMeta":true,"timestamp":"2026-12-03T10:00:00Z","message":{"role":"user","content":"meta"}}""",
            """{"type":"user","isSidechain":true,"timestamp":"2026-12-03T10:00:01Z","message":{"role":"user","content":"sidechain"}}""",
            """{"type":"assistant","timestamp":"2026-12-03T10:00:02Z","message":{"model":"<synthetic>","content":[{"type":"text","text":"synthetic"}]}}""",
            """{"type":"user","timestamp":"2026-12-03T10:00:03Z","message":{"role":"user","content":"Hello"}}""",
            """{"type":"assistant","timestamp":"2026-12-03T10:00:04Z","message":{"model":"claude-sonnet-4","content":[{"type":"text","text":"Hi there"}]}}""",
        ).joinToString("\n", postfix = "\n")
        Files.writeString(file, lines)

        val feed = TranscriptFeed.read(file)
        assertEquals(1, feed.turns.size)
        assertEquals("Hello", feed.turns.single().prompt)
        assertEquals(listOf("Hi there"), feed.turns.single().blocks)
    }
}
