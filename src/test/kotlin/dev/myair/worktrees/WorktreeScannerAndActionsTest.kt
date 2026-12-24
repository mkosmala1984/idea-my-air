package dev.myair.worktrees

import dev.myair.actions.Git
import dev.myair.actions.WorktreeLosses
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
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertNull

class WorktreeScannerAndActionsTest {

    private fun initRepo(dir: Path) {
        Git.run(dir, "init", "-b", "main")
        Git.run(dir, "config", "user.email", "test@example.com")
        Git.run(dir, "config", "user.name", "Test")
        dir.resolve("README.md").writeText("hello\n")
        dir.resolve(".gitignore").writeText(".env\n")
        Git.run(dir, "add", ".")
        Git.run(dir, "commit", "-m", "initial")
    }

    /** The worktrees of [repo] as the manager lists them when no session, tab or window uses any. */
    private fun scanned(repo: Path): List<WorktreeItem> = enrichWorktreesProgressive(
        listWorktreesFast(
            WorktreeScanInputs(
                mainRoots = setOf(repo), sessions = emptyList(), pins = Pins(), live = emptyMap(), unread = emptySet(),
                openTabSessionIds = emptySet(), detachedSessionIds = emptySet(), activeRefs = emptyList(), openProjectDirs = emptyList(),
            ),
        ).items,
    )

    private fun remove(vararg instructions: WorktreeRemovalInstruction, inUse: (Path) -> Boolean = { false }) =
        executeWorktreeRemovals(instructions.toList(), inUse, backgroundDelete = ::deleteTreeSafely)

    private fun WorktreeRemovalReport.errorOf(name: String) = outcomes.single { it.item.name == name }.worktreeError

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

        val item = scanned(repo).single()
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

        val item = scanned(repo).single()

        // First attempt blocked by inUse TOCTOU check
        val blocked = executeWorktreeRemovals(
            instructions = listOf(WorktreeRemovalInstruction(item, mode = RemovalMode.FORCE_DISCARD)),
            inUse = { true },
            backgroundDelete = ::deleteTreeSafely,
        )
        assertTrue(blocked.hasErrors)
        assertEquals(0, blocked.removedCount)
        assertTrue(wtDir.exists())

        // Second attempt, unused but without the user's word on the file, names it and removes nothing
        val unasked = remove(WorktreeRemovalInstruction(item, RemovalMode.FORCE_DISCARD))
        assertContains(unasked.errorOf("wt-force")!!, "dirty.txt")
        assertTrue(wtDir.exists())

