package dev.myair.worktrees

import dev.myair.actions.BranchFate
import dev.myair.actions.FileChange
import dev.myair.actions.Worktree
import dev.myair.actions.WorktreeLosses
import dev.myair.actions.describeBlockReason
import dev.myair.claude.SessionStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes

class WorktreeInventoryModelTest {

    private val root = Path.of("C:/repo")

    private fun item(
        name: String,
        branch: String? = "feat/$name",
        locked: Boolean = false,
        prunable: String? = null,
        openIde: Path? = null,
        sessions: SessionSummary = SessionSummary(),
        merged: Boolean = false,
        commitsAhead: Int? = 0,
        uncommitted: List<DirtyFileInfo> = emptyList(),
        diskBytes: Long? = 1024L,
        created: Instant? = Instant.parse("2026-10-01T10:00:00Z"),
        detailsLoaded: Boolean = true,
        losses: WorktreeLosses = WorktreeLosses(uncommitted.map { it.change.path }),
        nested: List<Path> = emptyList(),
    ): WorktreeItem = WorktreeItem(
        mainRoot = root,
        tree = Worktree(root.resolve(".claude/worktrees/$name"), branch, locked, prunable),
        created = created,
        isDefaultBranch = false,
        openIdeProject = openIde,
        sessions = sessions,
        details = if (detailsLoaded) WorktreeGitDetails(
            base = "main",
            fate = if (merged) BranchFate(0, BranchFate.Merged("abc123", 42)) else BranchFate(commitsAhead ?: 0, null),
            commitsAhead = commitsAhead,
            isZeroAheadAncestor = commitsAhead == 0,
            uncommitted = uncommitted,
            stashCount = 0,
            diskSizeBytes = diskBytes,
            losses = losses,
            gitError = null,
        ) else null,
        detailsLoaded = detailsLoaded,
        nested = nested,
    )

    private fun sessionInfo(
        id: String,
        live: SessionStatus? = null,
        openTab: Boolean = false,
        pinned: Boolean = false,
        settled: Boolean = false,
        unread: Boolean = false,
    ) = AttachedSessionInfo(
        id = id,
        title = "Session $id",
        lastMessage = Instant.parse("2026-10-02T12:00:00Z"),
        liveStatus = live,
        isOpenTab = openTab,
        isDetached = false,
        isPinned = pinned,
        isSettled = settled,
        isUnread = unread,
        session = null,
    )

    @Test
    fun `merged clean worktree with only settled sessions is SAFE`() {
        val wt = item(
            name = "clean-merged",
            merged = true,
            sessions = SessionSummary(listOf(sessionInfo("s1", settled = true))),
        )
        assertEquals(SafetyVerdict.SAFE, wt.verdict)
        assertTrue(wt.canRemoveCleanly)
        assertFalse(wt.canStashOrForceRemove)
        assertTrue(wt.canDeleteLocalBranch)
    }

    @Test
    fun `merged dirty worktree is REVIEW and offers stash or force remove`() {
        val dirty = DirtyFileInfo(
            FileChange("src/App.kt", FileChange.Kind.MODIFIED, 12, 3, FileChange.Stage.UNCOMMITTED),
            FileImportanceHint.CODE,
        )
        val wt = item(name = "dirty-merged", merged = true, uncommitted = listOf(dirty))
        assertEquals(SafetyVerdict.REVIEW, wt.verdict)
        assertTrue(wt.isMerged)
        assertTrue(wt.isDirty)
        assertFalse(wt.canRemoveCleanly)
        assertTrue(wt.canStashOrForceRemove)
    }

    @Test
    fun `a clean worktree holding commits on no branch or files the main checkout lacks is REVIEW and says why`() {
        val detached = item(name = "detached", branch = null, losses = WorktreeLosses(stranded = 2))
        assertEquals(SafetyVerdict.REVIEW, detached.verdict)
        assertEquals(listOf("2 commits on no branch"), detached.reviewReasons)
        assertTrue(detached.canRemoveCleanly)

        val withNotes = item(name = "notes", merged = true, losses = WorktreeLosses(ignored = listOf(".env")))
        assertEquals(SafetyVerdict.REVIEW, withNotes.verdict)
        assertEquals(listOf("1 ignored file missing or different in the main checkout (.env)"), withNotes.reviewReasons)

        assertEquals(SafetyVerdict.SAFE, item(name = "empty-detached", branch = null).verdict)
        assertEquals(SafetyVerdict.REVIEW, item(name = "gone", branch = null, prunable = "gone", losses = WorktreeLosses(stranded = 1)).verdict)
    }

