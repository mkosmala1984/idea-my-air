package dev.myair.editor

import dev.myair.actions.Git
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SessionChoiceTest {
    private val text = "one\ntwo\nthree\n\nfive"

    private fun lines(from: String, until: String): LineSpan? = selectedLines(text, text.indexOf(from), text.indexOf(until))

    @Test
    fun `a selection names the lines it touches`() {
        assertEquals(LineSpan(1, 1), selectedLines(text, 1, 2))
        assertEquals(LineSpan(1, 3), lines("ne\n", "ree"))
        assertEquals(LineSpan(1, 5), selectedLines(text, 0, text.length))
    }

    @Test
    fun `a selection ending at the start of a line leaves that line out`() {
        assertEquals(LineSpan(1, 1), lines("one", "two"))
        assertEquals(LineSpan(2, 3), lines("two", "\nfive"))
        // Only the line break between them, and only an empty line.
        assertEquals(LineSpan(1, 1), selectedLines(text, 3, 4))
        assertEquals(LineSpan(4, 4), lines("\nfive", "five"))
    }

    @Test
    fun `nothing selected names no lines`() {
        assertNull(selectedLines(text, 5, 5))
        assertNull(selectedLines("", 0, 0))
    }

    private val dir = Path.of("C:\\work\\app")

    @Test
    fun `a file in the session's folder is named from there`() {
        val file = dir.resolve("src\\Main.kt")
        assertEquals("@src/Main.kt", fileReference(file, null, dir))
        assertEquals("@src/Main.kt#L10", fileReference(file, LineSpan(10, 10), dir))
        assertEquals("@src/Main.kt#L10-L25", fileReference(file, LineSpan(10, 25), dir))
    }

    @Test
    fun `a file elsewhere, or for a session that moved, is named whole`() {
        assertEquals("@C:/work/application/A.kt#L3", fileReference(Path.of("C:\\work\\application\\A.kt"), LineSpan(3, 3), dir))
        assertEquals("@C:/work/app/A.kt", fileReference(dir.resolve("A.kt"), null, null))
    }

    @Test
    fun `a path with a space is quoted together with its lines`() {
        assertEquals("@\"my docs/A b.md#L1-L2\"", fileReference(dir.resolve("my docs\\A b.md"), LineSpan(1, 2), dir))
        assertEquals("@\"C:/other dir/A.md\"", fileReference(Path.of("C:\\other dir\\A.md"), null, dir))
    }

    private val main = TreePlace(dir, dir)
    private val worktree = TreePlace(dir.resolve(".claude\\worktrees\\x"), dir)
    private val other = Path.of("C:\\work\\other").let { TreePlace(it, it) }

    private fun session(name: String, place: TreePlace, used: Int? = null) = SessionPlace(name, place.tree, place, used)

    private fun FilePlace.goesTo(vararg sessions: SessionPlace<String>): Any = when (val choice = chooseSession(this, sessions.toList())) {
        is SessionChoice.Take -> choice.session.tab
        is SessionChoice.Ask -> choice.sessions.map { it.tab }
    }

    private val file = FilePlace(dir.resolve("A.kt"), main, inRepository = true)

    @Test
    fun `the session of the file's work tree looked at last is taken`() {
        assertEquals("b", file.goesTo(session("a", main, 2), session("b", main, 1), session("c", main)))
        assertEquals("a", file.goesTo(session("tree", worktree, 0), session("elsewhere", other, 1), session("a", main, 5)))
    }

    @Test
    fun `the only session of the work tree is taken though not looked at yet, one of several is asked for`() {
        assertEquals("a", file.goesTo(session("tree", worktree, 0), session("a", main)))
        assertEquals(listOf("a", "b", "tree"), file.goesTo(session("tree", worktree, 0), session("a", main), session("b", main)))
    }

    @Test
    fun `a session of another work tree or project is never taken by itself`() {
        assertEquals(listOf("tree"), file.goesTo(session("tree", worktree, 0)))
        assertEquals(listOf("tree", "elsewhere"), file.goesTo(session("elsewhere", other, 0), session("tree", worktree, 1)))
        assertEquals(emptyList<String>(), file.goesTo())
        // Its folder lies within the main checkout's.
        assertEquals("tree", FilePlace(worktree.tree.resolve("A.kt"), worktree, inRepository = true).goesTo(session("main", main, 0), session("tree", worktree, 1)))
    }

    @Test
    fun `a file in no repository belongs to the window's project and to a session in a folder around it`() {
        val notes = Path.of("C:\\notes")
        val loose = FilePlace(notes.resolve("todo.md"), main, inRepository = false)
        assertEquals("a", loose.goesTo(session("a", main, 1), session("elsewhere", other, 0)))
        assertEquals("notes", loose.goesTo(session("a", main, 1), session("notes", TreePlace(notes, notes), 0)))
    }

    @Test
    fun `a linked worktree has its own tree in the repository of its main checkout`(@TempDir temp: Path) {
        val repo = temp.toRealPath().resolve("repo").createDirectories()
        Git.run(repo, "init", "-b", "main")
        Git.run(repo, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "--allow-empty", "-m", "first")
        val tree = repo.resolve("trees\\x")
        Git.addBranchWorktree(repo, tree, "x", "main")
        val inner = tree.resolve("src").createDirectories()
        assertEquals(TreePlace(repo, repo), treePlace(repo.resolve("trees")))
        assertEquals(TreePlace(tree, repo), treePlace(inner))
        assertNull(treePlace(temp.toRealPath().resolve("loose").createDirectories()))
    }
}
