package dev.myair.sessionpage

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.myair.sessionview.Hunk
import dev.myair.sessionview.NoticeItem
import dev.myair.sessionview.NoticeLevel
import dev.myair.sessionview.Patch
import dev.myair.sessionview.Prompt
import dev.myair.sessionview.TextItem
import dev.myair.sessionview.ThreadChange
import dev.myair.sessionview.ToolItem
import dev.myair.sessionview.ToolState
import dev.myair.sessionview.Turn
import dev.myair.sessionview.TurnState
import dev.myair.sessionview.pageMessage
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

/** The plugin's side of `session-web/src/protocol.json`, which the page's `protocol.test.ts` checks too. */
class SessionPageProtocolTest {
    private val contract = JsonParser.parseString(File("session-web/src/protocol.json").readText()).asJsonObject
    private fun JsonObject.names(key: String) = getAsJsonArray(key).map { it.asString }.toSet()
    private fun table(key: String) = contract.getAsJsonObject(key)

    private val requests = mapOf(
        "ready" to """{"type":"ready"}""" to PageRequest.Ready,
        "openUrl" to """{"type":"openUrl","url":"https://x.dev"}""" to PageRequest.OpenUrl("https://x.dev"),
        "openFile" to """{"type":"openFile","path":"a.kt","line":3}""" to PageRequest.OpenFile("a.kt", 3),
        "openDiff" to """{"type":"openDiff","turn":"t","item":"i"}""" to PageRequest.OpenDiff("t", "i"),
        "copy" to """{"type":"copy","text":"x"}""" to PageRequest.Copy("x"),
        "enlarged" to """{"type":"enlarged","open":true}""" to PageRequest.Enlarged(true),
        "interrupt" to """{"type":"interrupt"}""" to PageRequest.Interrupt,
        "scriptError" to """{"type":"scriptError","message":"m"}""" to PageRequest.ScriptError("m"),
    )

    @Test
    fun `the plugin reads every message the page posts, with the fields of the contract`() {
        val posted = table("toPlugin")
        assertEquals(posted.keySet(), requests.keys.map { it.first }.toSet())
        for ((sample, read) in requests) {
            assertEquals(posted.names(sample.first) + "type", JsonParser.parseString(sample.second).asJsonObject.keySet())
            assertEquals(read, PageRequest.parse(sample.second))
        }
        assertEquals(PageRequest.OpenFile("a.kt", null), PageRequest.parse("""{"type":"openFile","path":"a.kt","line":null}"""))
    }

    @Test
    fun `an unknown message, a missing field and one too many are refused`() {
        for (bad in listOf("""{"type":"run","command":"x"}""", """{"type":"openUrl"}""", """{"type":"copy","text":3}""", """{"type":"copy","text":"x","more":1}""", """{"type":"openFile","path":"a"}"""))
            assertThrows<IllegalArgumentException>(bad) { PageRequest.parse(bad) }
    }

    @Test
    fun `everything the plugin sends has the names of the contract`() {
        val time = Instant.parse("2026-12-24T10:00:00Z")
        val turn = Turn(
            "t", Prompt("p", 1, time), TurnState.WORKING, time, null,
            listOf(
                TextItem("a", "m", true), NoticeItem("n", NoticeLevel.INFO, "x"),
                ToolItem("e", "Edit", "s", ToolState.DONE, JsonObject(), patch = Patch("a.kt", listOf(Hunk(1, 1, listOf("+a"))))),
            ),
        )
        val sent = listOf(
            pageMessage(ThreadChange.Reset(listOf(turn)), true, 14), pageMessage(ThreadChange.TurnChanged(turn), true, 14),
            pageMessage(ThreadChange.Delta("t", "a", "x"), true, 14), themeMessage(true, 14), closeEnlargedMessage(),
        ).associateBy { it["type"].asString }
        val expected = table("toPage")
        assertEquals(expected.keySet(), sent.keys)
        for ((type, message) in sent) assertEquals(expected.names(type) + "type", message.keySet(), type)

        val written = sent.getValue("turn").getAsJsonObject("turn")
        assertEquals(contract.names("turn"), written.keySet())
        assertEquals(contract.names("prompt"), written.getAsJsonObject("prompt").keySet())
        val items = written.getAsJsonArray("items").map { it.asJsonObject }.associateBy { it["kind"].asString }
        assertEquals(table("items").keySet(), items.keys)
        for ((kind, item) in items) assertEquals(table("items").names(kind) + "kind", item.keySet(), kind)
        val patch = items.getValue("tool").getAsJsonObject("patch")
        assertEquals(contract.names("patch"), patch.keySet())
        assertEquals(contract.names("hunk"), patch.getAsJsonArray("hunks")[0].asJsonObject.keySet())
        assertEquals(contract.names("turnStates"), TurnState.entries.map { it.wire }.toSet())
        assertEquals(contract.names("toolStates"), ToolState.entries.map { it.wire }.toSet())
        assertEquals(contract.names("noticeLevels"), NoticeLevel.entries.map { it.wire }.toSet())
    }

    @Test
    fun `the plugin calls exactly the page's functions, a message as one literal`() {
        val message = JsonObject().apply { addProperty("text", "a\"b\\c\n\u2028</script>") }
        val script = applyScript(listOf(message, message))
        assertEquals(contract.names("pageCalls"), Regex("""window\.mySession\.(\w+)\(""").findAll(script).map { it.groupValues[1] }.toSet())
        val lines = script.lines()
        assertEquals(2, lines.size)
        val literal = lines.first().removePrefix("window.mySession.apply(").removeSuffix(");")
        assertEquals(message, JsonParser.parseString(JsonParser.parseString(literal).asString))
    }
}
