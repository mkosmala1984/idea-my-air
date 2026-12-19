package dev.myair.worktrees

import dev.myair.actions.Git
import dev.myair.claude.ClaudeSession
import dev.myair.store.Pins
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText

class WorktreeScannerAndActionsTest {

    private fun initRepo(dir: Path) {
        Git.run(dir, "init", "-b", "main")
        Git.run(dir, "config", "user.email", "test@example.com")
        Git.run(dir, "config", "user.name", "Test")
        dir.resolve("README.md").writeText("hello\n")
        Git.run(dir, "add", ".")
        Git.run(dir, "commit", "-m", "initial")
    }

    @Test
    fun `scanner inspects merged dirty worktree and still reports merged fate`(@TempDir temp: Path) {
        val repo = temp.resolve("repo").createDirectories()
        initRepo(repo)

        val wtDir = temp.resolve("wt-merged-dirty")
        Git.addBranchWorktree(repo, wtDir, "feat/merged-dirty", "main")
        wtDir.resolve("feature.txt").writeText("done\n")
        Git.run(wtDir, "add", ".")
        Git.run(wtDir, "commit", "-m", "add feature")
        Git.run(repo, "merge", "--no-ff", "feat/merged-dirty", "-m", "Merge feat/merged-dirty (pull request #77)")

        // Now leave an uncommitted file in the already-merged worktree
        wtDir.resolve("scratch.txt").writeText("temporary note\n")

        val session = ClaudeSession(
            id = "sess-1",
            cwd = wtDir,
            title = "Work on feature",
            lastMessage = Instant.now(),
            changedFiles = emptyList(),
            prompts = emptyList(),
            project = repo,
            workDir = wtDir,
        )
        val inputs = WorktreeScanInputs(
            mainRoots = setOf(repo),
            sessions = listOf(session),
            pins = Pins(sessions = setOf("sess-1")),
            live = emptyMap(),
            unread = emptySet(),
            openTabSessionIds = emptySet(),
            detachedSessionIds = emptySet(),
            activeRefs = emptyList(),
            openProjectDirs = emptyList(),
        )

        val listing = listWorktreesFast(inputs)
        assertEquals(1, listing.items.size)
        val enriched = enrichWorktreesProgressive(listing.items).single()

        assertTrue(enriched.detailsLoaded)
        assertTrue(enriched.isMerged)
        assertEquals(77, enriched.details?.fate?.merged?.pr)
        assertTrue(enriched.isDirty)
        assertEquals(1, enriched.sessions.pinnedCount)
        assertEquals(1, enriched.sessions.unsettledCount)
        assertEquals(SafetyVerdict.REVIEW, enriched.verdict)
        assertTrue(enriched.canStashOrForceRemove)
        assertNotNull(enriched.diskSizeBytes)
        assertTrue((enriched.diskSizeBytes ?: 0L) > 0L)

        // Excerpt includes untracked scratch file
        val excerpt = Git.uncommittedDiffExcerpt(wtDir)
        assertTrue(excerpt.contains("scratch.txt"))
        assertTrue(excerpt.contains("temporary note"))
    }

    @Test
    fun `stashAndRemove saves uncommitted changes in stash and removes worktree`(@TempDir temp: Path) {
        val repo = temp.resolve("repo").createDirectories()
        initRepo(repo)

        val wtDir = temp.resolve("wt-stash")
        Git.addBranchWorktree(repo, wtDir, "feat/stash-me", "main")
        wtDir.resolve("README.md").writeText("modified content\n")
        wtDir.resolve("extra.txt").writeText("untracked content\n")

        val inputs = WorktreeScanInputs(
            mainRoots = setOf(repo),
            sessions = emptyList(),
            pins = Pins(),
            live = emptyMap(),
            unread = emptySet(),
            openTabSessionIds = emptySet(),
            detachedSessionIds = emptySet(),
            activeRefs = emptyList(),
            openProjectDirs = emptyList(),
        )
        val item = enrichWorktreesProgressive(listWorktreesFast(inputs).items).single()
        assertTrue(item.canStashOrForceRemove)

        val report = executeWorktreeRemovals(
            instructions = listOf(WorktreeRemovalInstruction(item, mode = RemovalMode.STASH_AND_REMOVE, deleteBranch = false)),
            inUse = { false },
            backgroundDelete = ::deleteTreeSafely,
        )

        assertFalse(report.hasErrors)
        assertEquals(1, report.removedCount)
        assertEquals(1, report.stashedCount)
        assertFalse(wtDir.exists())
        assertEquals(1, Git.stashCount(repo, "feat/stash-me"))
    }

