package dev.myair.sessionpage

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.myair.sessioninput.PromptStyle
import dev.myair.sessioninput.Rgb
import dev.myair.sessioninput.SessionAppearance
import dev.myair.sessioninput.SessionWidth
import dev.myair.sessioninput.ThemeColor
import dev.myair.sessionview.ChangedFile
import dev.myair.sessionview.FileChange
import dev.myair.sessionview.Hunk
import dev.myair.sessionview.NoticeItem
import dev.myair.sessionview.NoticeLevel
import dev.myair.sessionview.Paste
import dev.myair.sessionview.Patch
import dev.myair.sessionview.Prompt
import dev.myair.sessionview.PromptImage
import dev.myair.sessionview.TextItem
import dev.myair.sessionview.ThreadChange
import dev.myair.sessionview.ToolItem
import dev.myair.sessionview.ToolState
import dev.myair.sessionview.Turn
import dev.myair.sessionview.TurnState
import dev.myair.sessionview.pageMessage
import dev.myair.sessionview.turnJson
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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
        "openTurnDiff" to """{"type":"openTurnDiff","turn":"t","path":"E:\\a.kt"}""" to PageRequest.OpenTurnDiff("t", "E:\\a.kt"),
        "openImage" to """{"type":"openImage","turn":"t","item":"i","index":1}""" to PageRequest.OpenImage("t", "i", 1),
        "copy" to """{"type":"copy","text":"x"}""" to PageRequest.Copy("x"),
        "enlarged" to """{"type":"enlarged","open":true}""" to PageRequest.Enlarged(true),
        "finding" to """{"type":"finding","open":true}""" to PageRequest.Finding(true),
        "outlining" to """{"type":"outlining","open":false,"back":true}""" to PageRequest.Outlining(false, true),
        "jumped" to """{"type":"jumped"}""" to PageRequest.Jumped,
        "interrupt" to """{"type":"interrupt"}""" to PageRequest.Interrupt,
        "scriptError" to """{"type":"scriptError","message":"m"}""" to PageRequest.ScriptError("m"),
        "rewind" to """{"type":"rewind","turn":"t"}""" to PageRequest.Rewind("t"),
        "newSession" to """{"type":"newSession","turn":"t","x":3,"y":4.5}""" to PageRequest.NewSession("t", 3, 4),
        "promptMenu" to """{"type":"promptMenu","turn":"t","x":3,"y":4}""" to PageRequest.PromptMenu("t", 3, 4),
        "ended" to """{"type":"ended","message":"m"}""" to PageRequest.Ended("m"),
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
        assertEquals(PageRequest.OpenTurnDiff("t", null), PageRequest.parse("""{"type":"openTurnDiff","turn":"t","path":null}"""))
        assertEquals(PageRequest.OpenImage("t", null, 0), PageRequest.parse("""{"type":"openImage","turn":"t","item":null,"index":0}"""))
    }

    @Test
    fun `an unknown message, a missing field and one too many are refused`() {
        for (bad in listOf("""{"type":"run","command":"x"}""", """{"type":"openUrl"}""", """{"type":"copy","text":3}""", """{"type":"copy","text":"x","more":1}""", """{"type":"openFile","path":"a"}""", """{"type":"openTurnDiff","turn":"t"}""", """{"type":"openTurnDiff","turn":"t","path":1}""", """{"type":"finding","open":"yes"}""", """{"type":"outlining","open":true}""", """{"type":"openImage","turn":"t","item":null,"index":"1"}""", """{"type":"openImage","turn":"t","item":null,"index":0.5}""", """{"type":"openImage","turn":"t","index":0}""", """{"type":"openImage","turn":"t","item":2,"index":0}"""))
            assertThrows<IllegalArgumentException>(bad) { PageRequest.parse(bad) }
    }

    @Test
    fun `everything the plugin sends has the names of the contract`() {
        val time = Instant.parse("2026-12-24T10:00:00Z")
        val turn = Turn(
            "t", Prompt("p", listOf(PromptImage("t", 0, 1, 3)), time, listOf(Paste(0, 1))), TurnState.WORKING, time, null,
            listOf(
                TextItem("a", "m", true), NoticeItem("n", NoticeLevel.INFO, "x"),
                ToolItem("e", "Edit", "s", ToolState.DONE, JsonObject(), patch = Patch("a.kt", listOf(Hunk(1, 1, listOf("+a")))), changes = listOf(FileChange("E:\\p\\a.kt", FileChange.Kind.CREATE, null, "a"))),
            ),
        )
        val look = pageLook(SessionAppearance(), true, 14)
        val dir = Path.of("E:/p")
        val sent = listOf(
            pageMessage(ThreadChange.Reset(listOf(turn)), true, look, dir), pageMessage(ThreadChange.TurnChanged(turn), true, look, dir),
            pageMessage(ThreadChange.Delta("t", "a", "x"), true, look, dir), themeMessage(true, look), closeEnlargedMessage(), findMessage(FindStep.NEXT), outlineMessage(), pointsMessage(Points(null, "x", "t")),
        ).associateBy { it["type"].asString }
        val expected = table("toPage")
        assertEquals(expected.keySet(), sent.keys)
        for ((type, message) in sent) assertEquals(expected.names(type) + "type", message.keySet(), type)

        assertEquals(contract.names("look"), look.keySet())
        assertEquals(contract.names("promptStyles"), PromptStyle.entries.map { it.wire }.toSet())

        val written = sent.getValue("turn").getAsJsonObject("turn")
        assertEquals(contract.names("turn"), written.keySet())
        assertTrue(written["changes"].isJsonNull)
        val changes = turnJson(turn.copy(state = TurnState.DONE), dir).getAsJsonObject("changes")
        assertEquals(contract.names("changes"), changes.keySet())
        val file = changes.getAsJsonArray("files").single().asJsonObject
        assertEquals(contract.names("changedFile"), file.keySet())
        assertEquals("a.kt", file["shown"].asString)
        assertEquals(contract.names("fileStates"), ChangedFile.State.entries.map { it.wire }.toSet())
        assertEquals(contract.names("prompt"), written.getAsJsonObject("prompt").keySet())
        assertEquals(contract.names("paste"), written.getAsJsonObject("prompt").getAsJsonArray("pastes")[0].asJsonObject.keySet())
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
    fun `the look the page gets has the colours of its theme and the width in pixels, and is as before when nothing is set`() {
        val plain = """{"fontFamily":null,"fontSize":14,"textColor":null,"codeFamily":null,"codeColor":null,"promptStyle":"block","promptColor":null,"promptBold":false,"promptMarkdown":false,"width":812,"copySelection":true,"showWork":true}"""
        assertEquals(JsonParser.parseString(plain), pageLook(SessionAppearance(), true, 14))
        val looks = SessionAppearance(
            "Georgia", 16, ThemeColor(Rgb(0x112233), Rgb(0xDDEEFF)), PromptStyle.BUBBLE, ThemeColor(dark = Rgb(0x000102)), promptBold = true, promptMarkdown = true, width = SessionWidth.FULL,
            codeFamily = "Consolas", code = ThemeColor(Rgb(0x445566), Rgb(0xAABBCC)), copySelection = false, showWork = false,
        )
        val dark = """{"fontFamily":"Georgia","fontSize":16,"textColor":"#ddeeff","codeFamily":"Consolas","codeColor":"#aabbcc","promptStyle":"bubble","promptColor":"#000102","promptBold":true,"promptMarkdown":true,"width":null,"copySelection":false,"showWork":false}"""
        assertEquals(JsonParser.parseString(dark), pageLook(looks, true, 16))
        val light = pageLook(looks, false, 16)
        assertEquals("#112233", light["textColor"].asString)
        assertEquals("#445566", light["codeColor"].asString)
        assertTrue(light["promptColor"].isJsonNull)
    }

    @Test
    fun `an opened image is named after its mark or place and the time of its message`() {
        fun name(vararg numbers: Int?) = Prompt("p", numbers.mapIndexed { i, n -> PromptImage("t", i, numbers.size, n) }, Instant.parse("2026-12-24T18:57:03Z"))
            .let { imageName(it, it.images.lastIndex, "png", ZoneOffset.UTC) }
        assertEquals("Image, 24 Dec 18.57.png", name(null))
        assertEquals("Image 2 of 2, 24 Dec 18.57.png", name(null, null))
        assertEquals("Image #3, 24 Dec 18.57.png", name(3))
    }

    @Test
    fun `an opened image of a tool's result is named after its place in the turn and its file or tool`() {
        fun tool(id: String, name: String, file: String?, images: Int) =
            ToolItem(id, name, "", ToolState.DONE, JsonObject().apply { file?.let { addProperty("file_path", it) } }, images = List(images) { null })
        val time = Instant.parse("2026-12-24T18:57:03Z")
        val read = tool("a", "Read", "C:\\shots\\the panel.v2.png", 1)
        val shots = tool("b", "mcp__browser__take/shots", null, 2)
        val turn = Turn("t", null, TurnState.DONE, time, time, listOf(read, TextItem("x", "m", false), shots))
        assertEquals("Image 1, the panel.v2, 24 Dec 18.57.jpg", imageName(turn, read, 0, "jpg", ZoneOffset.UTC))
        assertEquals("Image 3, takeshots, 24 Dec 18.57.png", imageName(turn, shots, 1, "png", ZoneOffset.UTC))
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
