package dev.myair.editor

import dev.myair.planview.CodeshapeColors
import dev.myair.planview.MarkdownColors
import dev.myair.planview.codeshapeHtml
import dev.myair.planview.markdownHtml
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class SearchHighlightTest {
    private val bg = "#ffe866"
    private val fg = "#1e1f22"
    private val open = "<span style=\"background-color:$bg;color:$fg\">"

    @Test
    fun `findMatchRanges finds case-insensitive matches and merges overlapping or adjacent ones`() {
        assertEquals(emptyList(), findMatchRanges("", listOf("a")))
        assertEquals(emptyList(), findMatchRanges("hello", emptyList()))
        assertEquals(listOf(0..2, 7..9), findMatchRanges("Foo is fOO", listOf("foo")))
        assertEquals(listOf(1..4), findMatchRanges("#7741", listOf("77", "7741")))
        assertEquals(listOf(0..3), findMatchRanges("foobar", listOf("foo", "oob")))
        assertEquals(listOf(0..1), findMatchRanges("ab", listOf("a", "b")))
    }

    @Test
    fun `findMatchRanges treats regex metacharacters literally`() {
        assertEquals(listOf(4..10), findMatchRanges("use foo.bar not fooxbar", listOf("foo.bar")))
        assertEquals(listOf(0..4), findMatchRanges("a[0]+", listOf("a[0]+")))
    }

    @Test
    fun `highlightHtml highlights visible text without touching tags or attributes`() {
        val html = "<p class=\"span\"><span style=\"color:#b45309\">span and color</span></p>"
        val result = highlightHtml(html, listOf("span", "color"), bg, fg)
        assertEquals(
            "<p class=\"span\"><span style=\"color:#b45309\">${open}span</span> and ${open}color</span></span></p>",
            result,
        )
    }

    @Test
    fun `highlightHtml does not corrupt HTML entities and matches their decoded text`() {
        val untouched = highlightHtml("<p>a &amp; b &lt; c</p>", listOf("amp", "lt"), bg, fg)
        assertEquals("<p>a &amp; b &lt; c</p>", untouched)

        val matchedEntity = highlightHtml("<p>use &lt;div&gt; &amp; &quot;ok&quot;</p>", listOf("<div>", "&"), bg, fg)
        assertEquals(
            "<p>use $open&lt;div&gt;</span> $open&amp;</span> &quot;ok&quot;</p>",
            matchedEntity,
        )
    }

    @Test
    fun `highlightHtml matches across inline tags while respecting block boundaries`() {
        val codeshapeFragment = "#<span style=\"color:#b45309\">7741</span>"
        assertEquals(
            "$open#</span><span style=\"color:#b45309\">${open}7741</span></span>",
            highlightHtml(codeshapeFragment, listOf("#7741"), bg, fg),
        )

        val acrossCells = "<tr><td>77</td><td>41</td></tr>"
        assertEquals(acrossCells, highlightHtml(acrossCells, listOf("7741"), bg, fg))
    }

    @Test
    fun `highlightHtml skips comments, style and script blocks`() {
        val html = "<!-- 7741 --><style>.c7741{}</style><p>7741</p>"
        assertEquals(
            "<!-- 7741 --><style>.c7741{}</style><p>${open}7741</span></p>",
            highlightHtml(html, listOf("7741"), bg, fg),
        )
    }

    @Test
    fun `highlightHtml works on rendered Markdown and Codeshape output`() {
        val mdColors = MarkdownColors(code = "#e6e8ec", rule = "#cccccc", quote = "#777777")
        val md = markdownHtml("PR **#7741** updates `foo7741`.\n\n```\n7741\n```", mdColors)
        val highlightedMd = highlightHtml(md, listOf("7741"), bg, fg)
        assertContains(highlightedMd, "<strong>#${open}7741</span></strong>")
        assertContains(highlightedMd, ">foo${open}7741</span></code>")
        assertContains(highlightedMd, "${open}7741</span>")

        val csColors = CodeshapeColors(
            guide = "#d8dce4", heading = "#6d28d9", conjunction = "#7c3aed", negation = "#be185d",
            uncertainty = "#b45309", number = "#b45309", quote = "#15803d", comment = "#6b7280",
            codeBg = "#f1f3f6", codeFg = "#0969da",
        )
        val cs = codeshapeHtml("See #7741 in the report.", csColors)
        val highlightedCs = highlightHtml(cs, listOf("#7741"), bg, fg)
        assertContains(highlightedCs, "$open#</span>")
        assertContains(highlightedCs, "${open}7741</span>")
    }
}
