package dev.myair.editor

import com.google.gson.JsonParser
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class BriefReminderTest {
    @TempDir
    lateinit var dir: Path

    /** Runs the hook as claude does: the hook input as JSON on stdin, the context it adds on stdout. */
    private fun hook(transcript: Path): String {
        val process = ProcessBuilder(briefReminderCommand().split(' ')).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        process.outputStream.use { it.write("""{"session_id":"s","transcript_path":${com.google.gson.Gson().toJson(transcript.toString())},"hook_event_name":"UserPromptSubmit","prompt":"zażółć"}""".toByteArray()) }
        val out = process.inputStream.readAllBytes().decodeToString().trim()
        assertEquals(0, process.waitFor())
        return out
    }

    private val toolList = """{"type":"attachment","attachment":{"type":"deferred_tools_record","entries":[{"name":"mcp__idea__my_air_set_brief","description":"Desc"}]}}"""
    private val briefCall = """{"type":"assistant","message":{"role":"assistant","content":[{"type":"tool_use","id":"toolu_01Cef","name":"mcp__idea__my_air_set_brief","input":{"goal":"G"}}]}}"""

    @Test
    fun `a session without a transcript yet is reminded`() {
        assertEquals(BRIEF_REMINDER, hook(dir.resolve("none.jsonl")))
    }

    @Test
    fun `a transcript that only lists the tool is reminded`() {
        assertEquals(BRIEF_REMINDER, hook(dir.resolve("t.jsonl").apply { writeText("$toolList\n") }))
    }

    @Test
    fun `a transcript with a brief call is not reminded`() {
        assertEquals("", hook(dir.resolve("t.jsonl").apply { writeText("$toolList\n$briefCall\n") }))
    }

    @Test
    fun `writeSessionSettings returns null when neither briefs nor disabled MCP servers are set`() {
        assertNull(writeSessionSettings(dir, briefs = false, disabledMcpServers = emptyList()))
    }

    @Test
    fun `writeSessionSettings keeps brief-reminder filename when only briefs are enabled`() {
        val file = writeSessionSettings(dir, briefs = true, disabledMcpServers = emptyList())
        assertNotNull(file)
        assertEquals("brief-reminder.json", file!!.fileName.toString())
        val obj = JsonParser.parseString(file.readText()).asJsonObject
        assertTrue(obj.has("hooks"))
        assertFalse(obj.has("disabledMcpjsonServers"))
        assertFalse(obj.has("permissions"))
    }

    @Test
    fun `writeSessionSettings merges brief hook and disabled MCP servers into one deterministic hashed file`() {
        val file = writeSessionSettings(dir, briefs = true, disabledMcpServers = listOf("slack", "jira", "slack"))
        assertNotNull(file)
        assertTrue(file!!.fileName.toString().startsWith("session-"))
        assertTrue(file.exists())
        val again = writeSessionSettings(dir, briefs = true, disabledMcpServers = listOf("jira", "slack"))
        assertEquals(file, again)

        val obj = JsonParser.parseString(file.readText()).asJsonObject
        assertTrue(obj.has("hooks"))
        assertEquals(listOf("jira", "slack"), obj.getAsJsonArray("disabledMcpjsonServers").map { it.asString })
        assertEquals(
            listOf("mcp__jira__*", "mcp__slack__*"),
            obj.getAsJsonObject("permissions").getAsJsonArray("deny").map { it.asString },
        )
    }

    @Test
    fun `writeSessionSettings writes MCP-only settings when briefs are off`() {
        val file = writeSessionSettings(dir, briefs = false, disabledMcpServers = listOf("playwright"))
        assertNotNull(file)
        val obj = JsonParser.parseString(file!!.readText()).asJsonObject
        assertFalse(obj.has("hooks"))
        assertEquals(listOf("playwright"), obj.getAsJsonArray("disabledMcpjsonServers").map { it.asString })
        assertEquals(
            listOf("mcp__playwright__*"),
            obj.getAsJsonObject("permissions").getAsJsonArray("deny").map { it.asString },
        )
    }

    @Test
    fun `a script too long for a hook's command is refused, since claude would block every prompt with it`() {
        // Encoded, one character takes 8/3 of the command.
        assertTrue(powershellCommand("x".repeat(3_000)).length <= 8_191)
        assertThrows(IllegalStateException::class.java) { powershellCommand("x".repeat(3_100)) }
    }

    @Test
    fun `a session's hook runs beside the brief reminder on each of its events`() {
        val waiter = SessionHook(listOf("SessionStart", "UserPromptSubmit"), "wait", rewakes = true, timeoutSeconds = 9)
        val file = writeSessionSettings(dir, briefs = true, disabledMcpServers = emptyList(), hook = waiter)!!
        assertTrue(file.fileName.toString().startsWith("session-"))
        val hooks = JsonParser.parseString(file.readText()).asJsonObject.getAsJsonObject("hooks")
        val wait = """{"type":"command","command":"wait","asyncRewake":true,"timeout":9}"""
        assertEquals("""[{"hooks":[$wait]}]""", hooks["SessionStart"].toString())
        assertEquals(listOf(briefReminderCommand(), "wait"), hooks.getAsJsonArray("UserPromptSubmit").flatMap { it.asJsonObject.getAsJsonArray("hooks") }.map { it.asJsonObject["command"].asString })
        assertEquals("""{"crossSessionInbound":"accept"}""", sessionSettingsJson(briefs = false, disabledMcpServers = emptyList(), acceptsMessages = true))
    }
}
