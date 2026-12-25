package dev.myair.sessionview

import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.assertEquals

class PromptTest {
    private fun paste(text: String, id: String = "1a2b") = "<pasted_content id=\"$id\">\n$text\n</pasted_content id=\"$id\">"

    /** The text, and what of it was pasted. */
    private fun read(marked: String) = Prompt.of(marked, emptyList(), Instant.EPOCH).let { p -> p.text to p.pastes.map { p.text.substring(it.from, it.to) } }

    @Test fun `a paste is known without its marks, with the words around it`() =
        assertEquals("look:\n\na\n\n  b\nand fix" to listOf("a\n\n  b"), read("look:\n\n${paste("a\n\n  b")}\nand fix"))

    @Test fun `several pastes keep their order`() =
        assertEquals("x\ny\nz" to listOf("x", "z"), read("${paste("x", "0001")}\ny\n${paste("z", "0002")}"))

    @Test fun `a long paste is whole`() {
        val log = (1..5000).joinToString("\n") { "line $it <b>&amp;" }
        assertEquals(log to listOf(log), read(paste(log)))
    }

    @Test fun `words that only look like the marks stay`() {
        for (text in listOf("what is <pasted_content id=\"1a2b\">?", "<pasted_content id=\"1\">\na\n</pasted_content id=\"2\">", "<pasted_content>\na\n</pasted_content>", "</pasted_content id=\"1a2b\">", "<\\pasted_content id=\"1\">a<\\/pasted_content>"))
            assertEquals(text to emptyList(), read(text))
        assertEquals("the tag <pasted_content id=\"7\"> and\n\na" to listOf("a"), read("the tag <pasted_content id=\"7\"> and\n\n${paste("a")}"))
    }

    @Test fun `marks within a paste are its text`() {
        val quoted = "<pasted_content id=\"9999\">\nq\n</pasted_content id=\"9999\">"
        assertEquals(quoted to listOf(quoted), read(paste(quoted)))
    }
}