    @Test
    fun `a worktree holding another worktree is hard-blocked, and the reason names the inner one`() {
        val outer = item(name = "outer", merged = true, nested = listOf(root.resolve(".claude/worktrees/outer/inner")))
        assertEquals(SafetyVerdict.ACTIVE, outer.verdict)
        assertFalse(outer.canRemoveCleanly)
        assertTrue(describeBlockReason(outer.hardBlockReasons.single()).contains("inner"))
    }

    @Test
    fun `clean worktree with unsettled or pinned session is REVIEW`() {
        val wt = item(
            name = "pinned-wt",
            merged = true,
            sessions = SessionSummary(listOf(sessionInfo("s1", pinned = true, settled = false))),
        )
        assertEquals(SafetyVerdict.REVIEW, wt.verdict)
        assertEquals(1, wt.sessions.pinnedCount)
        assertEquals(1, wt.sessions.unsettledCount)
        assertTrue(wt.canRemoveCleanly)
    }

    @Test
    fun `worktree with live session or open IDE window is ACTIVE and hard-blocked`() {
        val liveWt = item(
            name = "live-wt",
            sessions = SessionSummary(listOf(sessionInfo("s1", live = SessionStatus.WORKING))),
        )
        assertEquals(SafetyVerdict.ACTIVE, liveWt.verdict)
        assertTrue(liveWt.isHardBlocked)
        assertFalse(liveWt.canRemoveCleanly)
        assertFalse(liveWt.canStashOrForceRemove)

        val ideWt = item(name = "ide-wt", openIde = root.resolve(".claude/worktrees/ide-wt"))
        assertEquals(SafetyVerdict.ACTIVE, ideWt.verdict)
        assertTrue(ideWt.isHardBlocked)
    }

    @Test
    fun `file importance heuristic separates config noise from source code`() {
        assertEquals(FileImportanceHint.CONFIG_OR_NOISE, classifyFileHint(".claude/settings.local.json"))
        assertEquals(FileImportanceHint.CONFIG_OR_NOISE, classifyFileHint("debug.log"))
        assertEquals(FileImportanceHint.CONFIG_OR_NOISE, classifyFileHint(".env.local", setOf(".env.local")))
        assertEquals(FileImportanceHint.CODE, classifyFileHint("src/main/kotlin/App.kt"))
    }

    @Test
    fun `filter and sort order items predictably`() {
        val safe = item("b-safe", merged = true, diskBytes = 5_000, created = Instant.parse("2026-10-01T00:00:00Z"))
        val review = item("a-review", commitsAhead = 2, diskBytes = 50_000, created = Instant.parse("2026-10-03T00:00:00Z"))
        val active = item("c-active", locked = true, diskBytes = 100, created = Instant.parse("2026-10-02T00:00:00Z"))
        val all = listOf(active, review, safe)

        assertEquals(listOf(safe), filterWorktreeItems(all, null, WorktreeFilter.SAFE, ""))
        assertEquals(listOf(review), filterWorktreeItems(all, null, WorktreeFilter.ALL, "review"))
        assertEquals(listOf(safe, review, active), sortWorktreeItems(all, WorktreeSort.SAFETY))
        assertEquals(listOf(review, safe, active), sortWorktreeItems(all, WorktreeSort.DISK_SIZE))
        assertEquals(listOf(safe, active, review), sortWorktreeItems(all, WorktreeSort.AGE_OLDEST))
    }

    @Test
    fun `formatBytes and computeDiskSizeBytes measure directory contents`(@TempDir temp: Path) {
        assertEquals("512 B", formatBytes(512))
        assertEquals("2 KB", formatBytes(2048))
        assertEquals("1.5 MB", formatBytes(1_572_864))

        val sub = temp.resolve("sub").createDirectories()
        temp.resolve("a.txt").writeBytes(ByteArray(1200))
        sub.resolve("b.txt").writeBytes(ByteArray(800))
        assertEquals(2000L, computeDiskSizeBytes(temp))
    }
}
