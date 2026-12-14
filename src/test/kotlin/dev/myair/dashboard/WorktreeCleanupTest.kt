package dev.myair.dashboard

import dev.myair.actions.Git
import dev.myair.actions.Worktree
import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorktreeCleanupTest {
    @TempDir
    lateinit var dir: Path

    private val now = Instant.parse("2026-11-29T10:00:00Z")

    private fun git(repo: Path, vararg args: String): String =
        Git.run(repo, "-c", "user.name=t", "-c", "user.email=t@t", *args).trim()

    private fun initRepo(name: String): Path = dir.resolve(name).createDirectories().also {
        git(it, "init", "-b", "main")
        git(it, "commit", "--allow-empty", "-m", "init")
    }

    private fun addLinkedWorktree(
        repo: Path,
        wtPath: Path,
        branch: String? = null,
        locked: Boolean = false,
    ): Path {
        val args = mutableListOf("worktree", "add")
        if (locked) args += "--lock"
        if (branch != null) {
            args += listOf("-b", branch, wtPath.toString())
        } else {
            args += listOf("--detach", wtPath.toString())
        }
        git(repo, *args.toTypedArray())
        return wtPath
    }

    private fun session(
        id: String,
        cwd: Path,
        workDir: Path = cwd,
        project: Path = cwd,
    ) = ClaudeSession(
        id = id,
        cwd = cwd,
        title = "session $id",
        lastMessage = now,
        changedFiles = emptyList(),
        prompts = emptyList(),
        project = project,
        workDir = workDir,
    )

    private fun live(cwd: Path, status: SessionStatus = SessionStatus.WORKING) =
        LiveSession(
            pid = 42L,
            entrypoint = "cli",
            status = status,
            waitingFor = null,
            since = now,
            cwd = cwd,
            started = now,
        )

    private fun cleanupRow(
        id: String,
        worktree: WorktreeStatus?,
        cwd: Path = worktree?.path ?: dir,
    ) = CleanupRow(
        row = Row(session(id, cwd), emptyList()),
        worktree = worktree,
    )

    @Test
    fun `isPathUnder checks normalized segment prefixes without false sibling matches`() {
        val wt = dir.resolve("wt")
        val wt2 = dir.resolve("wt-2")

        assertTrue(isPathUnder(wt, wt))
        assertTrue(isPathUnder(wt.resolve("sub/file"), wt))
        assertTrue(isPathUnder(wt.resolve("sub/../other"), wt))
        assertTrue(isPathUnder(wt, dir.resolve("sub/../wt")))

        assertFalse(isPathUnder(wt2, wt))
        assertFalse(isPathUnder(wt2.resolve("sub"), wt))
        assertFalse(isPathUnder(dir, wt))
    }

    @Test
    fun `collectMainRoots deduplicates main checkouts from checkouts and worktrees and ignores missing or broken dirs`() {
        val repoA = initRepo("repo-a")
        val repoB = initRepo("repo-b")
        val wtA1 = addLinkedWorktree(repoA, dir.resolve("wt-a1"), "feat/a1")
        val wtA2 = addLinkedWorktree(repoA, repoA.resolve(".claude/worktrees/a2"), "feat/a2")
        val wtB1 = addLinkedWorktree(repoB, dir.resolve("wt-b1"), "feat/b1")

        val plainDir = dir.resolve("plain").createDirectories()
        val missingDir = dir.resolve("missing")
        val regularFile = dir.resolve("file.txt").apply { writeText("hello") }

        val badGitFile = dir.resolve("broken-git-file").createDirectories().apply {
            resolve(".git").writeText("not a valid gitdir pointer\n")
        }
        val danglingGitFile = dir.resolve("dangling-git-file").createDirectories().apply {
            resolve(".git").writeText("gitdir: nowhere\n")
        }
        val missingHeadGitDir = dir.resolve("missing-head").createDirectories().apply {
            resolve(".git").createDirectories()
        }
        val missingCommonDir = dir.resolve("missing-commondir").createDirectories().apply {
            val fakeGitDir = dir.resolve("fake-gitdir").createDirectories()
            fakeGitDir.resolve("HEAD").writeText("ref: refs/heads/main\n")
            resolve(".git").writeText("gitdir: $fakeGitDir\n")
        }

        val collected = collectMainRoots(
            listOf(
                repoA,
                repoA.resolve("src/nested").createDirectories(),
                repoA.resolve("src/.."),
                wtA1,
                wtA1.resolve("deep/sub").createDirectories(),
                wtA2,
                plainDir,
                missingDir,
                regularFile,
                badGitFile,
                danglingGitFile,
                missingHeadGitDir,
                missingCommonDir,
                wtB1,
                repoB,
            ),
        )

        assertEquals(setOf(repoA.normalize(), repoB.normalize()), collected)
    }

    @Test
    fun `scanWorktrees never treats main checkout as removable or orphaned`() {
        val repo = initRepo("repo")
        val mainSession = session("main-session", cwd = repo, workDir = repo.resolve("sub").createDirectories(), project = repo)

        val scanWithoutSession = scanWorktrees(
            mainRoots = setOf(repo),
            sessions = emptyList(),
            settled = emptySet(),
            live = emptyMap(),
            runningDirs = emptyList(),
        )
        assertEquals(emptyMap(), scanWithoutSession.sessionWorktrees)
        assertEquals(emptyList(), scanWithoutSession.orphaned)
        assertEquals(emptyList(), scanWithoutSession.errors)

        val scanWithSession = scanWorktrees(
            mainRoots = setOf(repo),
            sessions = listOf(mainSession),
            settled = emptySet(),
            live = emptyMap(),
            runningDirs = emptyList(),
        )
        assertEquals(emptyMap(), scanWithSession.sessionWorktrees)
        assertEquals(emptyList(), scanWithSession.orphaned)
        assertEquals(emptyList(), scanWithSession.errors)
    }

    @Test
    fun `scanWorktrees detects clean, dirty, and locked orphaned linked worktrees including detached HEAD`() {
        val repo = initRepo("repo")
        val cleanOrphan = addLinkedWorktree(repo, dir.resolve("orphan-clean"), "feat/clean-orphan")
        val dirtyOrphan = addLinkedWorktree(repo, dir.resolve("orphan-dirty"), "feat/dirty-orphan")
        dirtyOrphan.resolve("untracked.txt").writeText("dirty\n")
        val lockedOrphan = addLinkedWorktree(repo, dir.resolve("orphan-locked"), branch = null, locked = true)

        val scan = scanWorktrees(
            mainRoots = setOf(repo),
            sessions = emptyList(),
            settled = emptySet(),
            live = emptyMap(),
            runningDirs = emptyList(),
        )

        assertEquals(emptyList(), scan.errors)
        assertEquals(emptyMap(), scan.sessionWorktrees)

        val byPath = scan.orphaned.associateBy { it.path.normalize() }
        assertEquals(setOf(cleanOrphan.normalize(), dirtyOrphan.normalize(), lockedOrphan.normalize()), byPath.keys)

        val cleanEntry = byPath.getValue(cleanOrphan.normalize())
        assertEquals(OrphanedWorktree(repo, cleanOrphan, "feat/clean-orphan", clean = true, locked = false), cleanEntry)
        assertTrue(cleanEntry.removable)

        val dirtyEntry = byPath.getValue(dirtyOrphan.normalize())
        assertEquals(OrphanedWorktree(repo, dirtyOrphan, "feat/dirty-orphan", clean = false, locked = false), dirtyEntry)
        assertFalse(dirtyEntry.removable)

        val lockedEntry = byPath.getValue(lockedOrphan.normalize())
        assertEquals(OrphanedWorktree(repo, lockedOrphan, null, clean = true, locked = true), lockedEntry)
        assertFalse(lockedEntry.removable)
    }

    @Test
    fun `scanWorktrees distinguishes Eligible vs Ineligible and prevents sibling-prefix collisions`() {
        val repo = initRepo("repo")
        val wt = addLinkedWorktree(repo, dir.resolve("wt"), "feat/wt")
        val wt2 = addLinkedWorktree(repo, dir.resolve("wt-2"), "feat/wt2")
        val wtLocked = addLinkedWorktree(repo, dir.resolve("wt-locked"), "feat/locked", locked = true)
        val wtDirty = addLinkedWorktree(repo, dir.resolve("wt-dirty"), "feat/dirty")
        wtDirty.resolve("edit.txt").writeText("uncommitted\n")
        val wtLive = addLinkedWorktree(repo, dir.resolve("wt-live"), "feat/live")
        val wtRunningDir = addLinkedWorktree(repo, dir.resolve("wt-running"), "feat/running")
        val wtCorrupt = addLinkedWorktree(repo, dir.resolve("wt-corrupt"), "feat/corrupt")

        // Corrupt the linked worktree index so Git.uncommitted throws GitFailure.
        val corruptGitDir = Git.gitDirs(wtCorrupt)!!.first
        corruptGitDir.resolve("index").writeBytes("corrupt-index-bytes".toByteArray())

        // Session in wt-2 should NOT collide with wt; session in wt enters via workDir from mainRoot.
        val sWt = session("s-wt", cwd = repo, workDir = wt.resolve("nested").createDirectories(), project = repo)
        val sWt2 = session("s-wt2", cwd = wt2, project = repo)
        val sLocked = session("s-locked", cwd = wtLocked, project = repo)
        val sDirty = session("s-dirty", cwd = wtDirty, project = repo)
        val sLive = session("s-live", cwd = wtLive, project = repo)
        val sRunning = session("s-running", cwd = wtRunningDir, project = repo)
        val sCorrupt = session("s-corrupt", cwd = wtCorrupt, project = repo)

        val scan = scanWorktrees(
            mainRoots = setOf(repo),
            sessions = listOf(sWt, sWt2, sLocked, sDirty, sLive, sRunning, sCorrupt),
            settled = emptySet(),
            live = mapOf("s-live" to live(wtLive.resolve("sub").createDirectories())),
            runningDirs = listOf(wtRunningDir.resolve("pkg").createDirectories(), wt2.resolve("sub").createDirectories()),
        )

        assertEquals(emptyList(), scan.errors)
        assertEquals(emptyList(), scan.orphaned)

        // wt is clean, unlocked, and not running (even though wt-2 has a running dir).
        assertEquals(
            WorktreeStatus(wt, "feat/wt", repo, WorktreeEligibility.Eligible),
            scan.sessionWorktrees["s-wt"],
        )
        // wt-2 is in-use due to runningDirs entry under wt-2/sub.
        assertEquals(
            WorktreeStatus(wt2, "feat/wt2", repo, WorktreeEligibility.Ineligible("A session is running in this worktree")),
            scan.sessionWorktrees["s-wt2"],
        )
        assertEquals(
            WorktreeStatus(wtLocked, "feat/locked", repo, WorktreeEligibility.Ineligible("Worktree is locked")),
            scan.sessionWorktrees["s-locked"],
        )
        assertEquals(
            WorktreeStatus(wtDirty, "feat/dirty", repo, WorktreeEligibility.Ineligible("Worktree has uncommitted changes")),
            scan.sessionWorktrees["s-dirty"],
        )
        assertEquals(
            WorktreeStatus(wtLive, "feat/live", repo, WorktreeEligibility.Ineligible("A session is running in this worktree")),
            scan.sessionWorktrees["s-live"],
        )
        assertEquals(
            WorktreeStatus(wtRunningDir, "feat/running", repo, WorktreeEligibility.Ineligible("A session is running in this worktree")),
            scan.sessionWorktrees["s-running"],
        )

        val corruptStatus = scan.sessionWorktrees["s-corrupt"]
        assertNotNull(corruptStatus)
        val corruptEligibility = corruptStatus.eligibility
        assertTrue(corruptEligibility is WorktreeEligibility.Ineligible)
        assertTrue(corruptEligibility.reason.isNotBlank())
    }

    @Test
    fun `scanWorktrees marks worktree orphaned only once all sessions using it are settled and not running`() {
        val repo = initRepo("repo")
        val wt = addLinkedWorktree(repo, dir.resolve("wt-lifecycle"), "feat/lifecycle")
        val s1 = session("s1", cwd = wt, project = repo)

        // Unsettled session -> not orphaned, present in sessionWorktrees.
        val activeScan = scanWorktrees(setOf(repo), listOf(s1), settled = emptySet(), emptyMap(), emptyList())
        assertTrue("s1" in activeScan.sessionWorktrees)
        assertEquals(emptyList(), activeScan.orphaned)

        // Settled session, but live process still has cwd in wt -> still NOT orphaned.
        val settledButLiveScan = scanWorktrees(
            setOf(repo),
            listOf(s1),
            settled = setOf("s1"),
            live = mapOf("s1" to live(wt, SessionStatus.IDLE)),
            runningDirs = emptyList(),
        )
        assertFalse("s1" in settledButLiveScan.sessionWorktrees)
        assertEquals(emptyList(), settledButLiveScan.orphaned)

        // Settled session, and external runningDir still inside wt -> still NOT orphaned.
        val settledButRunningDirScan = scanWorktrees(
            setOf(repo),
            listOf(s1),
            settled = setOf("s1"),
            live = emptyMap(),
            runningDirs = listOf(wt.resolve("sub")),
        )
        assertEquals(emptyList(), settledButRunningDirScan.orphaned)

        // Settled and no longer running -> now detected as clean orphaned worktree.
        val orphanedScan = scanWorktrees(setOf(repo), listOf(s1), settled = setOf("s1"), emptyMap(), emptyList())
        assertFalse("s1" in orphanedScan.sessionWorktrees)
        assertEquals(listOf(OrphanedWorktree(repo, wt, "feat/lifecycle", clean = true, locked = false)), orphanedScan.orphaned)
    }

    @Test
    fun `scanWorktrees records git errors for broken mainRoots without aborting remaining repos`() {
        val validRepo = initRepo("valid")
        val orphan = addLinkedWorktree(validRepo, dir.resolve("valid-orphan"), "feat/ok")
        val invalidRoot = dir.resolve("not-a-repo").createDirectories()

        val scan = scanWorktrees(
            mainRoots = setOf(invalidRoot, validRepo),
            sessions = emptyList(),
            settled = emptySet(),
            live = emptyMap(),
            runningDirs = emptyList(),
        )

        assertEquals(1, scan.errors.size)
        assertContains(scan.errors.single(), invalidRoot.toString())
        assertEquals(listOf(OrphanedWorktree(validRepo, orphan, "feat/ok", clean = true, locked = false)), scan.orphaned)
    }

    @Test
    fun `batchRemovalTargets groups multiple cleanable sessions per worktree and skips protected worktrees`() {
        val repo = initRepo("repo")
        val sharedWt = repo.resolve(".claude/worktrees/shared")
        val protectedWt = repo.resolve(".claude/worktrees/protected")
        val dirtyWt = repo.resolve(".claude/worktrees/dirty")
        val siblingWt = repo.resolve(".claude/worktrees/protected-2")

        val sharedStatus = WorktreeStatus(sharedWt, "feat/shared", repo, WorktreeEligibility.Eligible)
        val sharedUnnormalized = WorktreeStatus(sharedWt.resolve("sub/.."), "feat/shared", repo, WorktreeEligibility.Eligible)
        val protectedStatus = WorktreeStatus(protectedWt, "feat/protected", repo, WorktreeEligibility.Eligible)
        val dirtyStatus = WorktreeStatus(dirtyWt, "feat/dirty", repo, WorktreeEligibility.Ineligible("Worktree has uncommitted changes"))
        val siblingStatus = WorktreeStatus(siblingWt, "feat/sibling", repo, WorktreeEligibility.Eligible)

        val rows = listOf(
            cleanupRow("s-shared-1", sharedStatus),
            cleanupRow("s-shared-2", sharedUnnormalized),
            cleanupRow("s-no-wt", null, repo),
            cleanupRow("s-dirty", dirtyStatus),
            cleanupRow("s-protected", protectedStatus),
            cleanupRow("s-sibling", siblingStatus),
        )

        // Protected sessions: one inside protectedWt/sub, one in repo main checkout (must NOT block nested worktrees!).
        val targets = batchRemovalTargets(
            rows = rows,
            protectedSessionDirs = listOf(
                repo,
                protectedWt.resolve("nested"),
            ),
        )

        assertEquals(
            listOf(
                RemovalTarget(repo.normalize(), Worktree(sharedWt.normalize(), "feat/shared", locked = false), listOf("s-shared-1", "s-shared-2")),
                RemovalTarget(repo.normalize(), Worktree(siblingWt.normalize(), "feat/sibling", locked = false), listOf("s-sibling")),
            ),
            targets,
        )
    }

    @Test
    fun `removeWorktreesBatch removes clean linked worktrees from disk via real git`() {
        val repo = initRepo("repo")
        val wt1 = addLinkedWorktree(repo, dir.resolve("wt-clean-1"), "feat/one")
        val wt2 = addLinkedWorktree(repo, dir.resolve("wt-clean-2"), branch = null)

        val scan = scanWorktrees(
            mainRoots = setOf(repo),
            sessions = listOf(session("s1", wt1), session("s2", wt2)),
            settled = emptySet(),
            live = emptyMap(),
            runningDirs = emptyList(),
        )
        val rows = listOf(
            cleanupRow("s1", scan.sessionWorktrees["s1"], wt1),
            cleanupRow("s2", scan.sessionWorktrees["s2"], wt2),
        )
        val targets = batchRemovalTargets(rows, emptyList())
        val outcomes = removeWorktreesBatch(targets) { false }

        assertEquals(2, outcomes.size)
        assertTrue(outcomes.all { it.error == null })
        assertFalse(wt1.exists())
        assertFalse(wt2.exists())
        assertEquals(listOf(repo.normalize()), Git.worktrees(repo).map { it.path.normalize() })
    }

    @Test
    fun `removeWorktreesBatch mixes clean, post-scan dirty, locked, and in-use trees without aborting safe removals`() {
        val repo = initRepo("repo")
        val clean1 = addLinkedWorktree(repo, dir.resolve("clean-1"), "feat/clean-1")
        val dirtyAfterScan = addLinkedWorktree(repo, dir.resolve("dirty-later"), "feat/dirty-later")
        val lockedAfterScan = addLinkedWorktree(repo, dir.resolve("locked-later"), "feat/locked-later")
        val inUseTree = addLinkedWorktree(repo, dir.resolve("in-use"), "feat/in-use")
        val clean2 = addLinkedWorktree(repo, dir.resolve("clean-2"), "feat/clean-2")

        val sessions = listOf(
            session("s-clean-1", clean1),
            session("s-dirty", dirtyAfterScan),
            session("s-locked", lockedAfterScan),
            session("s-in-use", inUseTree),
            session("s-clean-2", clean2),
        )
        val scan = scanWorktrees(setOf(repo), sessions, emptySet(), emptyMap(), emptyList())
        val targets = batchRemovalTargets(
            sessions.map { cleanupRow(it.id, scan.sessionWorktrees[it.id], it.cwd) },
            emptyList(),
        )
        assertEquals(5, targets.size)

        // Mutate state between scan and execution: dirty one, lock one, and report one as running inUse.
        dirtyAfterScan.resolve("changed.txt").writeText("uncommitted after scan\n")
        git(repo, "worktree", "lock", lockedAfterScan.toString())

        val outcomes = removeWorktreesBatch(targets) { tree -> isPathUnder(inUseTree, tree) }
        assertEquals(5, outcomes.size)

        val bySession = outcomes.associateBy { it.target.sessionIds.single() }
        assertNull(bySession.getValue("s-clean-1").error)
        assertNull(bySession.getValue("s-clean-2").error)
        assertFalse(clean1.exists())
        assertFalse(clean2.exists())

        val dirtyError = bySession.getValue("s-dirty").error
        assertNotNull(dirtyError)
        assertContains(dirtyError, "uncommitted")
        assertTrue(dirtyAfterScan.exists())

        val lockedError = bySession.getValue("s-locked").error
        assertNotNull(lockedError)
        assertTrue(lockedAfterScan.exists())

        val inUseError = bySession.getValue("s-in-use").error
        assertNotNull(inUseError)
        assertContains(inUseError, "session is running")
        assertTrue(inUseTree.exists())

        // Also verify direct RemovalTarget with locked = true reports "locked" safely.
        val lockedTarget = RemovalTarget(repo, Worktree(lockedAfterScan, "feat/locked-later", locked = true), listOf("s-locked"))
        val lockedOutcome = removeWorktreesBatch(listOf(lockedTarget)) { false }.single()
        val directLockedError = lockedOutcome.error
        assertNotNull(directLockedError)
        assertContains(directLockedError, "locked")
        assertTrue(lockedAfterScan.exists())

        // Also verify a target pointing to the main checkout is refused safely without touching the repo.
        val mainTarget = RemovalTarget(repo, Worktree(repo, "main", locked = false), listOf("s-main"))
        val mainOutcome = removeWorktreesBatch(listOf(mainTarget)) { false }.single()
        val mainError = mainOutcome.error
        assertNotNull(mainError)
        assertContains(mainError, "main checkout")
        assertTrue(repo.exists())

        val remainingPaths = Git.worktrees(repo).map { it.path.normalize() }.toSet()
        assertEquals(
            setOf(repo.normalize(), dirtyAfterScan.normalize(), lockedAfterScan.normalize(), inUseTree.normalize()),
            remainingPaths,
        )
    }

    @Test
    fun `withoutWorktrees prunes removed orphaned and session worktrees immediately using normalized paths`() {
        val repo = dir.resolve("repo")
        val wt1 = dir.resolve("wt-1")
        val wt2 = dir.resolve("wt-2")
        val wt3 = dir.resolve("wt-3")

        val scan = WorktreeScan(
            sessionWorktrees = mapOf(
                "s1" to WorktreeStatus(wt1, "feat/1", repo, WorktreeEligibility.Eligible),
                "s2" to WorktreeStatus(wt2, "feat/2", repo, WorktreeEligibility.Eligible),
            ),
            orphaned = listOf(
                OrphanedWorktree(repo, wt2, "feat/2", clean = true, locked = false),
                OrphanedWorktree(repo, wt3, "feat/3", clean = true, locked = false),
            ),
            errors = listOf("some error"),
        )

        val pruned = scan.withoutWorktrees(listOf(dir.resolve("sub/../wt-1"), wt2))
        assertEquals(emptyMap(), pruned.sessionWorktrees)
        assertEquals(listOf(OrphanedWorktree(repo, wt3, "feat/3", clean = true, locked = false)), pruned.orphaned)
        assertEquals(listOf("some error"), pruned.errors)
        assertEquals(scan, scan.withoutWorktrees(emptyList()))
    }

    @Test
    fun `removeWorktreesBatch with force removes uncommitted worktrees while still refusing locked, in-use, and main checkout`() {
        val repo = initRepo("repo")
        val dirtyTree = addLinkedWorktree(repo, dir.resolve("wt-dirty"), "feat/dirty")
        dirtyTree.resolve("untracked.txt").writeText("wip\n")

        val lockedDirtyTree = addLinkedWorktree(repo, dir.resolve("wt-locked-dirty"), "feat/locked-dirty", locked = true)
        lockedDirtyTree.resolve("untracked.txt").writeText("wip\n")

        val inUseDirtyTree = addLinkedWorktree(repo, dir.resolve("wt-in-use-dirty"), "feat/in-use-dirty")
        inUseDirtyTree.resolve("untracked.txt").writeText("wip\n")

        val targets = listOf(
            RemovalTarget(repo, Worktree(dirtyTree, "feat/dirty", locked = false), listOf("dirty")),
            RemovalTarget(repo, Worktree(lockedDirtyTree, "feat/locked-dirty", locked = true), listOf("locked")),
            RemovalTarget(repo, Worktree(inUseDirtyTree, "feat/in-use-dirty", locked = false), listOf("in-use")),
            RemovalTarget(repo, Worktree(repo, "main", locked = false), listOf("main")),
        )

        val outcomes = removeWorktreesBatch(targets, force = true) { tree -> isPathUnder(inUseDirtyTree, tree) }
        val byTag = outcomes.associateBy { it.target.sessionIds.single() }

        assertNull(byTag.getValue("dirty").error)
        assertFalse(dirtyTree.exists())

        assertContains(byTag.getValue("locked").error!!, "locked")
        assertTrue(lockedDirtyTree.exists())

        assertContains(byTag.getValue("in-use").error!!, "session is running")
        assertTrue(inUseDirtyTree.exists())

        assertContains(byTag.getValue("main").error!!, "main checkout")
        assertTrue(repo.exists())
    }
}
