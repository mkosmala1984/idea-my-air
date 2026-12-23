package dev.myair.actions

import com.google.gson.JsonParser
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.LocalDate
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class WorktreesTest {
    private val branches = listOf("main", "a", "b", "c", "origin/main", "origin/x")

    @Test
    fun `without recent bases the default branch comes first and is selected`() {
        assertEquals(BaseChoices(branches, 1, 1, 0), baseChoices(branches, "main", emptyList()))
    }

    @Test
    fun `recent bases follow the default newest first and the newest is selected`() {
        assertEquals(BaseChoices(listOf("main", "b", "origin/x", "a", "c", "origin/main"), 1, 3, 1), baseChoices(branches, "main", listOf("b", "origin/x")))
    }

    @Test
    fun `a recent default branch is not listed twice and stays selected when newest`() {
        assertEquals(BaseChoices(listOf("main", "b", "a", "c", "origin/main", "origin/x"), 1, 2, 0), baseChoices(branches, "main", listOf("main", "b")))
    }

    @Test
    fun `a deleted recent base is not shown and the next one is selected`() {
        assertEquals(BaseChoices(listOf("main", "a", "b", "c", "origin/main", "origin/x"), 1, 2, 1), baseChoices(branches, "main", listOf("gone", "a")))
    }

    @Test
    fun `a default branch missing from the branches throws`() {
        assertThrows<IllegalStateException> { baseChoices(branches, "trunk", emptyList()) }
    }

    @Test
    fun `pushing a base moves it to the front, drops deleted ones and keeps five`() {
        assertEquals(listOf("c", "a", "b", "main", "origin/x"), pushRecent(listOf("a", "gone", "b", "c", "main", "origin/x"), "c", branches))
        assertEquals(listOf("origin/main", "a", "b", "c", "main"), pushRecent(listOf("a", "b", "c", "main", "origin/x"), "origin/main", branches))
    }

    @Test
    fun `the default branch is what origin HEAD points at`() {
        assertEquals("origin/trunk", defaultBranch(listOf("origin"), "origin/trunk", listOf("main")))
        assertThrows<IllegalStateException> { defaultBranch(listOf("origin"), null, listOf("main")) }
    }

    @Test
    fun `without origin the default branch is the one local main or master`() {
        assertEquals("main", defaultBranch(emptyList(), null, listOf("feature", "main")))
        assertEquals("master", defaultBranch(listOf("upstream"), null, listOf("master")))
        assertThrows<IllegalStateException> { defaultBranch(emptyList(), null, listOf("main", "master")) }
        assertThrows<IllegalStateException> { defaultBranch(emptyList(), null, listOf("trunk")) }
    }

    @Test
    fun `a relative worktrees directory resolves against the main checkout, an absolute one is kept`() {
        val root = Path.of("E:/repo")
        assertEquals(Path.of("E:/repo/.claude/worktrees/ab12cd34"), worktreePath(root, ".claude/worktrees", "ab12cd34"))
        assertEquals(Path.of("D:/wt/ab12cd34"), worktreePath(root, "D:/wt", "ab12cd34"))
    }

    @Test
    fun `a worktree list entry carries its branch, commit, lock and why git calls it prunable`() {
        val porcelain = """
            worktree E:/repo
            HEAD 1111111111111111111111111111111111111111
            branch refs/heads/main

            worktree E:/wt/detached
            HEAD 2222222222222222222222222222222222222222
            detached
            locked in use

            worktree E:/wt/gone
            HEAD 3333333333333333333333333333333333333333
            branch refs/heads/feature/x
            prunable gitdir file points to non-existent location

        """.trimIndent()
        assertEquals(
            listOf(
                Worktree(Path.of("E:/repo"), "main", locked = false, head = "1".repeat(40)),
                Worktree(Path.of("E:/wt/detached"), null, locked = true, head = "2".repeat(40)),
                Worktree(Path.of("E:/wt/gone"), "feature/x", locked = false, "gitdir file points to non-existent location", "3".repeat(40)),
            ),
            parseWorktrees(porcelain),
        )
    }

    @Test
    fun `a worktree must stay when it is the main checkout, locked, in use or holds another worktree`() {
        val main = Worktree(Path.of("E:/repo"), "main", locked = false)
        val outer = Worktree(Path.of("E:/wt/outer"), "outer", locked = false)
        val inner = Worktree(Path.of("E:/wt/outer/.claude/worktrees/inner"), "inner", locked = false)
        val sibling = Worktree(Path.of("E:/wt/outer-2"), "sibling", locked = false)
        val locked = Worktree(Path.of("E:/wt/locked"), "locked", locked = true)
        val all = listOf(main, outer, inner, sibling, locked)
        val idle: (Path) -> Boolean = { false }
        assertContains(removalBlock(all, main, idle)!!, "main checkout")
        assertContains(removalBlock(all, outer, idle)!!, "contains E:")
        assertContains(removalBlock(all, locked, idle)!!, "locked")
        assertContains(removalBlock(all, sibling) { it == sibling.path }!!, "session is running")
        assertNull(removalBlock(all, sibling, idle))
        assertNull(removalBlock(all, inner, idle))
    }

    @Test
    fun `the branch a session gets for itself names the base, the date and the session, never the base alone`() {
        val date = LocalDate.of(2026, 12, 23)
        assertEquals("worktree-main-2026-12-23-3fb8", ownBranch("main", date, "3fb8816a-812b-4758"))
        assertEquals("worktree-origin-release-1-2026-12-23-3fb8", ownBranch("origin/release/1", date, "3fb8816a-812b-4758"))
    }

    @Test
    fun `a worktree is named after its base, the date and the start of the session id`() {
        val date = LocalDate.of(2026, 10, 28)
        assertEquals("main-2026-10-28-3fb8", worktreeName("main", date, "3fb8816a-812b-4758"))
        assertEquals("origin-feature-login-2026-10-28-3fb8", worktreeName("origin/feature/login", date, "3fb8816a-812b-4758"))
        assertThrows<IllegalStateException> { worktreeName("/", date, "3fb8816a") }
    }

    @Test
    fun `a new branch's worktree directory is the branch reduced to letters, digits and hyphens`() {
        assertEquals("ABC-1234-fix-login", dirName("ABC-1234-fix-login"))
        assertEquals("feature-ABC-1-x", dirName("feature/ABC-1_x"))
        assertThrows<IllegalStateException> { dirName("//") }
    }

    @Test
    fun `remote HEAD pointers are not branches`() {
        assertEquals(listOf("main", "feature/x", "origin/main"), parseBranches("refs/heads/main\nrefs/heads/feature/x\nrefs/remotes/origin/HEAD\nrefs/remotes/origin/main\n"))
    }

    @Test
    fun `nearest bases leave out the branch, its remote copies and HEAD pointers`() {
        val refs = "refs/heads/x 0 0\nrefs/remotes/origin/x 0 0\nrefs/heads/main 0 2\nrefs/remotes/origin/HEAD 0 2\nrefs/remotes/origin/main 0 2\nrefs/heads/feature/x 0 2\n"
        assertEquals(listOf("main", "origin/main", "feature/x"), nearestBases(refs, "x", keepContaining = true))
    }

    @Test
    fun `nearest bases sort by the commits of HEAD they lack, then by their own, then keep the order given`() {
        val refs = "refs/heads/sibling 5 3\nrefs/heads/old 0 9\nrefs/heads/release 64 3\nrefs/heads/twin 0 3\nrefs/heads/copy 5 3"
        assertEquals(listOf("twin", "sibling", "copy", "release", "old"), nearestBases(refs, "x", keepContaining = true))
    }

    @Test
    fun `nearest bases for a review leave out refs that hold every commit of HEAD`() {
        val refs = "refs/heads/ABC-2052 2 0\nrefs/heads/ABC-2050 1 0\nrefs/heads/ABC-2051 0 1\nrefs/heads/same 0 0\nrefs/remotes/origin/main 0 5"
        assertEquals(listOf("ABC-2051", "origin/main"), nearestBases(refs, "x", keepContaining = false))
        assertEquals(listOf("same", "ABC-2050", "ABC-2052", "ABC-2051", "origin/main"), nearestBases(refs, "x", keepContaining = true))
    }

    @Test
    fun `a nearest bases line without ahead and behind counts throws`() {
        assertThrows<IllegalStateException> { nearestBases("refs/heads/main", "x", keepContaining = true) }
    }

    @Test
    fun `undecided servers of mcp json files in and above the worktree are declined, decided ones kept`(@TempDir dir: Path) {
        dir.resolve(".mcp.json").writeText("""{"old": {"ignored": {}}, "mcpServers": {"above": {}, "on": {}}}""")
        val worktree = dir.resolve("trees/w").createDirectories()
        worktree.resolve(".mcp.json").writeText("""{"mcpServers": {"inside": {}, "off": {}}}""")
        worktree.resolve(".claude").createDirectories().resolve("settings.local.json")
            .writeText("""{"permissions": {"allow": ["Bash(git *)"]}, "enabledMcpjsonServers": ["on"], "disabledMcpjsonServers": ["off"]}""")
        declineProjectMcpServers(worktree)
        val settings = JsonParser.parseString(worktree.resolve(".claude/settings.local.json").readText()).asJsonObject
        assertEquals(listOf("off", "above", "inside"), settings.getAsJsonArray("disabledMcpjsonServers").map { it.asString })
        assertEquals(listOf("on"), settings.getAsJsonArray("enabledMcpjsonServers").map { it.asString })
        assertEquals("Bash(git *)", settings.getAsJsonObject("permissions").getAsJsonArray("allow")[0].asString)
    }

    @Test
    fun `a worktree without settings gets a file declining the servers above it`(@TempDir dir: Path) {
        dir.resolve(".mcp.json").writeText("""{"mcpServers": {"dev": {}}}""")
        val worktree = dir.resolve("w").createDirectories()
        declineProjectMcpServers(worktree)
        assertEquals("""{"disabledMcpjsonServers":["dev"]}""", JsonParser.parseString(worktree.resolve(".claude/settings.local.json").readText()).toString())
    }

    @Test
    fun `without mcp json no settings file is written`(@TempDir dir: Path) {
        declineProjectMcpServers(dir)
        assertFalse(dir.resolve(".claude").exists())
    }

    @Test
    fun `discoverProjectMcpServers collects unique sorted servers from dir and ancestor mcp json files`(@TempDir dir: Path) {
        dir.resolve(".mcp.json").writeText("""{"mcpServers": {"root": {}, "shared": {}}}""")
        val child = dir.resolve("sub/nested").createDirectories()
        child.resolve(".mcp.json").writeText("""{"mcpServers": {"shared": {}, "local": {}}}""")
        assertEquals(listOf("local", "root", "shared"), discoverProjectMcpServers(child))
    }

    @Test
    fun `parseDisabledMcpServers parses comma, space and newline lists deduplicated in order`() {
        assertEquals(listOf("jira", "slack", "playwright", "figma"), parseDisabledMcpServers("jira, slack\nplaywright figma\njira\n"))
        assertEquals(emptyList(), parseDisabledMcpServers(" \n , "))
    }
}
