package dev.myair.canvas

import com.intellij.mcpserver.annotations.McpTool
import dev.myair.mcp.CanvasMcpToolset
import dev.myair.store.Canvas
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CanvasPromptsTest {
    private val tools = CanvasMcpToolset::class.java.declaredMethods.filter { it.isAnnotationPresent(McpTool::class.java) }.map { it.name }.toSet()
    private val prompt = canvasManagerPrompt("f1", Canvas(null, 1, emptyList()))

    @Test
    fun `the manager prompt names every canvas tool and the folder, and holds the compact default OpenUI prompt`() {
        assertEquals(setOf("my_air_canvas_show", "my_air_canvas_patch", "my_air_canvas_get", "my_air_canvas_apply", "my_air_canvas_language"), tools)
        tools.forEach { assertContains(prompt, it) }
        assertContains(prompt, "folder 'f1'")
        assertContains(prompt, "[canvas <folder> · <frame>]")
        assertTrue(openUiPrompt.length > 30_000)
        val defaultRef = openUiDefaultReference()
        assertTrue(prompt.endsWith(defaultRef))
        assertTrue(defaultRef.length < openUiPrompt.length)
        assertContains(defaultRef, "SequenceDiagram")
        assertFalse("\nSequenceDiagram(" in defaultRef)
        // trimMargin took every margin off My Air's part.
        assertFalse(prompt.removeSuffix(defaultRef).lines().any { it.startsWith("|") })
    }

    @Test
    fun `the language tool gives the rules and the OpenUI prompt`() {
        val language = canvasLanguage()
        assertTrue(language.startsWith(canvasRules()))
        assertTrue(language.endsWith(openUiPrompt))
        tools.forEach { assertContains(canvasRules(), it) }
        assertContains(CANVAS_MANAGER_FIRST_MESSAGE, "my_air_canvas_get")
    }

    @Test
    fun `the language for named components holds the rules, Layout and their groups, no examples, and names the other components`() {
        val language = canvasLanguage(setOf("Table", "Board"))
        assertTrue(language.startsWith(canvasRules()))
        listOf("\nStack(", "\nTable(", "\nCol(", "\nBoard(", "\nEdge(", "## Syntax Rules", "## Action").forEach { assertContains(language, it) }
        assertFalse("\nBarChart(" in language || "## Examples" in language)
        assertContains(language, "- Charts (2D): ")
        assertContains(language, "BarChart")
        assertTrue(language.length < canvasLanguage().length * 2 / 3, "${language.length} of ${canvasLanguage().length}")
    }

    @Test
    fun `every component of the reference is described or named among the others, whichever are asked for`() {
        val other = openUiReference(setOf("Stack")).substringAfter("## Other components")
        val signatures = Regex("""^([A-Z]\w*)\(""", RegexOption.MULTILINE).findAll(openUiPrompt.substringBefore("## Action")).map { it.groupValues[1] }.toSet()
        assertTrue(signatures.size > 40)
        signatures.forEach { assertTrue("\n$it(" in openUiReference(setOf("Stack")) || Regex("""\b$it\b""").containsMatchIn(other), it) }
    }

    @Test
    fun `an unknown component fails naming it and the components there are`() {
        val e = assertFailsWith<IllegalArgumentException> { canvasLanguage(setOf("Table", "Chart3D")) }
        assertContains(e.message!!, "Chart3D")
        assertContains(e.message!!, "BarChart")
        assertFalse("Table," in e.message!!.substringBefore(";"))
    }

    @Test
    fun `the language for named diagram components loads their full signatures on demand`() {
        val language = canvasLanguage(setOf("SequenceDiagram", "FlowTour"))
        assertContains(language, "\nSequenceDiagram(")
        assertContains(language, "\nCallStackDiff(")
        assertContains(language, "\nDatabaseLens(")
        assertContains(language, "\nFlowTour(")
        assertFalse("## Examples" in language)
    }

    @Test
    fun `a session handed a canvas gets the manager's brief without the OpenUI reference`() {
        val message = canvasHandoverMessage("f1", "Canvas: x", Canvas(null, 1, emptyList()))
        assertEquals(prompt.removeSuffix(openUiDefaultReference()).removeSuffix("\n\n# OpenUI Lang reference\n\n"), message.substringAfter("\n\n").substringBeforeLast("\n\n"))
        listOf("\"Canvas: x\"", "folder 'f1'", "[canvas <folder> · <frame>]", "Say each thing once", "my_air_canvas_language").forEach { assertContains(message, it) }
        assertFalse(openUiPrompt.lines().first() in message)
    }

    @Test
    fun `the manager and every session reading the language are told to say each thing once, also when no tab shows the frame`() {
        listOf(prompt, canvasLanguage()).forEach {
            assertContains(it, "Say each thing once: in the terminal or on the canvas, never both.")
            assertContains(it, "When validated is false")
            assertContains(it, "the frame waits on the canvas")
        }
        assertContains(prompt, "each piece of content goes to one of them, not both")
    }
}
