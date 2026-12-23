package dev.myair.actions

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class WorktreeCleanupModelTest {
    @TempDir
    lateinit var dir: Path

    private fun git(repo: Path, vararg args: String): String =
        Git.run(repo, "-c", "user.name=t", "-c", "user.email=t@t", *args).trim()

    private fun initRepo(name: String): Path = dir.resolve(name).createDirectories().also {
        git(it, "init", "-b", "main")
        it.resolve("base.txt").writeText("init\n")
        git(it, "add", "base.txt")
        git(it, "commit", "-m", "init")
    }

    private fun commitFile(repo: Path, fileName: String, content: String, message: String = fileName) {
        repo.resolve(fileName).writeText(content)
        git(repo, "add", fileName)
        git(repo, "commit", "-m", message)
    }

    @Test
    fun `deleteMergedBranch deletes branch merged into origin main even when local main is behind and refuses unmerged or default`() {
        val upstream = initRepo("upstream")
        git(dir, "clone", upstream.toString(), "clone")
        val clone = dir.resolve("clone")

        // Create branch in clone, commit, push to upstream and merge into upstream/main, then fetch in clone (local main stays behind).
        val wt = dir.resolve("wt-pr")
        Git.addBranchWorktree(clone, wt, "feat/pr", "origin/main")
        commitFile(wt, "pr.txt", "pr\n")
        git(wt, "push", "origin", "feat/pr")
        git(upstream, "merge", "--no-ff", "feat/pr", "-m", "Merge feat/pr (pull request #7)")
        git(clone, "fetch", "origin")

        // Remove worktree first; local main does NOT contain feat/pr, only origin/main does!
        Git.removeWorktree(clone, Git.listWorktrees(clone).single { it.branch == "feat/pr" }) { false }
        Git.deleteMergedBranch(clone, "feat/pr", base = "origin/main")
        val localBranches = git(clone, "for-each-ref", "--format=%(refname:short)", "refs/heads").lines().toSet()
        assertFalse("feat/pr" in localBranches)

        // Unmerged branch must be refused.
        git(clone, "checkout", "-b", "feat/unmerged")
        commitFile(clone, "u.txt", "u\n")
        git(clone, "checkout", "main")
        assertThrows<GitFailure> { Git.deleteMergedBranch(clone, "feat/unmerged", base = "origin/main") }

        // Default branch must be refused.
        assertThrows<IllegalStateException> { Git.deleteMergedBranch(clone, "main", base = "origin/main") }
    }

    @Test
    fun `mapParallel preserves input order for empty, single, and multi-item lists`() {
        assertEquals(emptyList<Int>(), mapParallel(emptyList<Int>()) { it * 2 })
        assertEquals(listOf(10), mapParallel(listOf(5)) { it * 2 })
        val items = (1..20).toList()
        assertEquals(items.map { it * 3 }, mapParallel(items) { it * 3 })
    }
}
