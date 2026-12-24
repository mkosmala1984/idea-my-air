package dev.myair.sessionview

import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class ControlProtocolTest {
    private fun requests() = Recording("permissions").outputs().filter { it.string("type") == "control_request" }
        .map { ControlProtocol.permissionRequest(it.required("request_id"), it.obj("request")!!) }

    @Test fun `a permission request tells the tool, its input and the changes to allow with it`() {
        val write = requests().first()
        assertEquals("Write" to "notes.txt", write.tool to write.description)
        assertEquals("acceptEdits", write.suggestions.single().string("mode"))
        assertEquals(
            """{"behavior":"allow","updatedInput":{"a":1},"updatedPermissions":[{"type":"setMode","mode":"acceptEdits","destination":"session"}]}""",
            ControlProtocol.allow(json("a" to 1), write.suggestions).toString(),
        )
    }

    @Test fun `a question lists its options`() {
        val question = requests().first { it.tool == "AskUserQuestion" }.questions.single()
        assertEquals(listOf("Red", "Blue"), question.options.map { it.label })
        assertEquals(false, question.multiSelect)
    }

    @Test fun `initialize and init give commands, models and those of the terminal`() {
        val outputs = Recording("clear").outputs()
        val response = outputs.first { it.string("type") == "control_response" }.obj("response")!!.obj("response")!!
        val capabilities = ControlProtocol.capabilities(response)
        assertContains(capabilities.commands.map { it.name }, "compact")
        assertContains(capabilities.models.map { it.value }, "default")
        val opus = capabilities.models.first { it.value == "opus" }
        assertContains(opus.efforts, "high")
        assertContains(opus.resolved, "opus")
        val infos = outputs.filter { it.string("subtype") == "init" }.map(ControlProtocol::sessionInfo)
        assertContains(infos.first().terminalCommands, "doctor")
        assertEquals(2, infos.map { it.sessionId }.distinct().size, "clear starts another session")
    }

    @Test fun `a message without images is plain text, for slash commands`() {
        assertEquals("/clear", ControlProtocol.userMessage("u", "/clear", emptyList()).obj("message")!!.string("content"))
        val blocks = ControlProtocol.userMessage("u", "look", listOf(ImageAttachment("image/png", byteArrayOf(1, 2)))).obj("message")!!.objects("content")
        assertEquals(listOf("text", "image"), blocks.map { it.string("type") })
        assertEquals("AQI=", blocks[1].obj("source")!!.string("data"))
    }
}
