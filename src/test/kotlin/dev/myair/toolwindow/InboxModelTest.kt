package dev.myair.toolwindow

import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Instant
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InboxModelTest {
    private fun session(id: String, cwd: String, time: Long = 1, workDir: String = cwd) =
        ClaudeSession(id, Path.of(cwd), "title $id", Instant.ofEpochMilli(time), emptyList(), emptyList(), workDir = Path.of(workDir))

    private fun live(status: SessionStatus, waitingFor: String? = null) =
        LiveSession(pid = 1, entrypoint = "cli", status = status, waitingFor = waitingFor, since = Instant.EPOCH, cwd = Path.of("/p"), started = Instant.EPOCH)

    @Test
    fun `viewModeFrom migrates legacy foldersMode when viewMode is unset`() {
        assertEquals(SessionsViewMode.PROJECTS, viewModeFrom(null, false))
        assertEquals(SessionsViewMode.FOLDERS, viewModeFrom(null, true))
        assertEquals(SessionsViewMode.INBOX, viewModeFrom("INBOX", true))
        assertEquals(SessionsViewMode.PROJECTS, viewModeFrom("PROJECTS", true))
        assertEquals(SessionsViewMode.FOLDERS, viewModeFrom("INVALID", true))
    }

    @Test
    fun `inboxSections splits sessions into needsYou, inMotion with unread first, openInTabs, and pinned`() {
        val s1 = session("s1", "/a", 10)
        val s2 = session("s2", "/a", 20)
        val s3 = session("s3", "/a", 30)
        val s4 = session("s4", "/a", 40) // open in tab + also pinned -> stays in openInTabs (no duplicate)
        val s5 = session("s5", "/a", 50) // offline + pinned -> pinned
        val s6 = session("s6", "/a", 60) // offline + open in tab -> openInTabs
        val s7 = session("s7", "/a", 70) // live idle + pinned, not open in tab -> pinned
        val live = mapOf(
            "s1" to live(SessionStatus.NEEDS_INPUT, "permission"),
            "s2" to live(SessionStatus.WORKING),
            "s3" to live(SessionStatus.IDLE),
            "s4" to live(SessionStatus.IDLE),
            "s7" to live(SessionStatus.IDLE),
        )
        val sections = inboxSections(
            sessions = listOf(s1, s3, s2, s4, s5, s6, s7),
            live = live,
            unread = setOf("s3"),
            openTabs = setOf("s4", "s6"),
            pinnedIds = setOf("s4", "s5", "s7"),
        )
        assertEquals(listOf("s1"), sections.needsYou.map { it.id })
        assertEquals(listOf("s3", "s2"), sections.inMotion.map { it.id })
        assertEquals(listOf("s4", "s6"), sections.openInTabs.map { it.id })
        assertEquals(listOf("s5", "s7"), sections.pinned.map { it.id })
    }

    @Test
    fun `resolveInboxOrder freezes order while hovering, drops removed items, and counts new needsYou alerts`() {
        val s1 = session("s1", "/a", 10)
        val s2 = session("s2", "/a", 20)
        val s3 = session("s3", "/a", 30)
        val s4 = session("s4", "/a", 40)
        val initial = InboxSections(needsYou = listOf(s1), inMotion = listOf(s2), openInTabs = listOf(s3), pinned = listOf(s4))

        // Background alert promotes s3 into needsYou while pointer hovers; s2 is settled by user.
        val s3Updated = s3.copy(title = "updated s3")
        val fresh = InboxSections(needsYou = listOf(s3Updated, s1), inMotion = emptyList(), openInTabs = emptyList(), pinned = listOf(s4))

        val frozen = resolveInboxOrder(initial, fresh, hovering = true)
        assertEquals(listOf("s1"), frozen.shown.needsYou.map { it.id })
        assertEquals(emptyList(), frozen.shown.inMotion.map { it.id })
        assertEquals(listOf("s3"), frozen.shown.openInTabs.map { it.id })
        assertEquals("updated s3", frozen.shown.openInTabs.single().title)
        assertEquals(listOf("s4"), frozen.shown.pinned.map { it.id })
        assertEquals(fresh, frozen.pending)
        assertEquals(1, frozen.pendingNeedsYou)

        // When pointer leaves, fresh order applies immediately.
        val released = resolveInboxOrder(frozen.shown, fresh, hovering = false)
        assertEquals(listOf("s3", "s1"), released.shown.needsYou.map { it.id })
        assertEquals(emptyList(), released.shown.openInTabs.map { it.id })
        assertEquals(listOf("s4"), released.shown.pinned.map { it.id })
        assertNull(released.pending)
        assertEquals(0, released.pendingNeedsYou)
    }

    @Test
    fun `workspaceChoices deduplicates open, recent and saved paths and filters non-existent dirs`() {
        val existing = setOf(Path.of("/dev/shop").normalize(), Path.of("/dev/air").normalize(), Path.of("/dev/saved").normalize())
        val choices = workspaceChoices(
            openPaths = listOf("/dev/shop"),
            recentPaths = listOf("/dev/shop", "/dev/air", "/dev/gone"),
            savedPaths = listOf("/dev/saved", "/dev/air"),
        ) { it in existing }
        assertEquals(listOf("shop", "air", "saved"), choices.map { it.name })
        assertEquals(listOf(true, false, false), choices.map { it.open })

        // Default (null selected) shows open workspaces only.
        assertEquals(listOf("shop"), visibleWorkspaces(choices, null).map { it.name })
        // Explicit selection keeps chosen subset, including empty.
        assertEquals(listOf("air", "saved"), visibleWorkspaces(choices, setOf(Path.of("/dev/air"), Path.of("/dev/saved"))).map { it.name })
        assertTrue(visibleWorkspaces(choices, emptySet()).isEmpty())
    }

    @Test
    fun `selected workspaces round-trip through PropertiesComponent serialization`() {
        assertNull(parseSelectedWorkspaces(null))
        assertEquals(emptySet(), parseSelectedWorkspaces(""))
        val paths = setOf(Path.of("/dev/shop").normalize(), Path.of("/dev/air").normalize())
        assertEquals(paths, parseSelectedWorkspaces(serializeSelectedWorkspaces(paths)))
    }

    @Test
    fun `workspacesTree groups sessions under most specific worktree without double-counting nested worktrees`() {
        val main = Path.of("/dev/shop").normalize()
        val nestedWt = Path.of("/dev/shop/.worktrees/feat-1").normalize()
        val siblingWt = Path.of("/dev/shop-docs").normalize()
        val nonGit = Path.of("/dev/notes").normalize()

        val ws1 = WorkspaceItem(main, "shop", open = true)
        val ws2 = WorkspaceItem(nonGit, "notes", open = false)
        val wts = listOf(
            WorkspaceWorktree(main, main, "main", isMain = true, created = Instant.EPOCH, gone = false),
            WorkspaceWorktree(main, nestedWt, "feat-1", isMain = false, created = Instant.ofEpochSecond(20), gone = false),
            WorkspaceWorktree(main, siblingWt, "docs", isMain = false, created = Instant.ofEpochSecond(10), gone = false),
        )
        val sMain = session("sMain", "/dev/shop/sub")
        val sNested = session("sNested", "/dev/shop/.worktrees/feat-1")
        val sSibling = session("sSibling", "/dev/shop-docs")
        val sNotes = session("sNotes", "/dev/notes")

        val root = workspacesTree(
            workspaces = listOf(ws1, ws2),
            worktreesOf = { if (it == main) wts else emptyList() },
            sessions = listOf(sMain, sNested, sSibling, sNotes),
            branchOf = { null },
            filter = null,
        )
        assertEquals(2, root.childCount)
        val ws1Node = root.getChildAt(0) as DefaultMutableTreeNode
        assertEquals(3, ws1Node.childCount)
        assertEquals(listOf("sMain"), groupSessions(ws1Node.getChildAt(0) as DefaultMutableTreeNode).map { it.id })
        assertEquals(listOf("sNested"), groupSessions(ws1Node.getChildAt(1) as DefaultMutableTreeNode).map { it.id })
        assertEquals(listOf("sSibling"), groupSessions(ws1Node.getChildAt(2) as DefaultMutableTreeNode).map { it.id })
        assertEquals(3, folderSummary(ws1Node) { null }?.sessions)

        val ws2Node = root.getChildAt(1) as DefaultMutableTreeNode
        assertEquals(listOf("sNotes"), groupSessions(ws2Node).map { it.id })

        // nodeDir and nodeProject resolve worktree path and workspace root respectively.
        val wtPath = TreePath(arrayOf(root, ws1Node, ws1Node.getChildAt(1)))
        assertEquals(nestedWt, nodeDir(wtPath))
        assertEquals(main, nodeProject(wtPath))

        // Filter hides empty worktrees and empty workspaces.
        val filtered = workspacesTree(
            workspaces = listOf(ws1, ws2),
            worktreesOf = { if (it == main) wts else emptyList() },
            sessions = listOf(sMain, sNested, sSibling, sNotes),
            branchOf = { null },
            filter = { it.id == "sNested" },
        )
        assertEquals(1, filtered.childCount)
        val fWs1 = filtered.getChildAt(0) as DefaultMutableTreeNode
        assertEquals(1, fWs1.childCount)
        assertEquals(nestedWt, (fWs1.getChildAt(0) as DefaultMutableTreeNode).userObject.let { (it as WorkspaceWorktree).path })
    }
}
