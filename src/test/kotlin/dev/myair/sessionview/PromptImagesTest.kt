package dev.myair.sessionview

import com.google.gson.JsonParser
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Path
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
}
