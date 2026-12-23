package dev.myair.actions

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class JiraTicketPlanTest {
    @Test
    fun `extractJiraKey and extractJiraUrl parse Jira links and plain keys`() {
        val url = "https://acme.atlassian.net/browse/ABC-1234?focusedCommentId=99"
        assertEquals("ABC-1234", extractJiraKey(url))
        assertEquals(url, extractJiraUrl(url))
        assertEquals("ABC-56", extractJiraKey("ABC-56"))
        assertNull(extractJiraUrl("ABC-56"))
        assertNull(extractJiraKey("not a ticket"))
    }

    @Test
    fun `clipboardJiraInput only pre-fills single-line clipboard text carrying a Jira key`() {
        assertEquals("https://acme.atlassian.net/browse/ABC-1234", clipboardJiraInput("  https://acme.atlassian.net/browse/ABC-1234  "))
        assertEquals("ABC-42", clipboardJiraInput("ABC-42"))
        assertEquals("", clipboardJiraInput("some random code"))
        assertEquals("", clipboardJiraInput("ABC-42\nsecond line"))
        assertEquals("", clipboardJiraInput(null))
    }

    @Test
    fun `candidateBaseBranches prioritizes default and release branches within limit`() {
        val branches = listOf("feat-a", "feat-b", "origin/release/highway", "origin/main", "feat-c")
        val candidates = candidateBaseBranches(branches, "origin/main", limit = 3)
        assertEquals(listOf("origin/release/highway", "origin/main", "feat-a"), candidates)
    }

    @Test
    fun `jiraAnalysisPrompt includes Fix Version rules when base is auto and omits them when overridden`() {
        val autoPrompt = jiraAnalysisPrompt(
            input = "https://acme.atlassian.net/browse/ABC-100",
            issueKey = "ABC-100",
            branches = listOf("origin/main", "origin/release/highway"),
            defaultBranch = "origin/main",
            baseBranchOverride = null,
            baseBranchRules = "Fix version \"next-release\" -> release/highway",
        )
        assertContains(autoPrompt, "ABC-100")
        assertContains(autoPrompt, "next-release")
        assertContains(autoPrompt, "origin/release/highway")

        val fixedPrompt = jiraAnalysisPrompt(
            input = "ABC-100",
            issueKey = "ABC-100",
            branches = listOf("origin/main", "origin/release/highway"),
            defaultBranch = "origin/main",
            baseBranchOverride = "origin/main",
            baseBranchRules = "Fix version \"next-release\" -> release/highway",
        )
        assertContains(fixedPrompt, "already chosen by the user")
        assert(!fixedPrompt.contains("Base branch rules:"))
    }

    @Test
    fun `jiraAnalysisArgs passes Haiku, json schema, and optional allowedTools`() {
        val withTools = jiraAnalysisArgs(Path.of("claude"), listOf("mcp__atlassian__getJiraIssue"))
        assertContains(withTools, "--model")
        assertContains(withTools, "haiku")
        assertContains(withTools, "--json-schema")
        assertContains(withTools, "--allowedTools")
        assertContains(withTools, "mcp__atlassian__getJiraIssue")

        val withoutTools = jiraAnalysisArgs(Path.of("claude"), emptyList())
        assert("--allowedTools" !in withoutTools)
    }

    @Test
    fun `parseJiraTicketAnalysis parses valid Haiku JSON envelope and sanitizes slug`() {
        val stdout = """
            {
              "is_error": false,
              "structured_output": {
                "issue_key": "ABC-1234",
                "summary": "Fix null pointer in search",
                "issue_type": "Bug",
                "category": "bug",
                "fix_versions": ["next-release"],
                "branch_slug": "ABC-1234-Fix Null Pointer!",
                "base_branch": "release/highway",
                "base_branch_reason": "Fix version next-release maps to release/highway"
              }
            }
        """.trimIndent()
        val analysis = parseJiraTicketAnalysis(stdout, "ABC-1234")
        assertEquals("ABC-1234", analysis.issueKey)
        assertEquals("Fix null pointer in search", analysis.summary)
        assertEquals("Bug", analysis.issueType)
        assertEquals(JiraCategory.BUG, analysis.category)
        assertEquals(listOf("next-release"), analysis.fixVersions)
        assertEquals("fix-null-pointer", analysis.branchSlug)
        assertEquals("release/highway", analysis.baseBranch)
        assertEquals("Fix version next-release maps to release/highway", analysis.baseBranchReason)
    }

    @Test
    fun `parseJiraTicketAnalysis fails loudly on error envelope`() {
        val stdout = """{"is_error": true, "result": "Jira MCP unavailable"}"""
        val error = assertThrows<IllegalStateException> { parseJiraTicketAnalysis(stdout, "ABC-1") }
        assertContains(error.message.orEmpty(), "Jira MCP unavailable")
    }

    @Test
    fun `resolveBaseBranch prefers remote ref for bare branch names and honors explicit override`() {
        val branches = listOf("main", "release/highway", "origin/main", "origin/release/highway")
        val remotes = setOf("origin")

        assertEquals(
            "origin/release/highway",
            resolveBaseBranch("release/highway", null, branches, remotes, "origin/main"),
        )
        assertEquals(
            "origin/release/highway",
            resolveBaseBranch("origin/release/highway", null, branches, remotes, "origin/main"),
        )
        assertEquals(
            "main",
            resolveBaseBranch("release/highway", "main", branches, remotes, "origin/main"),
        )
        assertEquals(
            "origin/main",
            resolveBaseBranch("nonexistent/branch", null, branches, remotes, "origin/main"),
        )
    }

    @Test
    fun `planJiraWorktree reuses existing worktree, attaches existing branch, or creates new branch`() {
        val analysis = JiraTicketAnalysis(
            issueKey = "ABC-1234",
            summary = "Add dark mode",
            issueType = "Story",
            category = JiraCategory.FEATURE,
            fixVersions = listOf("next-release"),
            branchSlug = "add-dark-mode",
            baseBranch = "origin/release/highway",
            baseBranchReason = "next-release",
        )
        val wt = Worktree(Path.of("/wt/ABC-1234-add-dark-mode"), "ABC-1234-add-dark-mode", locked = false)
        val withWorktree = BranchMatch("ABC-1234-add-dark-mode", "ABC-1234-add-dark-mode", wt, main = false)
        val remoteOnly = BranchMatch("ABC-1234-add-dark-mode", "origin/ABC-1234-add-dark-mode", null, main = false)

        val reuse = planJiraWorktree(analysis, listOf(withWorktree), "origin/release/highway")
        assertIs<JiraWorktreePlan.ReuseWorktree>(reuse)
        assertEquals("ABC-1234-add-dark-mode", reuse.branchName)

        val attach = planJiraWorktree(analysis, listOf(remoteOnly), "origin/release/highway")
        assertIs<JiraWorktreePlan.AttachBranch>(attach)
        assertEquals("origin/ABC-1234-add-dark-mode", attach.match.ref)

        val create = planJiraWorktree(analysis, emptyList(), "origin/release/highway")
        assertIs<JiraWorktreePlan.CreateBranch>(create)
        assertEquals("ABC-1234-add-dark-mode", create.branchName)
        assertEquals("origin/release/highway", create.baseBranch)
    }

    @Test
    fun `jiraSessionPrompt adapts instructions for bug vs feature and reports skipped dirty pull`() {
        val bug = JiraTicketAnalysis("ABC-10", "Crash on save", "Bug", JiraCategory.BUG, listOf("next-release"), "crash-on-save", "origin/release/highway", null)
        val bugPrompt = jiraSessionPrompt(
            "https://acme.atlassian.net/browse/ABC-10",
            bug,
            "ABC-10-crash-on-save",
            "origin/release/highway",
            reusedWorktree = true,
            pullResult = PullResult(PullOutcome.SKIPPED_DIRTY, "Worktree has uncommitted changes"),
        )
        assertContains(bugPrompt, "root cause")
        assertContains(bugPrompt, "implement a fix")
        assertContains(bugPrompt, "Skipped git pull")

        val feature = bug.copy(issueKey = "ABC-20", summary = "New export", issueType = "Story", category = JiraCategory.FEATURE)
        val featurePrompt = jiraSessionPrompt(
            "https://acme.atlassian.net/browse/ABC-20",
            feature,
            "ABC-20-new-export",
            "origin/release/highway",
            reusedWorktree = false,
            pullResult = null,
        )
        assertContains(featurePrompt, "Verify its assumptions")
        assertContains(featurePrompt, "before making code changes")
    }
}
