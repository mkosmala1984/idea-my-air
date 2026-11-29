package dev.myair.dashboard

import com.google.gson.JsonParseException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectory
import kotlin.io.path.fileSize
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TranscriptPreviewTest {
    @TempDir
    lateinit var dir: Path

    private fun userLine(
        contentJson: String,
        sidechain: Boolean = false,
        meta: Boolean = false,
    ): String {
        val metaPart = if (meta) "\"isMeta\":true," else ""
        return """{"isSidechain":$sidechain,$metaPart"type":"user","message":{"role":"user","content":$contentJson}}"""
    }

    private fun userText(text: String, sidechain: Boolean = false, meta: Boolean = false) =
        userLine("\"${escapeJson(text)}\"", sidechain = sidechain, meta = meta)

    private fun assistantLine(
        contentJson: String,
        model: String = "claude-sonnet-4-5",
        sidechain: Boolean = false,
        meta: Boolean = false,
    ): String {
        val metaPart = if (meta) "\"isMeta\":true," else ""
        return """{"isSidechain":$sidechain,$metaPart"type":"assistant","message":{"model":"$model","role":"assistant","content":$contentJson}}"""
    }

    private fun textBlock(text: String) = """{"type":"text","text":"${escapeJson(text)}"}"""

    private fun toolUseBlock(name: String = "Read", payload: String = "") =
        """{"type":"tool_use","id":"t1","name":"$name","input":{"data":"${escapeJson(payload)}"}}"""

    private fun toolResultUserLine(payload: String = "ok") =
        userLine("""[{"type":"tool_result","tool_use_id":"t1","content":"${escapeJson(payload)}"}]""")

    private fun escapeJson(value: String): String = buildString(value.length) {
        for (ch in value) when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(ch)
        }
    }

    @Test
    fun `missing, directory, empty, and blank-only files return empty preview`() {
        assertEquals(TranscriptPreview(null, null, 0), readTranscriptPreview(dir.resolve("missing.jsonl")))

        val subDir = dir.resolve("folder").createDirectory()
        assertEquals(TranscriptPreview(null, null, 0), readTranscriptPreview(subDir))

        val empty = dir.resolve("empty.jsonl").apply { writeText("") }
        assertEquals(TranscriptPreview(null, null, 0), readTranscriptPreview(empty))

        val blank = dir.resolve("blank.jsonl").apply { writeText("\n  \r\n\t\n") }
        assertEquals(TranscriptPreview(null, null, 0), readTranscriptPreview(blank))
    }

    @Test
    fun `small transcript extracts last human prompt, last assistant reply, and prompt count untruncated`() {
        val longPrompt = "First line of prompt " + "p".repeat(500)
        val longReply = "Detailed assistant answer " + "r".repeat(500)
        val file = dir.resolve("small.jsonl")
        file.writeText(
            listOf(
                """{"type":"custom-title","customTitle":"Session title"}""",
                userText("initial question"),
                assistantLine("[${textBlock("first answer")}]"),
                "",
                userText(longPrompt),
                assistantLine("[${textBlock(longReply)}]"),
                "",
            ).joinToString("\r\n") + "\r\n",
        )

        val preview = readTranscriptPreview(file)
        assertEquals(TranscriptPreview(longPrompt, longReply, 2), preview)
    }

    @Test
    fun `skips sidechain, meta, tool-only turns, blank replies, tool results, harness tags, and synthetic model`() {
        val file = dir.resolve("filtered.jsonl")
        file.writeText(
            listOf(
                userText("kept prompt"),
                assistantLine("[${textBlock("kept reply")}]"),
                userText("sidechain prompt", sidechain = true),
                assistantLine("[${textBlock("sidechain reply")}]", sidechain = true),
                userText("meta prompt", meta = true),
                assistantLine("[${textBlock("meta reply")}]", meta = true),
                userText("<local-command-caveat>caveat</local-command-caveat>"),
                userText("<system-reminder>reminder</system-reminder>"),
                toolResultUserLine("tool output"),
                assistantLine("[${toolUseBlock()}]"),
                assistantLine("""[{"type":"thinking","thinking":"hmm"}]"""),
                assistantLine("[${textBlock("   \n\t  ")}]"),
                assistantLine("[${textBlock("synthetic error")}]", model = "<synthetic>"),
                assistantLine("\"synthetic plain\"", model = "<synthetic>"),
            ).joinToString("\n") + "\n",
        )

        assertEquals(TranscriptPreview("kept prompt", "kept reply", 1), readTranscriptPreview(file))
    }

    @Test
    fun `handles assistant string content, multi-block text arrays, user arrays, and command-message prompts`() {
        val file = dir.resolve("formats.jsonl")
        file.writeText(
            listOf(
                userText("<command-message>grill-me</command-message>\n<command-name>/grill-me</command-name>\n<command-args>the diff</command-args>"),
                assistantLine("\"  plain string reply  \""),
                userLine("""[{"type":"image","source":{}},{"type":"text","text":"second prompt"}]"""),
                assistantLine("""[{"type":"thinking","thinking":"x"},${textBlock("line one")},${toolUseBlock()},${textBlock("line two")}]"""),
            ).joinToString("\n") + "\n",
        )

        assertEquals(
            TranscriptPreview("second prompt", "line one\nline two", 2),
            readTranscriptPreview(file),
        )

        val commandOnly = dir.resolve("command-only.jsonl")
        commandOnly.writeText(
            listOf(
                userText("<command-message>review</command-message>\n<command-name>/review</command-name>\n<command-args>PR #42</command-args>"),
                userLine("""[{"type":"text","text":"Base directory for this skill"}]""", meta = true),
                assistantLine("\"  reviewed  \""),
            ).joinToString("\n") + "\n",
        )

        assertEquals(
            TranscriptPreview("/review PR #42", "reviewed", 1),
            readTranscriptPreview(commandOnly),
        )
    }

    @Test
    fun `large transcript reads only tail when both prompt and reply are in tail and handles UTF-8 cut at 256 KB boundary`() {
        val tailBytes = DEFAULT_TAIL_BYTES.toInt()
        val tailPrompt = userText("tail prompt 🚀") + "\n"
        val tailReply = assistantLine("[${textBlock("tail reply € こんにちは")}]") + "\n"
        val tailMessages = tailPrompt + tailReply
        val tailMessagesLen = tailMessages.toByteArray(Charsets.UTF_8).size

        val fillerLine = toolResultUserLine("x".repeat(4000)) + "\n"
        val fillerLineLen = fillerLine.toByteArray(Charsets.UTF_8).size
        val countInTail = (tailBytes - tailMessagesLen - 400) / fillerLineLen
        val tailPadding = fillerLine.repeat(countInTail)
        val tailTotalLen = tailMessagesLen + tailPadding.toByteArray(Charsets.UTF_8).size
        val remainingToBoundary = tailBytes - tailTotalLen
        assertTrue(remainingToBoundary in 400..(fillerLineLen + 400))

        // Build a boundary line > remainingToBoundary whose byte at (size - tailBytes) is a UTF-8 continuation byte.
        val boundaryLine = (0..3).firstNotNullOf { pad ->
            val candidate = assistantLine("[${textBlock("boundary-" + "🚀".repeat(1200) + "a".repeat(pad))}]") + "\n"
            val bytes = candidate.toByteArray(Charsets.UTF_8)
            val cut = bytes.size - remainingToBoundary
            candidate.takeIf { cut in 1 until bytes.size && (bytes[cut].toInt() and 0xC0) == 0x80 }
        }

        val earlier = userText("earlier prompt outside tail") + "\n" +
            assistantLine("[${textBlock("earlier reply outside tail")}]") + "\n" +
            fillerLine.repeat(10)

        val file = dir.resolve("large-tail.jsonl")
        file.writeBytes((earlier + boundaryLine + tailPadding + tailMessages).toByteArray(Charsets.UTF_8))
        assertTrue(file.fileSize() > tailBytes)

        // promptCount == 1 confirms the earlier chunk before the 256 KB boundary was not scanned.
        assertEquals(
            TranscriptPreview("tail prompt 🚀", "tail reply € こんにちは", 1),
            readTranscriptPreview(file),
        )
    }

    @Test
    fun `large transcript with only tool turns in tail falls back to earlier chunk and recovers split UTF-8 reply`() {
        val tailBytes = DEFAULT_TAIL_BYTES.toInt()
        val toolTurn = assistantLine("[${toolUseBlock(payload = "w".repeat(3500))}]") + "\n" +
            toolResultUserLine("r".repeat(3500)) + "\n"

        // Case 1: entire > 256 KB tail is pure tool turns.
        val pureToolTail = toolTurn.repeat(40)
        assertTrue(pureToolTail.toByteArray(Charsets.UTF_8).size > tailBytes)
        val replyText = "reply before tool tail: zażółć € 🚀 こんにちは"
        val promptText = "question before tool loop 🚀"
        val pureToolFile = dir.resolve("tool-tail-full.jsonl")
        pureToolFile.writeText(
            userText("oldest prompt") + "\n" +
                assistantLine("[${textBlock("oldest reply")}]") + "\n" +
                userText(promptText) + "\n" +
                assistantLine("[${textBlock(replyText)}]") + "\n" +
                pureToolTail,
        )
        assertTrue(pureToolFile.fileSize() > tailBytes)
        assertEquals(
            TranscriptPreview(promptText, replyText, 2),
            readTranscriptPreview(pureToolFile),
        )

        // Case 2: the target assistant reply itself crosses the 256 KB boundary inside a UTF-8 sequence.
        val toolTurnLen = toolTurn.toByteArray(Charsets.UTF_8).size
        val nearBoundaryTail = toolTurn.repeat((tailBytes - 400) / toolTurnLen)
        val remainingToBoundary = tailBytes - nearBoundaryTail.toByteArray(Charsets.UTF_8).size
        assertTrue(remainingToBoundary in 400..(toolTurnLen + 400))

        val (splitReplyText, splitReplyLine) = (0..3).firstNotNullOf { pad ->
            val text = "split reply: " + "🚀".repeat(2200) + "a".repeat(pad)
            val line = assistantLine("[${textBlock(text)}]") + "\n"
            val bytes = line.toByteArray(Charsets.UTF_8)
            val cut = bytes.size - remainingToBoundary
            (text to line).takeIf { cut in 1 until bytes.size && (bytes[cut].toInt() and 0xC0) == 0x80 }
        }

        val splitFile = dir.resolve("tool-tail-split-reply.jsonl")
        splitFile.writeBytes(
            (userText("prompt before split reply") + "\n" + splitReplyLine + nearBoundaryTail).toByteArray(Charsets.UTF_8),
        )
        assertEquals(
            TranscriptPreview("prompt before split reply", splitReplyText, 1),
            readTranscriptPreview(splitFile),
        )
    }

    @Test
    fun `earlier chunk fallback keeps newer prompt found in tail while retrieving missing reply`() {
        val tailOnlyPrompt = "latest prompt in tail"
        val earlierReply = "latest reply from earlier chunk"
        val toolFiller = (assistantLine("[${toolUseBlock(payload = "x".repeat(3000))}]") + "\n" +
            toolResultUserLine("y".repeat(3000)) + "\n").repeat(50)

        val file = dir.resolve("split-across-chunks.jsonl")
        file.writeText(
            userText("older prompt") + "\n" +
                assistantLine("[${textBlock(earlierReply)}]") + "\n" +
                toolFiller +
                userText(tailOnlyPrompt) + "\n" +
                assistantLine("[${toolUseBlock()}]") + "\n",
        )
        assertTrue(file.fileSize() > DEFAULT_TAIL_BYTES)

        assertEquals(
            TranscriptPreview(tailOnlyPrompt, earlierReply, 2),
            readTranscriptPreview(file),
        )

        // Also exercise multiple maxChunkBytes steps backward when tailBytes and maxChunkBytes are smaller than the tool gap.
        assertEquals(
            TranscriptPreview(tailOnlyPrompt, earlierReply, 2),
            readTranscriptPreview(file, tailBytes = 1024, maxChunkBytes = 4096),
        )
    }

    @Test
    fun `expands chunk window when a single line exceeds tailBytes and maxChunkBytes`() {
        val giantToolResult = toolResultUserLine("z".repeat(6000)) + "\n"
        val file = dir.resolve("giant-line.jsonl")
        file.writeText(
            userText("prompt before giant line") + "\n" +
                assistantLine("[${textBlock("reply before giant line")}]") + "\n" +
                giantToolResult +
                assistantLine("[${toolUseBlock()}]") + "\n",
        )

        assertEquals(
            TranscriptPreview("prompt before giant line", "reply before giant line", 1),
            readTranscriptPreview(file, tailBytes = 512, maxChunkBytes = 512),
        )

        // Single line whose trailing '\n' is the only newline in the tail window must also expand cleanly without looping.
        val singleGiantPrompt = userText("single " + "q".repeat(2000)) + "\n"
        val singleFile = dir.resolve("single-giant.jsonl").apply { writeText(singleGiantPrompt) }
        val singleBytes = singleGiantPrompt.toByteArray(Charsets.UTF_8).size.toLong()
        assertEquals(
            TranscriptPreview("single " + "q".repeat(2000), null, 1),
            readTranscriptPreview(singleFile, tailBytes = singleBytes - 1, maxChunkBytes = 256),
        )
    }

    @Test
    fun `tolerates incomplete partial line at EOF while failing on malformed terminated lines`() {
        val smallPartial = dir.resolve("partial-small.jsonl")
        smallPartial.writeText(
            userText("hello") + "\n" +
                assistantLine("\"world\"") + "\n" +
                """{"type":"user","message":{"role":"user","content":"unterminated""",
        )
        assertEquals(TranscriptPreview("hello", "world", 1), readTranscriptPreview(smallPartial))

        val validWithoutNewline = dir.resolve("valid-no-nl.jsonl")
        validWithoutNewline.writeText(
            userText("first") + "\n" +
                assistantLine("\"done\""),
        )
        assertEquals(TranscriptPreview("first", "done", 1), readTranscriptPreview(validWithoutNewline))

        val largePartial = dir.resolve("partial-large.jsonl")
        largePartial.writeText(
            (toolResultUserLine("k".repeat(3000)) + "\n").repeat(100) +
                userText("tail hello") + "\n" +
                assistantLine("\"tail world\"") + "\n" +
                """{"type":"assistant","message":{"content":[""",
        )
        assertTrue(largePartial.fileSize() > DEFAULT_TAIL_BYTES)
        assertEquals(TranscriptPreview("tail hello", "tail world", 1), readTranscriptPreview(largePartial))

        val brokenComplete = dir.resolve("broken-complete.jsonl")
        brokenComplete.writeText(
            userText("hello") + "\n" +
                """{"type":"broken""" + "\n" +
                assistantLine("\"world\"") + "\n",
        )
        assertFailsWith<JsonParseException> { readTranscriptPreview(brokenComplete) }
    }

    @Test
    fun `truncatePreview preserves short strings and adds ellipsis cleanly at maxChars`() {
        assertEquals("", truncatePreview("", 10))
        assertEquals("hello", truncatePreview("hello", 10))
        assertEquals("hello", truncatePreview("hello", 5))
        assertEquals("hell…", truncatePreview("hello!", 5))
        assertEquals("abc…", truncatePreview("abcdef", 4))
        assertEquals("…", truncatePreview("abcdef", 1))
        assertEquals("", truncatePreview("abcdef", 0))
    }

    @Test
    fun `readTranscriptPreview throws InterruptedException when current thread is interrupted`() {
        val file = dir.resolve("interrupt.jsonl").apply { writeText(userText("hi") + "\n") }
        try {
            Thread.currentThread().interrupt()
            assertFailsWith<InterruptedException> { readTranscriptPreview(file) }
        } finally {
            Thread.interrupted()
        }
    }
}
