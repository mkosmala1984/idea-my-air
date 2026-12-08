package dev.myair.claude

import com.google.gson.Gson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.appendText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TranscriptRepliesTest {
    @TempDir
    lateinit var dir: Path

    private val gson = Gson()

    private fun user(text: String, flags: String = MAIN, time: String = "2026-10-24T10:00:00Z") =
        """{$flags"type":"user","message":{"role":"user","content":${gson.toJson(text)}},"timestamp":"$time"}"""

    private fun assistant(vararg blocks: String, flags: String = MAIN, model: String = "claude-opus-4", time: String = "2026-10-24T10:01:00Z") =
        """{$flags"type":"assistant","message":{"model":"$model","role":"assistant","content":[${blocks.joinToString(",")}]},"timestamp":"$time"}"""

    private fun text(text: String) = """{"type":"text","text":${gson.toJson(text)}}"""
    private fun toolUse(name: String) = """{"type":"tool_use","name":${gson.toJson(name)},"input":{}}"""
    private fun toolResult() = """{"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"t1","content":"ok"}]},"timestamp":"2026-10-24T10:01:05Z"}"""

    private fun transcript(name: String, vararg lines: String): Path =
        dir.resolve("$name.jsonl").apply { writeText(lines.joinToString("") { it + "\n" }) }

    @Test
    fun `groups assistant text blocks per turn across tool calls and skips non-conversation lines`() {
        val file = transcript(
            "s1",
            user("First question", time = "2026-10-24T10:00:00Z"),
            assistant(text("Checking files..."), toolUse("Read"), time = "2026-10-24T10:00:10Z"),
            toolResult(),
            assistant(text("sidechain reply"), flags = SIDE),
            assistant(text("synthetic error"), model = "<synthetic>"),
            user("<system-reminder>injected</system-reminder>"),
            user("meta expansion", flags = """"isSidechain":false,"isMeta":true,"""),
            assistant(text("Here is the answer."), time = "2026-10-24T10:00:20Z"),
            user("Second question", time = "2026-10-24T10:01:00Z"),
            assistant(toolUse("Bash"), time = "2026-10-24T10:01:05Z"),
            toolResult(),
            assistant(text("Done!"), time = "2026-10-24T10:01:15Z"),
        )

        val result = TranscriptReplies.read(file)
        assertEquals(2, result.turns.size)

        val first = result.turns[0]
        assertEquals(1, first.index)
        assertEquals("First question", first.prompt)
        assertEquals(Instant.parse("2026-10-24T10:00:20Z"), first.timestamp)
        assertEquals(listOf("Checking files...", "Here is the answer."), first.blocks)
        assertEquals(
            listOf(
                ReplyChunk("Checking files...", Instant.parse("2026-10-24T10:00:10Z")),
                ReplyChunk("Here is the answer.", Instant.parse("2026-10-24T10:00:20Z")),
            ),
            first.chunks,
        )
        assertEquals("Checking files...\n\nHere is the answer.", first.text)
        assertEquals("Checking files...", first.preview)

        val second = result.turns[1]
        assertEquals(2, second.index)
        assertEquals("Second question", second.prompt)
        assertEquals(listOf("Done!"), second.blocks)
    }

    @Test
    fun `reads incrementally across user prompt and assistant reply boundaries`() {
        val file = transcript(
            "s1",
            user("Q1"),
            assistant(text("A1 part 1"), time = "2026-10-24T10:00:10Z"),
        )

        val r1 = TranscriptReplies.read(file)
        assertEquals(1, r1.turns.size)
        assertSame(r1, TranscriptReplies.read(file, r1))

        // Assistant appends another block in the same turn (after a tool call).
        file.appendText(toolResult() + "\n" + assistant(text("A1 part 2"), time = "2026-10-24T10:00:20Z") + "\n")
        val r2 = TranscriptReplies.read(file, r1)
        assertEquals(1, r2.turns.size)
        assertEquals(listOf("A1 part 1", "A1 part 2"), r2.turns[0].blocks)
        assertEquals(
            listOf(
                ReplyChunk("A1 part 1", Instant.parse("2026-10-24T10:00:10Z")),
                ReplyChunk("A1 part 2", Instant.parse("2026-10-24T10:00:20Z")),
            ),
            r2.turns[0].chunks,
        )

        // User sends Q2, read happens before assistant replies.
        file.appendText(user("Q2") + "\n")
        val r3 = TranscriptReplies.read(file, r2)
        assertEquals(1, r3.turns.size)

        // Assistant replies to Q2: must start turn #2 with prompt "Q2".
        file.appendText(assistant(text("A2"), time = "2026-10-24T10:01:00Z") + "\n")
        val r4 = TranscriptReplies.read(file, r3)
        assertEquals(2, r4.turns.size)
        assertEquals("Q2", r4.turns[1].prompt)
        assertEquals(listOf("A2"), r4.turns[1].blocks)
    }

    @Test
    fun `resets when file shrinks or switches to another transcript`() {
        val f1 = transcript("s1", user("Long prompt one to make the file larger"), assistant(text("Long answer one")))
        val r1 = TranscriptReplies.read(f1)
        assertEquals(1, r1.turns.size)

        f1.writeText(user("New") + "\n" + assistant(text("Short")) + "\n")
        val r2 = TranscriptReplies.read(f1, r1)
        assertEquals(1, r2.turns.size)
        assertEquals("New", r2.turns[0].prompt)
        assertEquals("Short", r2.turns[0].text)

        val f2 = transcript("s2", assistant(text("Orphan reply")))
        val r3 = TranscriptReplies.read(f2, r2)
        assertEquals(1, r3.turns.size)
        assertNull(r3.turns[0].prompt)
        assertEquals("Orphan reply", r3.turns[0].text)
    }

    @Test
    fun `matches query words across reply text and prompt case-insensitively`() {
        val turn = ReplyTurn(1, "Fix PostHog survey", Instant.now(), listOf("Updated identifyInstance in backend."))
        assertTrue(turn.matches(""))
        assertTrue(turn.matches("posthog backend"))
        assertTrue(turn.matches("IDENTIFYINSTANCE"))
        assertFalse(turn.matches("posthog missingword"))
    }

    @Test
    fun `returns empty for missing file`() {
        assertEquals(TranscriptReplies.EMPTY, TranscriptReplies.read(dir.resolve("missing.jsonl")))
    }

    private companion object {
        const val MAIN = """"isSidechain":false,"""
        const val SIDE = """"isSidechain":true,"""
    }
}
