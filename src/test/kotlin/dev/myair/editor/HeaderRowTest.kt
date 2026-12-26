package dev.myair.editor

import com.intellij.ui.components.JBLabel
import dev.myair.actions.Git
import org.junit.jupiter.api.Test
import java.awt.Color
import java.awt.Component
import java.awt.event.MouseEvent
import java.io.File
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeaderRowTest {
    private val sep = File.separator
    private val dir = Path.of("/dev/projects/personal/my-air")
    private val main = WorkTree(exists = true, Git.Head(dir, "main"), lines = Git.UncommittedLines(0, 0, 0))

    @Test
    fun `a directory is shortened to its last names and a short one stays whole`() {
        assertEquals("…${sep}personal${sep}my-air", shortPath(dir, 2))
        assertEquals("…${sep}my-air", shortPath(dir, 1))
        assertEquals(Path.of("/dev/x").toString(), shortPath(Path.of("/dev/x"), 2))
        assertEquals(Path.of("/").toString(), shortPath(Path.of("/"), 1))
    }

    @Test
    fun `the branch read last counts more than the listed one, which shows until then`() {
        assertEquals("listed", headerBranch("listed", null)?.name)
        assertEquals("main", headerBranch("listed", main)?.name)
        assertNull(headerBranch("listed", WorkTree(exists = true)))
        assertNull(headerBranch(null, null))
    }

    @Test
    fun `a detached HEAD shows its commit and offers no branch name to copy`() {
        val detached = headerBranch("listed", main.copy(head = Git.Head(dir, null), detachedAt = "abc1234"))
        assertEquals("detached at abc1234", detached?.part?.text)
        assertNull(detached?.name)
    }

    @Test
    fun `a clean tree shows no lines and says so at the branch`() {
        assertNull(headerLines(main))
        assertTrue(assertNotNull(headerBranch(null, main)).part.tooltip.any { "No uncommitted changes" in it && "Untracked files are not counted" in it })
    }

    @Test
    fun `changed lines are counted and the tooltip says that untracked files are not`() {
        val changed = main.copy(lines = Git.UncommittedLines(2, 12, 3))
        val lines = assertNotNull(headerLines(changed))
        assertEquals("+12" to "−3", lines.added to lines.removed)
        assertEquals(listOf("Uncommitted changes against HEAD: 2 files, 12 lines added, 3 removed", "Untracked files are not counted"), lines.tooltip)
        assertFalse(assertNotNull(headerBranch(null, changed)).part.tooltip.any { "No uncommitted" in it })
    }

    @Test
    fun `changes that cannot be read are not taken for none`() {
        val lines = assertNotNull(headerLines(main.copy(lines = null, problem = "git failed")))
        assertNull(lines.added)
        assertTrue("git failed" in lines.tooltip)
    }

    @Test
    fun `the directory's tooltip has the full path, the project when it is another, and the main checkout of a worktree`() {
        val tree = dir.resolve(".claude/worktrees/x")
        assertEquals(listOf("Works in: $dir", "Click to open the folder"), directoryTooltip(dir, dir, main))
        assertEquals(
            listOf("Works in: $tree", "Project: $dir", "Linked worktree of $dir", "Click to open the folder"),
            directoryTooltip(tree, dir, main.copy(linkedTo = dir)),
        )
        assertEquals("This folder is gone", directoryTooltip(dir, dir, WorkTree(exists = false)).last())
    }

    private val parts = HeaderWidths(title = 200, branch = 100, lines = 50, worktree = 60, path = 150, shorterPath = 80, profile = 40)

    private fun fit(available: Int) = fitHeader(available, parts, minTitle = 120, minBranch = 40)

    @Test
    fun `where there is room everything is whole`() =
        assertEquals(HeaderFit(200, 100, lines = true, worktree = true, PathFit.FULL, profile = true), fit(600))

    @Test
    fun `the path gives way first, then the title down to its least, the branch last, which takes the title's place too`() {
        assertEquals(HeaderFit(200, 100, lines = true, worktree = true, PathFit.SHORTER, profile = true), fit(599))
        assertEquals(HeaderFit(120, 100, lines = true, worktree = true, PathFit.SHORTER, profile = true), fit(450))
        assertEquals(HeaderFit(199, 100, lines = true, worktree = true, PathFit.NONE, profile = true), fit(449))
        assertEquals(HeaderFit(159, 100, lines = true, worktree = true, PathFit.NONE, profile = false), fit(369))
        assertEquals(HeaderFit(179, 100, lines = true, worktree = false, PathFit.NONE, profile = false), fit(329))
        assertEquals(HeaderFit(169, 100, lines = false, worktree = false, PathFit.NONE, profile = false), fit(269))
        assertEquals(HeaderFit(120, 80, lines = false, worktree = false, PathFit.NONE, profile = false), fit(200))
        assertEquals(HeaderFit(120, 40, lines = false, worktree = false, PathFit.NONE, profile = false), fit(160))
        assertEquals(HeaderFit(0, 100, lines = false, worktree = false, PathFit.NONE, profile = false), fit(159))
        assertEquals(HeaderFit(0, 90, lines = false, worktree = false, PathFit.NONE, profile = false), fit(90))
        assertEquals(0, fit(0).title)
    }

    private val copied = ArrayList<String>()
    private val opened = ArrayList<Path>()

    private fun row(tree: WorkTree?, title: String = "Title", branch: String? = null) = HeaderRow(copied::add, opened::add).apply {
        show(HeaderText(title, dir, dir, branch, "work"), tree, Color.BLUE)
        size = preferredSize
        doLayout()
    }

    private fun HeaderRow.label(text: String) = components.filterIsInstance<JBLabel>().single { it.text == text }

    private fun click(on: Component) = MouseEvent(on, MouseEvent.MOUSE_CLICKED, 0, 0, 1, 1, 1, false, MouseEvent.BUTTON1).let { e -> on.mouseListeners.forEach { it.mouseClicked(e) } }

    @Test
    fun `a click on the branch copies its name and one on the directory opens it`() {
        val row = row(main)
        row.show(HeaderText("Title", dir, dir, null, null), main, Color.BLUE)
        click(row.label("main"))
        click(row.label("…${sep}personal${sep}my-air"))
        assertEquals(listOf("main"), copied)
        assertEquals(listOf(dir), opened)
    }

    @Test
    fun `a detached HEAD copies nothing and a folder gone does not open`() {
        val row = row(WorkTree(exists = false, head = Git.Head(dir, null), detachedAt = "abc1234"))
        click(row.label("detached at abc1234"))
        click(row.label("…${sep}personal${sep}my-air"))
        assertEquals(emptyList(), copied)
        assertEquals(emptyList(), opened)
    }

    @Test
    fun `the parts stand beside each other and a narrower row keeps the branch whole after the path is gone`() {
        val row = row(main.copy(linkedTo = dir, lines = Git.UncommittedLines(1, 2, 3)), title = "A title of a session that goes on")
        val shown = row.components.filter { it.width > 0 }.sortedBy { it.x }
        assertEquals(6, shown.size)
        shown.zipWithNext { a, b -> assertTrue(a.x + a.width < b.x, "$a overlaps $b") }
        assertTrue(shown.last().let { it.x + it.width } <= row.width)
        val branch = row.label("main")
        val whole = branch.width
        row.setSize(230, row.height)
        row.doLayout()
        assertEquals(0, row.label("…${sep}my-air").width)
        assertEquals(whole, branch.width)
    }

    @Test
    fun `a layout of the same width changes no text, which would ask for another`() {
        val row = row(main)
        row.setSize(row.width - 5, row.height)
        row.doLayout()
        var changes = 0
        row.components.forEach { it.addPropertyChangeListener("text") { changes++ } }
        row.preferredSize
        row.doLayout()
        assertEquals(0, changes)
    }
}
