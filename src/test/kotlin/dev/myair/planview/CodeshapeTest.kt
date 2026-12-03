package dev.myair.planview

import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CodeshapeTest {
    private val colors = CodeshapeColors(
        guide = "#3a3d44",
        heading = "#a78bfa",
        conjunction = "#a78bfa",
        negation = "#f472b6",
        uncertainty = "#fbbf24",
        number = "#fb923c",
        quote = "#4ade80",
        comment = "#7a7e85",
        codeBg = "#2f3238",
        codeFg = "#5eead4",
    )

    @Test
    fun `sentences split onto separate lines without breaking abbreviations or filenames`() {
        val lines = shapeProse("Read structure.json e.g. from disk. Never mutate it in place.")
        assertEquals(2, lines.size)
        assertEquals(0, lines[0].indent)
        assertEquals("Read structure.json e.g. from disk.", lines[0].text)
        assertEquals(0, lines[1].indent)
        assertEquals("Never mutate it in place.", lines[1].text)
    }

    @Test
    fun `short prefixes and short colon labels stay on one line`() {
        assertEquals(listOf(CodeshapeBlock.Line(0, "D18. Przeniesione z F6.")), shapeProse("D18. Przeniesione z F6."))
        assertEquals(listOf(CodeshapeBlock.Line(0, "Dowód: IT, karta.")), shapeProse("Dowód: IT, karta."))
    }

    @Test
    fun `long comma-separated clauses indent the continuation`() {
        val lines = shapeProse("Every statement gets its own line, related ideas are indented together for scanning.")
        assertEquals(2, lines.size)
        assertEquals(CodeshapeBlock.Line(0, "Every statement gets its own line,"), lines[0])
        assertEquals(CodeshapeBlock.Line(1, "related ideas are indented together for scanning."), lines[1])
    }

    @Test
    fun `colon splits and indents continuation`() {
        val lines = shapeProse("Prose does the opposite: it packs 120 words into a single gray block.")
        assertEquals(2, lines.size)
        assertEquals(CodeshapeBlock.Line(0, "Prose does the opposite:"), lines[0])
        assertEquals(CodeshapeBlock.Line(1, "it packs 120 words into a single gray block."), lines[1])
    }

    @Test
    fun `long parenthetical becomes an indented comment line and keeps trailing punctuation`() {
        val lines = shapeProse("Shop MCP Roadmap https://claude.ai/artifact/123 (plan narzędzi scalony do niej 01.12).")
        assertEquals(2, lines.size)
        assertEquals(CodeshapeBlock.Line(0, "Shop MCP Roadmap https://claude.ai/artifact/123"), lines[0])
        assertEquals(CodeshapeBlock.Line(1, "(plan narzędzi scalony do niej 01.12).", isComment = true), lines[1])
    }

    @Test
    fun `clause-leading conjunctions split and indent in English and Polish`() {
        val en = shapeProse("Keep the file write strictly atomic because partial writes can corrupt the entire store.")
        assertEquals(2, en.size)
        assertEquals(0, en[0].indent)
        assertEquals(1, en[1].indent)
        assertTrue(en[1].text.startsWith("because "))

        val pl = shapeProse("Zapisuj plik konfiguracyjny atomowo, ponieważ częściowy zapis potrafi uszkodzić stan.")
        assertEquals(2, pl.size)
        assertEquals(0, pl[0].indent)
        assertEquals(1, pl[1].indent)
        assertTrue(pl[1].text.startsWith("ponieważ "))
    }

    @Test
    fun `fenced code blocks are kept verbatim without prose splitting`() {
        val blocks = formatCodeshape("Intro sentence.\n\n```kotlin\nval x = 1 // and not split\n```\n\nAfter.")
        val code = blocks.filterIsInstance<CodeshapeBlock.CodeBlock>().single()
        assertEquals("val x = 1 // and not split", code.code)
    }

    @Test
    fun `inline highlighting colours negations, conjunctions, uncertainty, numbers, quotes and code`() {
        val html = highlightInline(
            "Never pack 120 words \"because\" `TabStore` might fail, ale nie zawsze.",
            colors,
        )
        assertContains(html, "<span style=\"color:#f472b6\">Never</span>")
        assertContains(html, "<span style=\"color:#fb923c\">120</span>")
        assertContains(html, "<span style=\"color:#4ade80\">&quot;because&quot;</span>")
        assertContains(html, "<code style=\"background-color:#2f3238;color:#5eead4;padding:0 2px\">TabStore</code>")
        assertContains(html, "<span style=\"color:#fbbf24\">might</span>")
        assertContains(html, "<span style=\"color:#a78bfa\">ale</span>")
        assertContains(html, "<span style=\"color:#f472b6\">nie</span>")
        assertContains(html, "<span style=\"color:#f472b6\">zawsze</span>")
    }

    @Test
    fun `html renders editor monospace font without a line-number gutter and draws vertical indent guides`() {
        val html = codeshapeHtml("# Title\n\nProse does the opposite: it packs 120 words into a block.", colors)
        assertContains(html, "font-family:'JetBrains Mono',monospace")
        assertContains(html, "<span style=\"color:#a78bfa\">#</span> Title")
        assertContains(html, "border-left:1px solid #3a3d44")
        assertFalse("<table" in html)
    }

    @Test
    fun `special html characters inside prose and code are escaped`() {
        val html = codeshapeHtml("Check `a < b && c > d` when x < 5.", colors)
        assertContains(html, "a &lt; b &amp;&amp; c &gt; d")
        assertContains(html, "x &lt; <span style=\"color:#fb923c\">5</span>.")
    }

    @Test
    fun `jira keys are highlighted in prose and inside parenthetical comments`() {
        val html = codeshapeHtml("Shop MCP (epik ABC-1012, token ABC-2184) zamyka ABC-2140.", colors)
        assertContains(html, "<span style=\"background-color:#dbeafe;color:#1d4ed8;font-style:normal;font-weight:bold;padding:0 3px\">ABC-1012</span>")
        assertContains(html, "<span style=\"background-color:#dbeafe;color:#1d4ed8;font-style:normal;font-weight:bold;padding:0 3px\">ABC-2184</span>")
        assertContains(html, "<span style=\"background-color:#dbeafe;color:#1d4ed8;font-style:normal;font-weight:bold;padding:0 3px\">ABC-2140</span>")
    }

    @Test
    fun `repo branch names are highlighted in prose and comments but not inside urls or partial words`() {
        val ctx = CodeshapeContext(extractBranchNames(listOf("main", "origin/highway", "feat/mcp-public"), setOf("origin")))
        assertTrue("highway" in ctx.branches)
        assertTrue("origin/highway" in ctx.branches)
        assertTrue("feat/mcp-public" in ctx.branches)

        val html = codeshapeHtml(
            "Merge feat/mcp-public into highway. (QA i merge z highway) See https://example.com/highway/main and highwayman.",
            colors,
            ctx,
        )
        assertContains(html, "<span style=\"background-color:#d1fae5;color:#047857;font-style:normal;padding:0 3px\">feat/mcp-public</span>")
        assertContains(html, "<span style=\"background-color:#d1fae5;color:#047857;font-style:normal;padding:0 3px\">highway</span>.")
        assertContains(html, "https://example.com/highway/main")
        assertContains(html, "highwayman.")
        assertFalse("background-color:#d1fae5;color:#047857;font-style:normal;padding:0 3px\">main</span>" in html)
    }
}
