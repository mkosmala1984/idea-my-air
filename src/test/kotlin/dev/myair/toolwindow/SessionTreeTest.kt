package dev.myair.toolwindow

import dev.myair.actions.Git
import dev.myair.claude.BackgroundTask
import dev.myair.claude.Brief
import dev.myair.claude.BriefTask
import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import dev.myair.claude.TaskStatus
import dev.myair.folders.Folder
import dev.myair.folders.Plan
import dev.myair.folders.SessionFolders
import dev.myair.store.BranchReview
import dev.myair.store.Finding
import dev.myair.store.FindingState
import dev.myair.store.Report
import dev.myair.store.Severity
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Instant
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionTreeTest {
    private fun session(id: String, cwd: String, time: Long) = ClaudeSession(id, Path.of(cwd), "title $id", Instant.ofEpochMilli(time), emptyList(), emptyList())

    private val NO_BRANCH: (Path) -> String? = { null }
    private val NO_WORKTREES: (Path) -> List<WorktreeRow> = { emptyList() }

    // Newest first, as the scanner returns them.
    private val sessions = listOf(session("s3", "/shop", 3), session("s2", "/tf", 2), session("s1", "/shop", 1))

    private val structure = SessionFolders()
        .createFolder(null, "shop", "shop")
        .createFolder("shop", "fix", "fixes")
        .createFolder(null, "empty", "experiments")
        .assign("s1", "shop").assign("s3", "shop").assign("gone", "fix")

    /** The tree as `item(children), item`, so a whole tree compares in one assertion; a session's children only with [sessionChildren]. */
    private fun shape(node: DefaultMutableTreeNode, sessionChildren: Boolean = false): String = node.children().toList().joinToString(", ") { child ->
        (child as DefaultMutableTreeNode).let {
            "${it.userObject}" + if (it.childCount > 0 && (sessionChildren || it.userObject !is ClaudeSession)) "(${shape(it, sessionChildren)})" else ""
        }
    }

    @Test
    fun `filed sessions sit in their folder newest first, the rest under sessions, missing ones are not shown`() {
        val root = foldersTree(structure, sessions, NO_BRANCH, NO_WORKTREES, null)
        assertEquals("recent(s3, s2, s1), shop(fix, s3, s1), empty, sessions(${Path.of("/tf")}(s2))", shape(root))
    }

    @Test
    fun `a session holds its work dir, added directories, brief, files other than outputs as groups, then its outputs`() {
        val briefed = session("s1", "/shop", 1).copy(
            changedFiles = listOf(Path.of("/shop/plan.md"), Path.of("/shop/a.kt"), Path.of("/shop/page.HTML"), Path.of("/shop/b.kt")), addedDirs = listOf(Path.of("/plans")),
            brief = Brief("Migrate", listOf(BriefTask("export", TaskStatus.COMPLETED), BriefTask("map", TaskStatus.IN_PROGRESS))),
        )
        val goalless = session("s2", "/shop", 0).copy(brief = Brief(null, listOf(BriefTask("run", TaskStatus.PENDING))))
        val bare = session("s3", "/shop", 0)
        assertEquals(
            "${Path.of("/shop")}(" +
                "s1(workdir s1, dir s1 ${Path.of("/plans")}, brief s1(goal s1, task s1 0, task s1 1), files s1(${Path.of("/shop/a.kt")}, ${Path.of("/shop/b.kt")}), ${Path.of("/shop/plan.md")}, ${Path.of("/shop/page.HTML")}), " +
                "s2(workdir s2, brief s2(task s2 0)), s3(workdir s3))",
            shape(projectsTree(listOf(briefed, goalless, bare), NO_BRANCH), sessionChildren = true),
        )
    }

    @Test
    fun `a session's background agents follow its brief as a group, the unended ones first in launch order, then the ended ones latest first`() {
        fun task(id: String, kind: BackgroundTask.Kind, started: Long, ended: Long?) = BackgroundTask(
            id, kind, "task $id", Instant.ofEpochMilli(started),
            end = ended?.let { BackgroundTask.End(Instant.ofEpochMilli(it), BackgroundTask.Status.COMPLETED, "") },
        )
        val session = session("s1", "/shop", 1).copy(
            brief = Brief("Migrate", emptyList()),
            background = listOf(
                task("a1", BackgroundTask.Kind.AGENT, 1, 5), task("sh", BackgroundTask.Kind.SHELL, 2, null), task("a2", BackgroundTask.Kind.AGENT, 3, null),
                task("a3", BackgroundTask.Kind.AGENT, 4, 9), task("wf", BackgroundTask.Kind.WORKFLOW, 5, null), task("a4", BackgroundTask.Kind.AGENT, 6, null),
            ),
        )
        val root = projectsTree(listOf(session, session("s2", "/shop", 0)), NO_BRANCH)
        assertEquals(
            "${Path.of("/shop")}(s1(workdir s1, brief s1(goal s1), agents s1(agent s1 a2, agent s1 a4, agent s1 a3, agent s1 a1)), s2(workdir s2))",
            shape(root, sessionChildren = true),
        )
        val group = root.breadthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.single { it.userObject is AgentsGroup }
        assertEquals(4 to 2, (group.userObject as AgentsGroup).let { it.count to it.running })
        assertNull(folderSummary(group) { null })
    }

    @Test
    fun `the work dir and each added directory are followed by the branch checked out there, when there is one`() {
        val (shop, plans, docs) = listOf("/shop", "/plans", "/docs").map(Path::of)
        val session = session("s1", "/shop", 1).copy(addedDirs = listOf(plans, docs))
        val root = projectsTree(listOf(session), mapOf(shop to "main", plans to null, docs to "notes")::getValue)
        assertEquals("$shop(s1(workdir s1, branch s1 $shop main, dir s1 $plans, dir s1 $docs, branch s1 $docs notes))", shape(root, sessionChildren = true))
        assertTrue(root.breadthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.filter { it.userObject is BranchRow }.all { folderSummary(it) { null } == null })
    }

    @Test
    fun `a filter keeps matching sessions and their folders, hides empty folders, and always keeps sessions`() {
        assertEquals("recent(s1), shop(s1), sessions", shape(foldersTree(structure, sessions, NO_BRANCH, NO_WORKTREES) { it.matches("title s1", null) }))
    }

    @Test
    fun `a dropped folder goes before the folder it lands in front of, last above sessions, or last inside a folder`() {
        val root = foldersTree(structure, sessions, NO_BRANCH, NO_WORKTREES, null)
        val shop = TreePath(arrayOf(root, root.getChildAt(1)))
        fun drop(id: String, path: TreePath, childIndex: Int) = dropChange(structure, emptySet(), listOf(structure.find(id)!!), path, childIndex)
        fun names(drop: Drop?, parentId: String?) = drop!!.change(structure).children(parentId).map { it.name }
        assertEquals(listOf("experiments", "shop"), names(drop("shop", TreePath(root), 3), null))
        assertEquals(listOf("experiments", "shop"), names(drop("empty", TreePath(root), 1), null))
        assertEquals(listOf("fixes", "experiments"), names(drop("empty", shop, -1), "shop"))
        assertEquals(listOf("shop", "fixes", "experiments"), names(drop("fix", TreePath(root), 2), null))
        assertNull(drop("shop", shop, -1))
        assertNull(dropChange(structure.createFolder(null, "f2", "fixes"), emptySet(), listOf(structure.find("fix")!!), TreePath(root), 0))
        assertNull(dropChange(structure.createFolder(null, "f2", "Fixes"), emptySet(), listOf(Folder("f2", "Fixes")), shop, -1))
    }

    @Test
    fun `a folder drop that puts a review folder in a review or plan folder, or a plan in a review, is refused`() {
        val s = SessionFolders().createFolder(null, "r", "Review: a").createFolder(null, "r2", "Review: b").createFolder(null, "p", "plan", plan = Plan())
        val root = foldersTree(s, emptyList(), NO_BRANCH, NO_WORKTREES, null)
        fun row(id: String) = TreePath(arrayOf(root, root.children().toList().first { ((it as DefaultMutableTreeNode).userObject as? Folder)?.id == id }))
        fun drop(id: String, onto: String) = dropChange(s, setOf("r", "r2"), listOf(s.find(id)!!), row(onto), -1)
        assertNull(drop("r2", "r"))
        assertNull(drop("r", "p"))
        assertNull(drop("p", "r"))
        // The same drop without review folders is allowed.
        assertEquals(listOf("r2"), dropChange(s, emptySet(), listOf(s.find("r2")!!), row("r"), -1)!!.change(s).children("r").map { it.id })
    }

    @Test
    fun `a folder drop that puts a canvas in a canvas or review, or a plan in a canvas, is refused, a canvas into a plan is not`() {
        val s = SessionFolders().createFolder(null, "c", "Canvas: a").createFolder(null, "c2", "Canvas: b").createFolder(null, "r", "Review: a")
            .createFolder(null, "p", "plan", plan = Plan())
        val root = foldersTree(s, emptyList(), NO_BRANCH, NO_WORKTREES, null)
        fun row(id: String) = TreePath(arrayOf(root, root.children().toList().first { ((it as DefaultMutableTreeNode).userObject as? Folder)?.id == id }))
        fun drop(id: String, onto: String) = dropChange(s, setOf("r"), listOf(s.find(id)!!), row(onto), -1, canvases = setOf("c", "c2"))
        assertNull(drop("c2", "c"))
        assertNull(drop("c", "r"))
        assertNull(drop("p", "c"))
        assertNull(drop("r", "c"))
        assertEquals(listOf("c"), drop("c", "p")!!.change(s).children("p").map { it.id })
    }

    @Test
    fun `a folder drop shows where the folder lands, not where the pointer is`() {
        val root = foldersTree(structure, sessions, NO_BRANCH, NO_WORKTREES, null)
        val shop = TreePath(arrayOf(root, root.getChildAt(1)))
        fun drop(path: TreePath, childIndex: Int) = dropChange(structure, emptySet(), listOf(structure.find("empty")!!), path, childIndex)!!
        fun shown(path: TreePath, childIndex: Int) = drop(path, childIndex).let { it.path to it.childIndex }
        // Below `sessions` at the end of the tree: the folder goes last below `recent`, so the line is after the last folder.
        assertEquals(TreePath(root) to 3, shown(TreePath(root), 4))
        assertEquals(TreePath(root) to 3, shown(TreePath(root), 3))
        assertEquals(listOf("shop", "experiments"), drop(TreePath(root), 4).change(structure).children(null).map { it.name })
        // Above `recent`: first among the folders, so the line is below it.
        assertEquals(TreePath(root) to 1, shown(TreePath(root), 0))
        assertEquals(listOf("experiments", "shop"), drop(TreePath(root), 0).change(structure).children(null).map { it.name })
        // Between shop's sessions: the folder goes after shop's last subfolder.
        assertEquals(shop to 1, shown(shop, 2))
        assertEquals(shop to -1, shown(shop, -1))
    }

    @Test
    fun `dropped sessions are filed in the folder they land on, shown as that folder, refused between top-level rows`() {
        val root = foldersTree(structure, sessions, NO_BRANCH, NO_WORKTREES, null)
        val dragged = listOf(sessions[1], sessions[2])
        val shop = TreePath(arrayOf(root, root.getChildAt(1)))
        val onSession = dropChange(structure, emptySet(), dragged, shop.pathByAddingChild(root.getChildAt(1).getChildAt(1)), -1)!!
        assertEquals(listOf("shop", "shop"), dragged.map { onSession.change(structure).folderOf(it.id) })
        assertEquals(shop to -1, onSession.path to onSession.childIndex)
        val unfiled = TreePath(arrayOf(root, root.getChildAt(3)))
        val underSessions = dropChange(structure, emptySet(), dragged, unfiled.pathByAddingChild(root.getChildAt(3).getChildAt(0)), 0)!!
        assertEquals(listOf(null, null), dragged.map { underSessions.change(structure).folderOf(it.id) })
        assertEquals(unfiled to -1, underSessions.path to underSessions.childIndex)
        assertNull(dropChange(structure, emptySet(), dragged, TreePath(root), 1))
    }

    @Test
    fun `a selected folder or session points into its folder, and into none under sessions`() {
        val root = foldersTree(structure, sessions, NO_BRANCH, NO_WORKTREES, null)
        fun pathTo(vararg indices: Int) = TreePath(indices.fold(listOf(root)) { nodes, i -> nodes + nodes.last().getChildAt(i) as DefaultMutableTreeNode }.toTypedArray())
        assertEquals("fix", targetFolder(pathTo(1, 0)))
        assertEquals("shop", targetFolder(pathTo(1, 1)))
        assertEquals("empty", targetFolder(pathTo(2)))
        assertNull(targetFolder(pathTo(3, 0, 0)))
    }

    @Test
    fun `a project row and a folder in a bound project give a directory for a new session, other nodes none`() {
        val bound = structure.createFolder("empty", "p", "shop", dirs = listOf(Path.of("/shop").toString())).createFolder("p", "sub", "sub")
        val root = foldersTree(bound, sessions, NO_BRANCH, NO_WORKTREES, null)
        fun pathTo(vararg indices: Int) = TreePath(indices.fold(listOf(root)) { nodes, i -> nodes + nodes.last().getChildAt(i) as DefaultMutableTreeNode }.toTypedArray())
        assertEquals("recent(s3, s2, s1), shop(fix, s3, s1), empty(p(sub)), sessions(${Path.of("/tf")}(s2))", shape(root))
        assertEquals(Path.of("/shop"), nodeDir(pathTo(2, 0)))
        assertEquals(Path.of("/shop"), nodeDir(pathTo(2, 0, 0)))
        assertEquals(Path.of("/tf"), nodeDir(pathTo(3, 0)))
        assertNull(nodeDir(pathTo(1)))
        assertNull(nodeDir(pathTo(1, 1)))
        assertNull(nodeDir(pathTo(2)))
        assertNull(nodeDir(pathTo(0)))
        assertNull(nodeDir(pathTo(0, 0)))
        assertNull(nodeDir(pathTo(3)))
        assertNull(nodeDir(pathTo(3, 0, 0)))
        val projects = projectsTree(sessions, NO_BRANCH)
        assertEquals(Path.of("/shop"), nodeDir(TreePath(arrayOf(projects, projects.getChildAt(0)))))
    }

    @Test
    fun `a folder's working directory gives the directory below it, a nearer one or binding winning, kept though missing`() {
        val work = Path.of("/work").toString()
        val bound = structure.setWorkdir("empty", work).createFolder("empty", "p", "shop", dirs = listOf(Path.of("/shop").toString())).createFolder("p", "sub", "sub")
        fun dirs(folders: SessionFolders): (IntArray) -> Path? {
            val root = foldersTree(folders, sessions, NO_BRANCH, NO_WORKTREES, null)
            return { indices -> nodeDir(TreePath(indices.fold(listOf(root)) { nodes, i -> nodes + nodes.last().getChildAt(i) as DefaultMutableTreeNode }.toTypedArray())) }
        }
        assertEquals(Path.of("/work"), dirs(bound)(intArrayOf(2)))
        assertEquals(Path.of("/shop"), dirs(bound)(intArrayOf(2, 0)))
        assertEquals(Path.of("/shop"), dirs(bound)(intArrayOf(2, 0, 0)))
        val worked = bound.setWorkdir("p", Path.of("/gone").toString())
        assertEquals(Path.of("/gone"), dirs(worked)(intArrayOf(2, 0, 0)))
        val planned = structure.setWorkdir("empty", work).createFolder("empty", "plan", "plan", plan = Plan()).addMilestone("plan", "first")
        val withTask = planned.addTask(planned.find("plan")!!.plan!!.milestones.single().id, "task")
        assertEquals("recent(s3, s2, s1), shop(fix, s3, s1), empty(plan(M1(T2))), sessions(${Path.of("/tf")}(s2))", shape(foldersTree(withTask, sessions, NO_BRANCH, NO_WORKTREES, null)))
        assertEquals(Path.of("/work"), dirs(withTask)(intArrayOf(2, 0, 0, 0)))
    }

    @Test
    fun `a selected row is found again in a rebuilt tree by its ids, a row gone is not replaced by a sibling or its parent`() {
        val planned = structure.setWorkdir("empty", Path.of("/work").toString()).createFolder("empty", "plan", "plan", plan = Plan()).addMilestone("plan", "first")
        val withTasks = planned.addTask("M1", "a").addTask("M1", "b")
        val old = foldersTree(withTasks, sessions, NO_BRANCH, NO_WORKTREES, null)
        val m1 = old.getChildAt(2).getChildAt(0).getChildAt(0) as DefaultMutableTreeNode
        val t3 = TreePath((m1.getChildAt(1) as DefaultMutableTreeNode).path)
        val s2 = TreePath((old.getChildAt(0).getChildAt(1) as DefaultMutableTreeNode).path)
        val keys = rowKeys(arrayOf(t3, s2))
        assertEquals(listOf(listOf("empty", "plan", "M1", "T3"), listOf("recent", "s2")), keys)
        // T3's content changes and a task is inserted before it, so its index moves.
        val changed = withTasks.editTask("T3") { it.copy(next = "review") }.addTask("M1", "c", index = 0)
        val found = pathsOf(foldersTree(changed, sessions, NO_BRANCH, NO_WORKTREES, null), keys)
        assertEquals(listOf("T3", "s2"), found.map { "${(it.lastPathComponent as DefaultMutableTreeNode).userObject}" })
        assertEquals(Path.of("/work"), nodeDir(found[0]))
        assertEquals("review", ((found[0].lastPathComponent as DefaultMutableTreeNode).userObject as PlanTaskRow).task.next)
        // T3 deleted: T2 and T4 remain beside it, M1 above it; none is selected instead.
        assertEquals(listOf("s2"), pathsOf(foldersTree(changed.deletePlanItem("T3"), sessions, NO_BRANCH, NO_WORKTREES, null), keys).map { "${(it.lastPathComponent as DefaultMutableTreeNode).userObject}" })
        assertEquals(emptyList(), rowKeys(null))
    }

    @Test
    fun `a session row opens its own cwd, other nodes as for a new session`() {
        val root = foldersTree(structure, sessions, NO_BRANCH, NO_WORKTREES, null)
        fun pathTo(vararg indices: Int) = TreePath(indices.fold(listOf(root)) { nodes, i -> nodes + nodes.last().getChildAt(i) as DefaultMutableTreeNode }.toTypedArray())
        assertEquals(Path.of("/tf"), openDir(pathTo(3, 0, 0)))
        assertEquals(Path.of("/tf"), openDir(pathTo(3, 0)))
        assertNull(openDir(pathTo(1)))
        assertNull(nodeDir(pathTo(3, 0, 0)))
    }

    @Test
    fun `a bound project's folder holds its subfolders, then its sessions filed nowhere else, and leaves sessions`() {
        val bound = structure.createFolder("empty", "p", "shop", dirs = listOf(Path.of("/shop").toString())).createFolder("p", "sub", "sub")
            .assign("s1", null).assign("s4", "sub")
        val all = listOf(session("s4", "/shop", 4)) + sessions
        assertEquals("recent(s4, s3, s2, s1), shop(fix, s3), empty(p(sub(s4), s1)), sessions(${Path.of("/tf")}(s2))", shape(foldersTree(bound, all, NO_BRANCH, NO_WORKTREES, null)))
    }

    @Test
    fun `a project dropped on a folder becomes a folder bound to it, refused where its name is taken or it is bound already`() {
        val root = foldersTree(structure, sessions, NO_BRANCH, NO_WORKTREES, null)
        val empty = TreePath(arrayOf(root, root.getChildAt(2)))
        val tf = Path.of("/tf")
        val dropped = dropChange(structure, emptySet(), listOf(tf), empty, -1)!!.change(structure)
        val folder = dropped.children("empty").single()
        assertEquals("tf" to tf.toString(), folder.name to folder.dirs.single())
        assertEquals(listOf("tf", "shop", "experiments"), dropChange(structure, emptySet(), listOf(tf), TreePath(root), 0)!!.change(structure).children(null).map { it.name })
        assertNull(dropChange(dropped, emptySet(), listOf(tf), TreePath(root), 0))
        assertNull(dropChange(structure, emptySet(), listOf(Path.of("/x/shop")), TreePath(root), 0))
    }

    /** [structure] with shop made a plan folder bound to /shop: M4 holds T5 and T6, M7 none; s3 names T5. */
    private val planned = structure.bind("shop", Path.of("/shop").toString()).addPlan("shop")
        .addMilestone("shop", "Export").addTask("M1", "Fields").addTask("M1", "Checks").addMilestone("shop", "Import")
    private val tasked = listOf(sessions[0].copy(brief = Brief(null, emptyList(), "T2"))) + sessions.drop(1)

    @Test
    fun `a plan folder holds subfolders, milestones with their tasks and sessions, then no task with its other sessions`() {
        assertEquals("recent(s3, s2, s1), shop(fix, M1(T2(s3), T3), M4, no task shop(s1)), empty, sessions(${Path.of("/tf")}(s2))", shape(foldersTree(planned, tasked, NO_BRANCH, NO_WORKTREES, null)))
        // A task wins over filing, and a task deleted lets the session fall back to its folder.
        assertEquals("recent(s3, s2, s1), shop(fix, M1(T3), M4, no task shop(s3, s1)), empty, sessions(${Path.of("/tf")}(s2))", shape(foldersTree(planned.deletePlanItem("T2"), tasked, NO_BRANCH, NO_WORKTREES, null)))
        assertEquals("recent(s3), shop(M1(T2(s3))), sessions", shape(foldersTree(planned, tasked, NO_BRANCH, NO_WORKTREES) { it.matches("s3", null) }))
    }

    @Test
    fun `milestones and tasks drop within their plan, sessions neither onto them nor away from their task`() {
        val root = foldersTree(planned, tasked, NO_BRANCH, NO_WORKTREES, null)
        fun pathTo(vararg indices: Int) = TreePath(indices.fold(listOf(root)) { nodes, i -> nodes + nodes.last().getChildAt(i) as DefaultMutableTreeNode }.toTypedArray())
        fun item(vararg indices: Int) = (pathTo(*indices).lastPathComponent as DefaultMutableTreeNode).userObject
        val shop = pathTo(1)
        val m1 = pathTo(1, 1)
        fun milestones(s: SessionFolders) = s.find("shop")!!.plan!!.milestones.map { m -> m.id + m.tasks.map { it.id } }
        assertEquals(listOf("M4[]", "M1[T2, T3]"), milestones(dropChange(planned, emptySet(), listOf(item(1, 1)), shop, 4)!!.change(planned)))
        assertEquals(listOf("M1[T3, T2]", "M4[]"), milestones(dropChange(planned, emptySet(), listOf(item(1, 1, 0)), m1, -1)!!.change(planned)))
        assertEquals(listOf("M1[T3]", "M4[T2]"), milestones(dropChange(planned, emptySet(), listOf(item(1, 1, 0)), pathTo(1, 2), -1)!!.change(planned)))
        assertNull(dropChange(planned, emptySet(), listOf(item(1, 1)), pathTo(2), -1))
        assertNull(dropChange(planned, emptySet(), listOf(item(1, 1, 0)), shop, 0))
        assertNull(dropChange(planned, emptySet(), listOf(tasked[2]), m1, -1))
        assertNull(dropChange(planned, emptySet(), listOf(tasked[0]), pathTo(2), -1))
        assertEquals("shop", dropChange(planned, emptySet(), listOf(tasked[1]), pathTo(1, 3), -1)!!.change(planned).folderOf("s2"))
        val other = planned.addPlan("empty")
        assertNull(dropChange(other, emptySet(), listOf(other.find("empty")!!), shop, -1))
    }

    @Test
    fun `a session dropped on sessions stays there, a bound project's too`() {
        val bound = structure.createFolder(null, "p", "tf", dirs = listOf(Path.of("/tf").toString()))
        val root = foldersTree(bound, sessions, NO_BRANCH, NO_WORKTREES, null)
        val unfiled = TreePath(arrayOf(root, root.lastChild))
        val dragged = listOf(sessions[0], sessions[1])
        val after = dropChange(bound, emptySet(), dragged, unfiled, -1)!!.change(bound)
        assertEquals(dragged.map { it.id }, after.unfiled)
        assertEquals(listOf(null, null), dragged.map { after.folderOf(it.id) })
        assertEquals(listOf(null, null), dragged.map { after.placeOf(it) })
    }

    @Test
    fun `sessions in a project's worktrees join its bound folder and stay under sessions while it is unbound`() {
        val worktree = Path.of("/tf/.claude/worktrees/a5bbab5e")
        val all = listOf(session("s4", worktree.toString(), 4)) + sessions
        assertEquals("recent(s4, s3, s2, s1), shop(fix, s3, s1), empty, sessions($worktree(s4), ${Path.of("/tf")}(s2))", shape(foldersTree(structure, all, NO_BRANCH, NO_WORKTREES, null)))
        val bound = structure.createFolder(null, "p", "tf", dirs = listOf(Path.of("/tf").toString()))
        val root = foldersTree(bound, all, NO_BRANCH, NO_WORKTREES, null)
        assertEquals("recent(s4, s3, s2, s1), shop(fix, s3, s1), empty, p(s4, s2), sessions", shape(root))
        assertEquals(null, dropChange(bound, emptySet(), listOf(all.first()), TreePath(arrayOf(root, root.lastChild)), -1)!!.change(bound).placeOf(all.first()))
    }

    @Test
    fun `recent holds as many sessions as it is told to`() {
        val many = (20 downTo 1).map { session("n$it", "/shop", it.toLong()) }
        val recent = foldersTree(SessionFolders(), many, NO_BRANCH, NO_WORKTREES, 15, null).getChildAt(0)
        assertEquals(15, recent.childCount)
    }

    @Test
    fun `recent holds the ten newest sessions wherever they are filed, and takes no drop`() {
        val many = (20 downTo 1).map { session("n$it", "/shop", it.toLong()) }
        val root = foldersTree(SessionFolders(), many, NO_BRANCH, NO_WORKTREES, null)
        val recent = root.getChildAt(0) as DefaultMutableTreeNode
        assertEquals(RecentSessions, recent.userObject)
        assertEquals((20 downTo 11).map { "n$it" }, recent.children().toList().map { "${(it as DefaultMutableTreeNode).userObject}" })
        val path = TreePath(arrayOf(root, recent))
        assertNull(dropChange(SessionFolders(), emptySet(), listOf(many[15]), path, -1))
        assertNull(dropChange(SessionFolders(), emptySet(), listOf(many[15]), path.pathByAddingChild(recent.getChildAt(0)), -1))
        assertNull(dropChange(structure, emptySet(), listOf(structure.find("shop")!!), path, -1))
        assertNull(targetFolder(path.pathByAddingChild(recent.getChildAt(0))))
    }

    /** The node whose user object prints as [id]. */
    private fun find(root: DefaultMutableTreeNode, id: String) =
        root.breadthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.first { "${it.userObject}" == id }

    @Test
    fun `a folder counts the sessions below it, subfolders included, and names the most urgent`() {
        val nested = structure.assign("s3", "fix").assign("s2", "fix")
        val urgency = mapOf("s1" to Urgency.WORKING, "s3" to Urgency.NEEDS_INPUT)
        val root = foldersTree(nested, sessions, NO_BRANCH, NO_WORKTREES, null)
        assertEquals(FolderSummary(3, Urgency.NEEDS_INPUT), folderSummary(find(root, "shop")) { urgency[it.id] })
        assertEquals(FolderSummary(2, Urgency.NEEDS_INPUT), folderSummary(find(root, "fix")) { urgency[it.id] })
        assertEquals(FolderSummary(0, null), folderSummary(find(root, "empty")) { urgency[it.id] })
        assertEquals(FolderSummary(3, Urgency.NEEDS_INPUT), folderSummary(find(root, "recent")) { urgency[it.id] })
    }

    @Test
    fun `a session and its children get no summary`() {
        val briefed = session("s1", "/shop", 1).copy(
            changedFiles = listOf(Path.of("/shop/a.kt")), addedDirs = listOf(Path.of("/plans")),
            brief = Brief("Migrate", listOf(BriefTask("export", TaskStatus.COMPLETED))),
        )
        val root = projectsTree(listOf(briefed), NO_BRANCH)
        val nodes = root.breadthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.drop(2)
        // The session, its work dir, added directory, brief group with goal and task, and files group with its file.
        assertEquals(8, nodes.size)
        assertTrue(nodes.all { folderSummary(it) { null } == null })
        assertEquals(FolderSummary(1, null), folderSummary(find(root, "${Path.of("/shop")}")) { null })
    }

    @Test
    fun `a filtered tree counts only the sessions it shows`() {
        val root = foldersTree(structure, sessions, NO_BRANCH, NO_WORKTREES) { it.matches("title s1", null) }
        assertEquals(FolderSummary(1, null), folderSummary(find(root, "shop")) { null })
        assertEquals(FolderSummary(0, null), folderSummary(find(root, "sessions")) { null })
    }

    @Test
    fun `a session is in the work tree it works or started in, by root, not by path`() {
        val main = Path.of("/m")
        val wt = Path.of("/m/.claude/worktrees/w")
        val heads = mapOf(
            main to Git.Head(main, "main"), Path.of("/m/src") to Git.Head(main, "main"),
            wt to Git.Head(wt, "worktree-w"), Path.of("/gone") to null, Path.of("/other") to Git.Head(Path.of("/other"), "main"),
        )
        fun s(cwd: String, workDir: String = cwd) = session("s", cwd, 0).copy(workDir = Path.of(workDir))
        val cases = listOf(
            s("/m", "/m/src") to (true to false),
            s(wt.toString()) to (false to true),
            s("/m", wt.toString()) to (true to true),
            s("/gone") to (false to false),
            s("/other") to (false to false),
        )
        cases.forEach { (session, expected) ->
            assertEquals(expected, inWorkTree(session, main, heads) to inWorkTree(session, wt, heads), "${session.cwd} -> ${session.workDir}")
        }
        assertFailsWith<NoSuchElementException> { inWorkTree(s("/unread"), main, heads) }
    }

    @Test
    fun `the work tree filter leaves out folders without its sessions, as a search does`() {
        val heads = mapOf(Path.of("/shop") to Git.Head(Path.of("/shop"), "main"), Path.of("/tf") to Git.Head(Path.of("/tf"), "main"))
        assertEquals("recent(s3, s1), shop(s3, s1), sessions", shape(foldersTree(structure, sessions, NO_BRANCH, NO_WORKTREES) { inWorkTree(it, Path.of("/shop"), heads) }))
        assertEquals("recent(s2), sessions(${Path.of("/tf")}(s2))", shape(foldersTree(structure, sessions, NO_BRANCH, NO_WORKTREES) { inWorkTree(it, Path.of("/tf"), heads) }))
    }

    @Test
    fun `urgency follows the live status, unread only when idle`() {
        fun live(status: SessionStatus) = LiveSession(1, "cli", status, null, Instant.EPOCH, Path.of("/p"), Instant.EPOCH)
        assertEquals(Urgency.NEEDS_INPUT, urgencyOf(live(SessionStatus.NEEDS_INPUT), unread = true))
        assertEquals(Urgency.WORKING, urgencyOf(live(SessionStatus.WORKING), unread = true))
        assertEquals(Urgency.UNREAD, urgencyOf(live(SessionStatus.IDLE), unread = true))
        assertNull(urgencyOf(live(SessionStatus.IDLE), unread = false))
        assertNull(urgencyOf(null, unread = true))
    }

    private val appX = Path.of("/app/.claude/worktrees/x")
    private val wY = Path.of("/w/y")
    // Sessions in a worktree belong to the main checkout's project, as inProjects makes them.
    private fun inApp(id: String, cwd: Path, time: Long) = session(id, cwd.toString(), time).copy(project = Path.of("/app"))
    private val bySession = listOf(inApp("a1", appX, 2), inApp("a2", Path.of("/app"), 1))
    private val app = SessionFolders().createFolder(null, "app", "app", listOf(Path.of("/app").toString()))
    private val appWorktrees: (Path) -> List<WorktreeRow> = {
        if (it == Path.of("/app")) listOf(WorktreeRow(appX, Path.of("/app"), "feat", Instant.ofEpochMilli(1), false), WorktreeRow(wY, Path.of("/app"), null, Instant.ofEpochMilli(2), false)) else emptyList()
    }

    @Test
    fun `a bound folder lists its worktrees newest first, each with the sessions working in it, which also stay in the folder`() {
        assertEquals("recent(a1, a2), app(worktrees app(worktree $wY, worktree $appX(a1)), a1, a2), sessions", shape(foldersTree(app, bySession, NO_BRANCH, appWorktrees, null)))
    }

    @Test
    fun `a session's work dir in a worktree puts it under that worktree though it started elsewhere`() {
        val moved = listOf(inApp("a2", Path.of("/app"), 1).copy(workDir = wY.resolve("sub")))
        assertEquals("recent(a2), app(worktrees app(worktree $wY(a2), worktree $appX), a2), sessions", shape(foldersTree(app, moved, NO_BRANCH, appWorktrees, null)))
    }

    @Test
    fun `a folder bound to two repositories merges their worktrees newest first`() {
        val two = SessionFolders().createFolder(null, "app", "app", listOf(Path.of("/app").toString(), Path.of("/lib").toString()))
        val lib = Path.of("/l/z")
        val worktrees: (Path) -> List<WorktreeRow> = { if (it == Path.of("/lib")) listOf(WorktreeRow(lib, Path.of("/lib"), "main", Instant.ofEpochMilli(3), false)) else appWorktrees(it) }
        assertEquals("recent(a1, a2), app(worktrees app(worktree $lib, worktree $wY, worktree $appX(a1)), a1, a2), sessions", shape(foldersTree(two, bySession, NO_BRANCH, worktrees, null)))
    }

    @Test
    fun `a filter keeps a worktree only with a matching session`() {
        assertEquals("recent(a2), app(a2), sessions", shape(foldersTree(app, bySession, NO_BRANCH, appWorktrees) { it.matches("title a2", null) }))
        assertEquals("recent(a1), app(worktrees app(worktree $appX(a1)), a1), sessions", shape(foldersTree(app, bySession, NO_BRANCH, appWorktrees) { it.matches("title a1", null) }))
    }

    @Test
    fun `a session shown in its folder and its worktree counts once`() {
        val folder = foldersTree(app, bySession, NO_BRANCH, appWorktrees, null).getChildAt(1) as DefaultMutableTreeNode
        assertEquals(FolderSummary(2, null), folderSummary(folder) { null })
    }

    @Test
    fun `nothing drops into the worktrees group, and a worktree row starts sessions in its directory, of its main checkout's project`() {
        val root = foldersTree(app, bySession, NO_BRANCH, appWorktrees, null)
        val folder = root.getChildAt(1) as DefaultMutableTreeNode
        val group = folder.getChildAt(0) as DefaultMutableTreeNode
        val row = TreePath(arrayOf(root, folder, group, group.getChildAt(1)))
        assertNull(dropChange(app, emptySet(), listOf(bySession[1]), row, -1))
        assertNull(dropChange(app, emptySet(), listOf(bySession[1]), TreePath(arrayOf(root, folder, group)), 0))
        assertEquals(appX, nodeDir(row))
        assertEquals(appX, openDir(row))
        assertEquals(Path.of("/app"), nodeProject(row))
        assertEquals(Path.of("/app"), nodeProject(TreePath(arrayOf(root, folder))))
        assertNull(nodeDir(TreePath(arrayOf(root, folder, group))))
    }

    @Test
    fun `a worktree holds the sessions under it as text, as a bound folder does, so another case is another directory`() {
        val upper = listOf(inApp("a3", Path.of("/APP/.claude/worktrees/x"), 3))
        assertEquals("recent(a3), app(worktrees app(worktree $wY, worktree $appX), a3), sessions", shape(foldersTree(app, upper, NO_BRANCH, appWorktrees, null)))
    }

    @Test
    fun `a review folder shows its standing blockers, a folder that is no review none`() {
        fun finding(id: String, severity: Severity, state: FindingState) =
            Finding(id, "a.kt", "bug", listOf(Report("W1", "a", "c1", 1, severity, "s", "x")), state, "r", "f", "c")
        val review = BranchReview(
            "b", "main", Path.of("E:/d"), null, null, null, null, emptyList(), emptyList(),
            listOf(finding("F1", Severity.blocker, FindingState.open), finding("F2", Severity.blocker, FindingState.accepted), finding("F3", Severity.blocker, FindingState.rejected), finding("F4", Severity.minor, FindingState.open)),
            emptyList(), emptyMap(),
        )
        val reviews = mapOf("rev" to Result.success(review), "bad" to Result.failure(IllegalStateException("x")))
        assertEquals(2, reviewBlockers(Folder("rev", "Review"), reviews))
        assertEquals(0, reviewBlockers(Folder("bad", "Review"), reviews))
        assertNull(reviewBlockers(Folder("other", "Folder"), reviews))
        val root = foldersTree(SessionFolders(listOf(Folder("rev", "Review"))), emptyList(), NO_BRANCH, NO_WORKTREES, null)
        assertEquals(FolderSummary(0, null, 2), folderSummary(find(root, "rev"), { reviewBlockers(it, reviews) ?: 0 }) { null })
    }

    @Test
    fun `a settled plan folder is hidden from the folders tree unless showSettled is true`() {
        val settled = planned.setPlanSettled("shop", true)
        assertEquals("recent(s2), empty, sessions(${Path.of("/tf")}(s2))", shape(foldersTree(settled, tasked.filterNot(settled::inSettledPlan), NO_BRANCH, NO_WORKTREES, RECENT_COUNT, null, showSettled = false)))
        assertEquals("recent(s3, s2, s1), shop(fix, M1(T2(s3), T3), M4, no task shop(s1)), empty, sessions(${Path.of("/tf")}(s2))", shape(foldersTree(settled, tasked, NO_BRANCH, NO_WORKTREES, RECENT_COUNT, null, showSettled = true)))
    }
}