        val ok = remove(WorktreeRemovalInstruction(item, RemovalMode.FORCE_DISCARD, deleteBranch = true).let { it.copy(accepted = it.lost) })
        assertFalse(ok.hasErrors)
        assertEquals(1, ok.removedCount)
        assertEquals(1, ok.branchesDeletedCount)
        assertFalse(wtDir.exists())
    }

    @Test
    fun `batch safe removal moves worktrees atomically, leaves none on record, and invokes backgroundDelete`(@TempDir temp: Path) {
        val repo = temp.resolve("repo").createDirectories()
        initRepo(repo)

        val wt1 = temp.resolve("wt-batch-1")
        val wt2 = temp.resolve("wt-batch-2")
        Git.addBranchWorktree(repo, wt1, "feat/batch-1", "main")
        Git.addBranchWorktree(repo, wt2, "feat/batch-2", "main")

        val items = scanned(repo)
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
        assertEquals(1, Git.listWorktrees(repo).size)
    }

    @Test
    fun `a batch removes the clean ones and leaves, each with its reason, those changed, locked or taken since the scan`(@TempDir temp: Path) {
        val repo = temp.resolve("repo").createDirectories()
        initRepo(repo)
        val names = listOf("clean-1", "dirty-later", "env-later", "commit-later", "locked-later", "in-use", "clean-2")
        val trees = names.associateWith { name -> temp.resolve(name).also { Git.run(repo, "worktree", "add", "--detach", it.toString()) } }
        val items = scanned(repo)
        assertEquals(names.toSet(), items.mapTo(HashSet()) { it.name })
        assertTrue(items.all { it.verdict == SafetyVerdict.SAFE })

        trees.getValue("dirty-later").resolve("changed.txt").writeText("x")
        trees.getValue("env-later").resolve(".env").writeText("KEY=1")
        Git.run(trees.getValue("commit-later"), "commit", "--allow-empty", "-m", "on no branch")
        Git.run(repo, "worktree", "lock", trees.getValue("locked-later").toString())
        val report = remove(*items.map { WorktreeRemovalInstruction(it) }.toTypedArray(), inUse = { it == trees.getValue("in-use") })

        assertEquals(2, report.removedCount)
        for ((name, reason) in mapOf(
            "dirty-later" to "changed.txt", "env-later" to ".env", "commit-later" to "1 commit on no branch", "locked-later" to "locked", "in-use" to "session is running",
        )) {
            assertContains(report.errorOf(name)!!, reason)
            assertTrue(trees.getValue(name).exists(), name)
        }
        for (name in listOf("clean-1", "clean-2")) {
            assertNull(report.errorOf(name))
            assertFalse(trees.getValue(name).exists(), name)
        }
        assertEquals(names.toSet() - "clean-1" - "clean-2" + "repo", Git.listWorktrees(repo).mapTo(HashSet()) { it.path.fileName.toString() })
    }

    @Test
    fun `the main checkout and a worktree of another repository are refused`(@TempDir temp: Path) {
        val repo = temp.resolve("repo").createDirectories()
        initRepo(repo)
        val other = temp.resolve("other").createDirectories()
        initRepo(other)
        val inputs = WorktreeScanInputs(setOf(repo), emptyList(), Pins(), emptyMap(), emptySet(), emptySet(), emptySet(), emptyList(), emptyList())
        val main = worktreeItem(repo, Git.listWorktrees(repo).single(), inputs)
        val foreign = worktreeItem(repo, Git.listWorktrees(other).single(), inputs)
        val report = remove(WorktreeRemovalInstruction(main, RemovalMode.FORCE_DISCARD), WorktreeRemovalInstruction(foreign, RemovalMode.FORCE_DISCARD))
        assertContains(report.errorOf("repo")!!, "main checkout")
        assertContains(report.errorOf("other")!!, "is not a worktree of")
        assertTrue(repo.resolve("README.md").exists() && other.resolve("README.md").exists())
    }

    @Test
    fun `a stash saves the changes but not what git ignores, so that is asked about too`(@TempDir temp: Path) {
        val repo = temp.resolve("repo").createDirectories()
        initRepo(repo)
        val tree = temp.resolve("wt")
        Git.addBranchWorktree(repo, tree, "topic", "main")
        tree.resolve("README.md").writeText("changed")
        tree.resolve(".env").writeText("KEY=1")
        val item = scanned(repo).single()
        val stash = WorktreeRemovalInstruction(item, RemovalMode.STASH_AND_REMOVE)
        assertEquals(WorktreeLosses(ignored = listOf(".env")), stash.lost)

        assertContains(remove(stash).errorOf("wt")!!, ".env")
        assertEquals("changed", tree.resolve("README.md").readText())
        assertEquals(0, Git.stashCount(repo))

        assertFalse(remove(stash.copy(accepted = stash.lost)).hasErrors)
        assertFalse(tree.exists())
        assertEquals(1, Git.stashCount(repo, "topic"))
    }

    @Test
    fun `a repository lying untracked in a worktree is no part of a stash and keeps the worktree`(@TempDir temp: Path) {
        val repo = temp.resolve("repo").createDirectories()
        initRepo(repo)
        val tree = temp.resolve("wt")
        Git.addBranchWorktree(repo, tree, "topic", "main")
        initRepo(tree.resolve("nested").createDirectories())
        val item = scanned(repo).single()
        assertTrue(item.isDirty)
        assertEquals(listOf("nested/"), item.details!!.losses.uncommitted)
        assertTrue(remove(WorktreeRemovalInstruction(item, RemovalMode.STASH_AND_REMOVE)).hasErrors)
        assertTrue(tree.resolve("nested/README.md").exists())
    }

    @Test
    fun `a missing worktree goes from git's records alone, one with commits on no branch only once they are given up`(@TempDir temp: Path) {
        val repo = temp.resolve("repo").createDirectories()
        initRepo(repo)
        for (name in listOf("gone", "gone-with-commits", "unmounted")) {
            val tree = temp.resolve(name)
            Git.run(repo, "worktree", "add", "--detach", tree.toString())
            if (name == "gone-with-commits") Git.run(tree, "commit", "--allow-empty", "-m", "on no branch")
            deleteTreeSafely(tree)
        }
        val items = scanned(repo).associateBy { it.name }
        assertEquals(SafetyVerdict.SAFE, items.getValue("gone").verdict)
        assertEquals(SafetyVerdict.REVIEW, items.getValue("gone-with-commits").verdict)

        val withCommits = WorktreeRemovalInstruction(items.getValue("gone-with-commits"))
        val first = remove(WorktreeRemovalInstruction(items.getValue("gone")), withCommits)
        assertNull(first.errorOf("gone"))
        assertContains(first.errorOf("gone-with-commits")!!, "1 commit on no branch")
        assertEquals(setOf("repo", "gone-with-commits", "unmounted"), Git.listWorktrees(repo).mapTo(HashSet()) { it.path.fileName.toString() })

        assertFalse(remove(withCommits.copy(accepted = withCommits.lost)).hasErrors)
        assertEquals(setOf("repo", "unmounted"), Git.listWorktrees(repo).mapTo(HashSet()) { it.path.fileName.toString() })
    }

    @Test
    fun `a worktree holding another stays until the inner one is gone`(@TempDir temp: Path) {
        val repo = temp.resolve("repo").createDirectories()
        initRepo(repo)
        val outer = temp.resolve("outer")
        Git.addBranchWorktree(repo, outer, "outer", "main")
        Git.addBranchWorktree(repo, outer.resolve(".claude/worktrees/inner"), "inner", "main")
        val items = scanned(repo).associateBy { it.name }
        assertEquals(SafetyVerdict.ACTIVE, items.getValue("outer").verdict)
        assertContains(remove(WorktreeRemovalInstruction(items.getValue("outer"), RemovalMode.FORCE_DISCARD)).errorOf("outer")!!, "inner")
        assertTrue(outer.resolve(".claude/worktrees/inner/README.md").exists())
    }

    @Test
    fun `a list read minutes ago is read again for the question, one gone from git left as it was`(@TempDir temp: Path) {
        val repo = temp.resolve("repo").createDirectories()
        initRepo(repo)
        for (name in listOf("wt", "removed")) Git.addBranchWorktree(repo, temp.resolve(name), name, "main")
        val old = scanned(repo).sortedByDescending { it.name }
        assertEquals(listOf("wt", "removed"), old.map { it.name })
        temp.resolve("wt/.env").writeText("KEY=1")
        Git.run(repo, "worktree", "lock", temp.resolve("wt").toString())
        Git.run(repo, "worktree", "remove", temp.resolve("removed").toString())

        val (now, gone) = rereadWorktrees(old)
        assertEquals(listOf(".env"), now.details!!.losses.ignored)
        assertTrue(now.tree.locked)
        assertEquals(old.first().diskSizeBytes, now.diskSizeBytes)
        assertContains(remove(WorktreeRemovalInstruction(gone)).errorOf("removed")!!, "is not a worktree of")
    }

    @Test
    fun `the question names every worktree with what is lost, what outlives it and what stays`(@TempDir temp: Path) {
        val repo = temp.resolve("repo").createDirectories()
        initRepo(repo)
        Git.addBranchWorktree(repo, temp.resolve("empty"), "empty", "main")
        Git.addBranchWorktree(repo, temp.resolve("ahead"), "ahead", "main")
        Git.run(temp.resolve("ahead"), "commit", "--allow-empty", "-m", "own")
        Git.run(repo, "worktree", "add", "--detach", temp.resolve("loose").toString())
        Git.run(temp.resolve("loose"), "commit", "--allow-empty", "-m", "on no branch")
        temp.resolve("loose/.env").writeText("KEY=1")
        val items = scanned(repo).associateBy { it.name }.mapValues { (_, item) -> item.copy(details = item.details!!.copy(diskSizeBytes = null)) }
        val all = listOf("empty", "ahead", "loose").map { WorktreeRemovalInstruction(items.getValue(it)) }
        assertEquals(
            RemovalText(
                "Remove 3 worktrees?",
                "1 of 3 will lose what is kept nowhere else.",
                listOf(
                    RemovalRow("loose (detached) in repo", listOf("Lost for good: 1 commit on no branch.", "Lost for good: 1 ignored file missing or different in the main checkout (.env).")),
                    RemovalRow("empty (empty) in repo", emptyList()),
                    RemovalRow("ahead (ahead) in repo", listOf("Branch ahead stays, with 1 unmerged commit.")),
                ),
                listOf("Merged branches deleted: empty."),
            ),
            RemovalQuestion(all, acceptLosses = true).text,
        )
        val kept = RemovalQuestion(all, acceptLosses = false)
        assertFalse(kept.loses)
        assertEquals(listOf("empty", "ahead"), kept.going.map { it.item.name })
        assertEquals("Remove 2 worktrees?", kept.text.headline)
        assertEquals("1 of the 3 chosen will stay.", kept.text.lead)
        assertContains(kept.text.rows.first().notes.single(), "Stays: 1 commit on no branch; 1 ignored file")
    }

    @Test
    fun `a question about a worktree that must stay promises nothing of it`(@TempDir temp: Path) {
        val repo = temp.resolve("repo").createDirectories()
        initRepo(repo)
        Git.addBranchWorktree(repo, temp.resolve("tree"), "tree", "main")
        temp.resolve("tree/new.txt").writeText("x")
        val dirty = scanned(repo).single { it.name == "tree" }
        val question = RemovalQuestion(listOf(WorktreeRemovalInstruction(dirty)), acceptLosses = true)
        assertTrue(question.going.isEmpty())
        assertEquals(
            RemovalText("Nothing to remove: 1 worktree must stay", null, listOf(RemovalRow("tree (tree) in repo", listOf("Stays: 1 uncommitted file.")))),
            question.text,
        )
        val discarded = RemovalQuestion(listOf(WorktreeRemovalInstruction(dirty, RemovalMode.FORCE_DISCARD)), acceptLosses = true)
        assertEquals(listOf("Lost for good: 1 uncommitted file (new.txt)."), discarded.text.rows.single().notes)
        assertContains(discarded.text.after, "Merged branches deleted: tree.")
    }
}
