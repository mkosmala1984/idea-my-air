package dev.myair.editor

import dev.myair.actions.Git
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.readBytes
import kotlin.io.path.writeText
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class WorkTreeTest {
    @TempDir
    lateinit var temp: Path

    private fun git(repo: Path, vararg args: String) = Git.run(repo, "-c", "user.name=t", "-c", "user.email=t@t", "-c", "core.autocrlf=false", *args).trim()

    private fun repo(): Path = temp.resolve("repo").createDirectories().also {
        git(it, "init", "-b", "main")
        it.resolve("a.txt").writeText("1\n2\n3\n")
        git(it, "add", ".")
        git(it, "commit", "-m", "first")
    }

    @Test
    fun `staged and unstaged lines count together, untracked files do not`() {
        val repo = repo()
        assertEquals(Git.UncommittedLines(0, 0, 0), readWorkTree(repo).lines)
        repo.resolve("a.txt").writeText("1\n2\n3\n4\n")
        git(repo, "add", ".")
        repo.resolve("a.txt").writeText("2\n3\n4\n5\n")
        repo.resolve("new.txt").writeText("x\n")
        assertEquals(Git.UncommittedLines(1, 2, 1), readWorkTree(repo.resolve("sub").createDirectories()).lines)
    }

    @Test
    fun `reading leaves the index as it is, also with stale times in it`() {
        val repo = repo()
        val index = repo.resolve(".git/index")
        Thread.sleep(1100)
        repo.resolve("a.txt").writeText("1\n2\n3\n")
        val before = index.readBytes() to index.getLastModifiedTime()
        readWorkTree(repo)
        assertContentEquals(before.first, index.readBytes())
        assertEquals(before.second, index.getLastModifiedTime())
    }

    @Test
    fun `a linked worktree names its main checkout and its own branch`() {
        val repo = repo()
        val linked = temp.resolve("linked")
        git(repo, "worktree", "add", "-b", "topic", linked.toString())
        assertNull(readWorkTree(repo).linkedTo)
        val tree = readWorkTree(linked)
        assertEquals("topic", tree.head?.branch)
        assertEquals(repo.toRealPath(), tree.linkedTo?.toRealPath())
    }

    @Test
    fun `a branch switch and a detached HEAD are read as they are`() {
        val repo = repo()
        git(repo, "switch", "-c", "other")
        assertEquals("other", readWorkTree(repo).head?.branch)
        git(repo, "checkout", "--detach")
        val tree = readWorkTree(repo)
        assertNull(tree.head?.branch)
        assertEquals(git(repo, "rev-parse", "HEAD").take(7), tree.detachedAt)
    }

    @Test
    fun `outside a repository, before the first commit and in a folder gone there are no lines and no problem`() {
        assertEquals(WorkTree(exists = true), readWorkTree(temp))
        assertEquals(WorkTree(exists = false), readWorkTree(temp.resolve("gone")))
        val empty = temp.resolve("empty").createDirectories().also { git(it, "init", "-b", "main") }
        assertEquals("main", readWorkTree(empty).head?.branch)
        assertNull(readWorkTree(empty).lines)
        assertNull(readWorkTree(empty).problem)
    }

    @Test
    fun `a failing git is told, with what was read before it`() {
        val repo = repo()
        repo.resolve(".git/index").writeText("broken")
        val tree = readWorkTree(repo)
        assertEquals("main", tree.head?.branch)
        assertNotNull(tree.problem)
        assertNull(tree.lines)
    }

    @Test
    fun `a slow repository is read less often and a long pause not made longer`() {
        fun seconds(s: Long) = Duration.ofSeconds(s)
        assertEquals(Duration.ofMillis(1500), readingDelay(Duration.ofMillis(500), Duration.ofMillis(100)))
        assertEquals(seconds(29), readingDelay(seconds(1), seconds(3)))
        assertEquals(Duration.ZERO, readingDelay(seconds(60), seconds(3)))
    }
}
