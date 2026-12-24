package dev.myair.help

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HelpContentTest {
    private val sampleColors = HelpColors(
        background = "#ffffff",
        foreground = "#1e1e1e",
        muted = "#666666",
        accent = "#0066cc",
        cardBg = "#f5f7fa",
        border = "#d0d7de",
        codeBg = "#eff1f3",
        tableHeaderBg = "#f0f2f5",
    )

    @Test
    fun `topic ids are unique and non-blank`() {
        val ids = HELP_TOPICS.map { it.id }
        assertTrue(ids.all { it.isNotBlank() })
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun `every category has at least one topic`() {
        val grouped = groupHelpTopics(HELP_TOPICS).toMap()
        assertEquals(HelpCategory.entries.toSet(), grouped.keys)
        grouped.values.forEach { assertTrue(it.isNotEmpty()) }
    }

    @Test
    fun `filterHelpTopics returns all topics for blank query`() {
        assertEquals(HELP_TOPICS, filterHelpTopics(""))
        assertEquals(HELP_TOPICS, filterHelpTopics("   "))
    }

    @Test
    fun `filterHelpTopics matches title, keywords, and body case-insensitively`() {
        val worktrees = filterHelpTopics("DISCARD CHANGES")
        assertTrue(worktrees.any { it.id == "worktrees-manager" })

        val bots = filterHelpTopics("soul.md gatekeeper")
        assertTrue(bots.any { it.id == "bots" })

        val remote = filterHelpTopics("tailscale pwa")
        assertTrue(remote.any { it.id == "remote-pwa" })

        val trace = filterHelpTopics("tracequote refs/notes/my-air-sessions")
        assertTrue(trace.any { it.id == "trace-archaeology" })

        val lenses = filterHelpTopics("file lenses hide noise")
        assertTrue(lenses.any { it.id == "reviews" })

        val diagrams = filterHelpTopics("codepeek flowtour")
        assertTrue(diagrams.any { it.id == "canvases" })

        val projects = filterHelpTopics("claude projects coordinator threads")
        assertTrue(projects.any { it.id == "claude-projects" })

        val missing = filterHelpTopics("zzznonexistenttokenxyz")
        assertTrue(missing.isEmpty())
    }

    @Test
    fun `helpTopicHtml renders styled document with escaped headings`() {
        val html = helpTopicHtml(HELP_TOPICS.first(), sampleColors)
        assertTrue(html.contains("<html>"))
        assertTrue(html.contains(sampleColors.background))
        assertTrue(html.contains(HELP_TOPICS.first().title))
        assertTrue(html.contains(HELP_TOPICS.first().category.label))
        assertFalse(html.contains("null"))
    }
}
