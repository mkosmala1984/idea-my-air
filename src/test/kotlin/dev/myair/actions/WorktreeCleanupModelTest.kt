package dev.myair.actions

import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorktreeCleanupModelTest {
    @TempDir
    lateinit var dir: Path

    private val now = Instant.parse("2026-12-10T08:00:00Z")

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

    private fun session(id: String, cwd: Path, workDir: Path = cwd, project: Path = cwd) =
        ClaudeSession(id, cwd, "Session $id", now, emptyList(), emptyList(), project = project, workDir = workDir)

    private fun live(cwd: Path, status: SessionStatus = SessionStatus.WORKING) =
        LiveSession(42L, "cli", status, null, now, cwd, now)

    @OptIn(ExperimentalPathApi::class)
    @Test
    fun `scanWorktreesForCleanup classifies merged, empty, stale-with-commits, prunable, and blocked worktrees`() {
        val repo = initRepo("repo")

        // 1. Merged via merge commit (PR #99) -> MERGED_CLEAN
        val wtMerged = dir.resolve("wt-merged")
        Git.addBranchWorktree(repo, wtMerged, "feat/merged", "main")
        commitFile(wtMerged, "merged.txt", "done\n", "work")
        git(repo, "merge", "--no-ff", "feat/merged", "-m", "Merge feat/merged (pull request #99)")

        // 2. Empty (0 commits ahead of main, clean) -> MERGED_CLEAN (ancestor of main)
        val wtZeroAhead = dir.resolve("wt-zero")
        Git.addBranchWorktree(repo, wtZeroAhead, "feat/zero", "main")

        // 3. Detached HEAD clean -> EMPTY_OR_STALE (recommendedRemove = true, canDeleteLocalBranch = false)
        val wtDetached = dir.resolve("wt-detached")
        git(repo, "worktree", "add", "--detach", wtDetached.toString())

        // 4. Stale with unmerged commits -> EMPTY_OR_STALE (recommendedRemove = false, canDeleteLocalBranch = false)
        val wtUnmerged = dir.resolve("wt-unmerged")
        Git.addBranchWorktree(repo, wtUnmerged, "feat/unmerged", "main")
        commitFile(wtUnmerged, "wip.txt", "wip\n", "wip commit")

        // 5. Missing directory on disk -> EMPTY_OR_STALE (prunable, recommendedRemove = true)
        val wtMissing = dir.resolve("wt-missing")
        Git.addBranchWorktree(repo, wtMissing, "feat/missing", "main")
        wtMissing.deleteRecursively()

        // 6. Blocked: locked
        val wtLocked = dir.resolve("wt-locked")
        git(repo, "worktree", "add", "--lock", "-b", "feat/locked", wtLocked.toString())

        // 7. Blocked: dirty (untracked file)
        val wtDirty = dir.resolve("wt-dirty")
        Git.addBranchWorktree(repo, wtDirty, "feat/dirty", "main")
        wtDirty.resolve("untracked.txt").writeText("dirty\n")

        // 8. Blocked: live session
        val wtLive = dir.resolve("wt-live")
        Git.addBranchWorktree(repo, wtLive, "feat/live", "main")

        // 9. Blocked: open IDEA project
        val wtIde = dir.resolve("wt-ide")
        Git.addBranchWorktree(repo, wtIde, "feat/ide", "main")

        val sessions = listOf(
            session("s-merged", wtMerged, project = repo),
            session("s-live", wtLive, project = repo),
        )
        val scan = scanWorktreesForCleanup(
            mainRoots = setOf(repo),
            sessions = sessions,
            settled = emptySet(),
            live = mapOf("s-live" to live(wtLive)),
            activeRefs = emptyList(),
            openProjectDirs = listOf(wtIde),
        )

        assertEquals(emptyList(), scan.errors)
        // Main checkout must never appear.
        assertTrue(scan.candidates.none { it.tree.path == repo.normalize() })

        val byPath = scan.candidates.associateBy { it.tree.path }

        val merged = byPath.getValue(wtMerged.normalize())
        assertEquals(CleanupCategory.MERGED_CLEAN, merged.category)
        assertEquals(99, merged.fate?.merged?.pr)
        assertTrue(merged.recommendedRemove)
        assertTrue(merged.canDeleteLocalBranch)
        assertEquals(listOf("s-merged"), merged.unsettledSessions)

        val zero = byPath.getValue(wtZeroAhead.normalize())
        assertEquals(CleanupCategory.EMPTY_OR_STALE, zero.category)
        assertEquals(0, zero.commitsAhead)
        assertTrue(zero.recommendedRemove)
        assertTrue(zero.canDeleteLocalBranch)

        val detached = byPath.getValue(wtDetached.normalize())
        assertEquals(CleanupCategory.EMPTY_OR_STALE, detached.category)
        assertTrue(detached.recommendedRemove)
        assertFalse(detached.canDeleteLocalBranch)

        val unmerged = byPath.getValue(wtUnmerged.normalize())
        assertEquals(CleanupCategory.EMPTY_OR_STALE, unmerged.category)
        assertEquals(1, unmerged.commitsAhead)
        assertFalse(unmerged.recommendedRemove)
        assertFalse(unmerged.canDeleteLocalBranch)

        val missing = byPath.getValue(wtMissing.normalize())
        assertEquals(CleanupCategory.EMPTY_OR_STALE, missing.category)
        assertTrue(missing.isPrunable)
        assertTrue(missing.recommendedRemove)

        val locked = byPath.getValue(wtLocked.normalize())
        assertEquals(CleanupCategory.BLOCKED, locked.category)
        assertTrue(locked.blockReasons.any { it is BlockReason.Locked })
        assertFalse(locked.recommendedRemove)

        val dirty = byPath.getValue(wtDirty.normalize())
        assertEquals(CleanupCategory.BLOCKED, dirty.category)
        assertTrue(dirty.blockReasons.any { it is BlockReason.Dirty && it.fileCount == 1 })

        val liveCand = byPath.getValue(wtLive.normalize())
        assertEquals(CleanupCategory.BLOCKED, liveCand.category)
        assertTrue(liveCand.blockReasons.any { it is BlockReason.LiveSession })

        val ideCand = byPath.getValue(wtIde.normalize())
        assertEquals(CleanupCategory.BLOCKED, ideCand.category)
        assertTrue(ideCand.blockReasons.any { it is BlockReason.OpenIdeProject })
    }

    @OptIn(ExperimentalPathApi::class)
    @Test
    fun `executeWorktreeCleanup removes worktrees, prunes missing, deletes merged branches, and isolates TOCTOU failures`() {
        val repo = initRepo("repo")

        val wtMerged = dir.resolve("wt-merged")
        Git.addBranchWorktree(repo, wtMerged, "feat/merged", "main")
        commitFile(wtMerged, "m.txt", "ok\n")
        git(repo, "merge", "--no-ff", "feat/merged", "-m", "Merge feat/merged (pull request #12)")

        val wtMissing = dir.resolve("wt-missing")
        Git.addBranchWorktree(repo, wtMissing, "feat/missing", "main")
        wtMissing.deleteRecursively()

        val wtDirtyLater = dir.resolve("wt-dirty-later")
        Git.addBranchWorktree(repo, wtDirtyLater, "feat/dirty-later", "main")

        val scan = scanWorktreesForCleanup(
            mainRoots = setOf(repo),
            sessions = listOf(session("s-merged", wtMerged, project = repo)),
            settled = emptySet(),
            live = emptyMap(),
            activeRefs = emptyList(),
        )
        val byPath = scan.candidates.associateBy { it.tree.path }

        // Mutate wtDirtyLater after scan (TOCTOU).
        wtDirtyLater.resolve("late.txt").writeText("unsaved\n")

        val report = executeWorktreeCleanup(
            items = listOf(
                CleanupPlanItem(byPath.getValue(wtMerged.normalize()), deleteBranch = true, settleSessions = true),
                CleanupPlanItem(byPath.getValue(wtMissing.normalize()), deleteBranch = false, settleSessions = false),
                CleanupPlanItem(byPath.getValue(wtDirtyLater.normalize()), deleteBranch = true, settleSessions = true),
            ),
            inUse = { false },
        )

        assertEquals(2, report.removedCount)
        assertEquals(1, report.branchesDeletedCount)
        assertEquals(listOf("s-merged"), report.settledSessionIds)
        assertEquals(1, report.failedWorktrees.size)
        assertTrue(report.hasErrors)

        assertFalse(wtMerged.exists())
        assertTrue(wtDirtyLater.exists())

        val remainingBranches = git(repo, "for-each-ref", "--format=%(refname:short)", "refs/heads").lines().toSet()
        assertFalse("feat/merged" in remainingBranches)
        assertTrue("feat/dirty-later" in remainingBranches)
        assertTrue("main" in remainingBranches)

        val remainingTrees = Git.listWorktrees(repo, prune = false).map { it.path.normalize() }.toSet()
        assertEquals(setOf(repo.normalize(), wtDirtyLater.normalize()), remainingTrees)
        assertContains(report.summaryLine(), "Removed 2 worktrees")
        assertContains(report.summaryLine(), "deleted 1 branch")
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