    @Test
    fun `forceRemove discards dirty worktree but respects inUse TOCTOU guard`(@TempDir temp: Path) {
        val repo = temp.resolve("repo").createDirectories()
        initRepo(repo)

        val wtDir = temp.resolve("wt-force")
        Git.addBranchWorktree(repo, wtDir, "feat/force-me", "main")
        wtDir.resolve("dirty.txt").writeText("discard me\n")

        val inputs = WorktreeScanInputs(
            mainRoots = setOf(repo),
            sessions = emptyList(),
            pins = Pins(),
            live = emptyMap(),
            unread = emptySet(),
            openTabSessionIds = emptySet(),
            detachedSessionIds = emptySet(),
            activeRefs = emptyList(),
            openProjectDirs = emptyList(),
        )
        val item = enrichWorktreesProgressive(listWorktreesFast(inputs).items).single()

        // First attempt blocked by inUse TOCTOU check
        val blocked = executeWorktreeRemovals(
            instructions = listOf(WorktreeRemovalInstruction(item, mode = RemovalMode.FORCE_DISCARD)),
            inUse = { true },
            backgroundDelete = ::deleteTreeSafely,
        )
        assertTrue(blocked.hasErrors)
        assertEquals(0, blocked.removedCount)
        assertTrue(wtDir.exists())

        // Second attempt succeeds when unused
        val ok = executeWorktreeRemovals(
            instructions = listOf(WorktreeRemovalInstruction(item, mode = RemovalMode.FORCE_DISCARD, deleteBranch = true)),
            inUse = { false },
            backgroundDelete = ::deleteTreeSafely,
        )
        assertFalse(ok.hasErrors)
        assertEquals(1, ok.removedCount)
        assertEquals(1, ok.branchesDeletedCount)
        assertFalse(wtDir.exists())
    }

    @Test
    fun `batch safe removal moves worktrees atomically, prunes once, and invokes backgroundDelete`(@TempDir temp: Path) {
        val repo = temp.resolve("repo").createDirectories()
        initRepo(repo)

        val wt1 = temp.resolve("wt-batch-1")
        val wt2 = temp.resolve("wt-batch-2")
        Git.addBranchWorktree(repo, wt1, "feat/batch-1", "main")
        Git.addBranchWorktree(repo, wt2, "feat/batch-2", "main")

        val inputs = WorktreeScanInputs(
            mainRoots = setOf(repo),
            sessions = emptyList(),
            pins = Pins(),
            live = emptyMap(),
            unread = emptySet(),
            openTabSessionIds = emptySet(),
            detachedSessionIds = emptySet(),
            activeRefs = emptyList(),
            openProjectDirs = emptyList(),
        )
        val items = enrichWorktreesProgressive(listWorktreesFast(inputs).items)
        assertEquals(2, items.size)

        val scheduledForDelete = ArrayList<Path>()
        val report = executeWorktreeRemovals(
            instructions = items.map { WorktreeRemovalInstruction(it, mode = RemovalMode.SAFE, deleteBranch = true) },
            inUse = { false },
            backgroundDelete = { moved ->
                scheduledForDelete.add(moved)
                deleteTreeSafely(moved)
            },
        )

        assertFalse(report.hasErrors)
        assertEquals(2, report.removedCount)
        assertEquals(2, report.branchesDeletedCount)
        assertEquals(2, scheduledForDelete.size)
        assertFalse(wt1.exists())
        assertFalse(wt2.exists())
        assertEquals(1, Git.listWorktrees(repo, prune = false).size)
    }
}
