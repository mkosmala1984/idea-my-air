package dev.myair.sessionview

import com.google.gson.JsonParser
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.time.Instant
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PromptImagesTest {
    @TempDir lateinit var dir: Path

    private fun png(width: Int) = ByteArrayOutputStream().also { ImageIO.write(BufferedImage(width, 2, BufferedImage.TYPE_INT_RGB), "png", it) }.toByteArray()

    private fun image(data: String) = """{"type":"image","source":{"type":"base64","media_type":"image/png","data":"$data"}}"""
    private fun image(bytes: ByteArray) = image(Base64.getEncoder().encodeToString(bytes))
    private fun text(text: String) = """{"type":"text","text":"$text"}"""

    private fun line(uuid: String, content: List<String>, more: String = """"promptSource":"typed"""") =
        """{"type":"user","uuid":"$uuid","timestamp":"2026-12-24T10:00:00Z",$more,"message":{"role":"user","content":$content}}"""

    private fun transcript(vararg lines: String) = dir.resolve("t.jsonl").apply { writeText(lines.joinToString("\n", postfix = "\n")) }

    private fun prompts(file: Path) = SessionThread({ text, e -> throw AssertionError(text, e) }).load(file).turns.map { checkNotNull(it.prompt) }

    private fun numbers(vararg lines: String) = prompts(transcript(*lines)).map { imageNumbers(it.images) }

    @Test fun `a mark belongs to the image claude numbered so, in whatever order the marks stand`() {
        val file = transcript(line("u", listOf(text("this [Image #4] not [Image #3]"), image(png(3)), image(png(4))), """"promptSource":"typed","imagePasteIds":[3,4]"""))
        val prompt = prompts(file).single()
        assertEquals(listOf<Int?>(3, 4), imageNumbers(prompt.images))
        for (image in prompt.images) assertContentEquals(png(image.number!!), readImage(listOf(file), image).bytes)
    }

    @Test fun `no number is given where claude's do not say which image is whose`() {
        val two = listOf(text("[Image #1]"), image(png(1)), image(png(2)))
        assertEquals(listOf(listOf<Int?>(null, null)), numbers(line("a", two)), "claude gave none")
        assertEquals(listOf(listOf<Int?>(null, null)), numbers(line("b", two, """"promptSource":"typed","imagePasteIds":[1]""")), "fewer than images")
        assertEquals(listOf(listOf<Int?>(null, null)), numbers(line("c", two, """"promptSource":"sdk","imagePasteIds":[1,2]""")), "a mark typed by hand in the view's field")
        val one = PromptImage("a", 0, 1, 1)
        assertEquals(listOf(null, null, 2), imageNumbers(listOf(one, one.copy(message = "b"), one.copy(message = "c", number = 2))), "messages joined that both have a first image")
    }

    @Test fun `the line that tells the model where the images lie is not shown`() {
        val source = line("s", listOf(text("[Image: source: C:/x/1.png]")), """"isMeta":true""")
        assertEquals(listOf("see [Image #1]"), prompts(transcript(line("u", listOf(text("see [Image #1]"), image(png(1))), """"promptSource":"typed","imagePasteIds":[1]"""), source)).map { it.text })
    }

    @Test fun `the images of a message read while claude worked are found by the message's own id`() {
        val attachment = """{"type":"attachment","uuid":"line","timestamp":"2026-12-24T10:00:00Z","attachment":{"type":"queued_command","commandMode":"prompt","source_uuid":"sent",
            "imagePasteIds":[7],"prompt":[${text("[Image #7]")},${image(png(7))}]}}""".replace("\n", "")
        val file = transcript(attachment)
        val image = prompts(file).single().images.single()
        assertEquals("sent" to 7, image.message to image.number)
        assertContentEquals(png(7), readImage(listOf(file), image).bytes)
    }

    @Test fun `an image that is gone, damaged, none or too large says so`() {
        fun refusal(content: List<String>, image: PromptImage = PromptImage("u", 0, 1, null)) = assertThrows<NoImage> { readImage(listOf(transcript(line("u", content))), image) }.message!!
        val whole = listOf(image(png(1)))
        assertTrue("no longer" in refusal(whole, PromptImage("other", 0, 1, null)))
        assertTrue("no longer" in refusal(whole + whole), "two messages in one line")
        assertTrue("no longer" in assertThrows<NoImage> { readImage(emptyList(), PromptImage("u", 0, 1, null)) }.message!!)
        assertTrue("damaged" in refusal(listOf(image("%%%"))))
        assertTrue("damaged" in refusal(listOf(image(png(1).copyOf(12)))))
        assertTrue("type" in refusal(listOf(image("<svg onload='x'/>".toByteArray()))))
        assertTrue("too large" in refusal(listOf(image(ByteArray(10_000_001)))))
        assertTrue("too large" in refusal(listOf(image(png(10_001)))))
        assertEquals("png", readImage(listOf(transcript("{broken u \"image\"", line("u", whole))), PromptImage("u", 0, 1, null)).extension)
    }

    @Test fun `a thread holds which image, live and from the transcript the same`() {
        fun images(turns: List<Turn>) = turns.flatMap { it.prompt!!.images }
        val recording = Recording("image")
        val live = SessionThread({ text, e -> throw AssertionError(text, e) }).also { recording.play(it) }.turns
        assertEquals(2, images(live).size)
        for (image in images(live)) assertEquals("png", readImage(listOf(recording.transcript), image).extension)
        val written = turnJson(live.first(), Path.of("C:/work"))
        assertEquals(JsonParser.parseString("[null]"), written.getAsJsonObject("prompt")["images"])
        assertTrue(live.none { "base64" in turnJson(it, Path.of("C:/work")).toString() })
    }

    private fun call(id: String, name: String = "Read") = """{"type":"assistant","uuid":"call-$id","timestamp":"2026-12-24T10:00:01Z","message":{"id":"m-$id","role":"assistant","content":[{"type":"tool_use","id":"$id","name":"$name","input":{}}]}}"""
    private fun result(content: List<String>, id: String = "x") = """{"type":"tool_result","tool_use_id":"$id","content":$content}"""
    private fun results(vararg results: String) = line("results", results.toList(), """"isMeta":false""")

    /** The one tool of a turn whose result has the blocks [content], and the transcript it is in. */
    private fun tool(vararg content: String): Pair<ToolItem, Path> {
        val file = transcript(line("u", listOf(text("Go"))), call("x"), results(result(content.toList())))
        return tools(SessionThread({ text, e -> throw AssertionError(text, e) }).load(file).turns).single() to file
    }

    private fun tools(turns: List<Turn>) = turns.flatMap { it.items }.filterIsInstance<ToolItem>()

    /** The widths of the images of [tool], in their order. */
    private fun widths(tool: ToolItem, vararg files: Path) = tool.images.indices.map { ImageIO.read(readImage(files.toList(), ToolImage(tool.id, it, tool.images.size)).bytes.inputStream()).width }

    @Test fun `the images of a tool's result stand where they were among its text, and each opens its own`() {
        val (tool, file) = tool(text("Not [image]"), image(png(3)), text("then"), image(png(4)))
        assertEquals("Not [image]\n[image]\nthen\n[image]", tool.result)
        assertEquals(listOf<Int?>(12, 25), tool.images)
        assertEquals(listOf(3, 4), widths(tool, file))
        val written = turnJson(Turn("t", null, TurnState.DONE, Instant.EPOCH, null, listOf(tool)), file.parent).toString()
        assertTrue(""""images":[12,25]""" in written && "base64" !in written, written)
    }

    @Test fun `text that only looks like an image is none`() {
        val (tool, _) = tool(text("[image] saved to C:/x/1.png"))
        assertEquals(emptyList(), tool.images)
    }

    @Test fun `the images of the Read tool and of an MCP server's are the same live and from the transcript`() {
        val recording = Recording("tool-images")
        val live = tools(SessionThread({ text, e -> throw AssertionError(text, e) }).also { recording.play(it) }.turns)
        val read = tools(SessionThread({ text, e -> throw AssertionError(text, e) }).load(recording.transcript).turns)
        assertEquals(read, live)
        assertEquals(listOf("Read" to listOf(32), "ToolSearch" to emptyList(), "mcp__shots__take_screenshots" to listOf(48, 64)), live.map { it.name to widths(it, recording.transcript) })
        assertEquals("Before [image]|[image]|SOURCE|After|[image]|SOURCE", live.last().result!!.replace(Regex("\\[Image: source: .*]"), "SOURCE").replace('\n', '|'))
    }

    @Test fun `results that share a line keep their images apart, in whichever copy of the transcript they are`() {
        val file = transcript(line("u", listOf(text("Go"))), call("x"), call("y"), results(result(listOf(image(png(3)))), result(listOf(image(png(4)), image(png(5))), "y")))
        val other = dir.resolve("other.jsonl").apply { writeText(line("u", listOf(text("Go"))) + "\n") }
        assertEquals(listOf(listOf(3), listOf(4, 5)), tools(SessionThread({ text, e -> throw AssertionError(text, e) }).load(file).turns).map { widths(it, other, file) })
    }

    @Test fun `an image behind the cut of a long result is counted and opens`() {
        for (length in listOf(MAX_RESULT_CHARS - 10, MAX_RESULT_CHARS - 4, MAX_RESULT_CHARS + 5)) {
            val (tool, file) = tool(image(png(3)), text("y".repeat(length - 8)), image(png(4)), text("end"))
            assertTrue(tool.truncated)
            val whole = length + 1 + RESULT_IMAGE.length <= MAX_RESULT_CHARS
            assertEquals(listOf(0, if (whole) length + 1 else null), tool.images, "$length")
            assertEquals(if (whole) 2 else 1, tool.result!!.count { it == '[' }, "no half of a mark: ${tool.result!!.takeLast(9)}")
            assertEquals(listOf(3, 4), widths(tool, file))
        }
    }

    @Test fun `an image of a result that cannot be shown says why`() {
        fun refusal(vararg blocks: String, image: ToolImage = ToolImage("x", 0, 1)): String = tool(*blocks).second.let { file -> assertThrows<NoImage> { readImage(listOf(file), image) }.message!! }
        assertTrue("no longer" in refusal(text("[Old tool result content cleared]")), "cleared since")
        assertTrue("no longer" in refusal(image(png(1)), image = ToolImage("other", 0, 1)), "never recorded")
        assertTrue("no longer" in refusal(image(png(1)), image(png(2))), "another result by now")
        assertTrue("no data" in refusal("""{"type":"image","source":{"type":"url","url":"https://x.dev/1.png"}}"""))
        assertTrue("type" in refusal("""{"type":"image","source":{"type":"base64","media_type":"image/svg+xml","data":"${Base64.getEncoder().encodeToString("<svg onload='x'/>".toByteArray())}"}}"""))
    }
}
