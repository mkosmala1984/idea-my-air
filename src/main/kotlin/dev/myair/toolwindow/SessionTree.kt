package dev.myair.toolwindow

import dev.myair.actions.Git
import dev.myair.claude.BackgroundTask
import dev.myair.claude.BriefTask
import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import dev.myair.claude.isAtOrUnder
import dev.myair.folders.Folder
import dev.myair.folders.Milestone
import dev.myair.folders.PlanTask
import dev.myair.folders.SessionFolders
import dev.myair.folders.startFolder
import dev.myair.review.blockerCount
import dev.myair.folders.placementProblem
import dev.myair.reviewview.ReviewStart
import dev.myair.store.BranchReview
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import kotlin.io.path.extension
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

/** A file a session's agent wrote or edited; toString() is the node id TreeState keeps the selection by. */
class ChangedFile(val path: Path, val cwd: Path) {
    override fun toString() = path.toString()
}

/** The folder [session] works in now ([ClaudeSession.workDir]), the first of its children; toString() is the TreeState id. */
class WorkDirRow(val session: ClaudeSession) {
    override fun toString() = "workdir ${session.id}"
}

/** A directory [session] may use besides its cwd, below its work dir. */
class AddedDir(val session: ClaudeSession, val path: Path) {
    override fun toString() = "dir ${session.id} $path"
}

/** The [branch] checked out in [dir], the row right below the [WorkDirRow] or [AddedDir] of that directory. */
class BranchRow(val session: ClaudeSession, val dir: Path, val branch: String) {
    override fun toString() = "branch ${session.id} $dir $branch"
}

/** The group of [session]'s brief: its goal and tasks. */
class BriefGroup(val session: ClaudeSession) {
    override fun toString() = "brief ${session.id}"
}

/** The goal of [session]'s brief, the first row of its [BriefGroup]. */
class BriefGoal(val session: ClaudeSession, val text: String) {
    override fun toString() = "goal ${session.id}"
}

/** Task [index] of [session]'s brief, below the goal. */
class BriefTaskRow(val session: ClaudeSession, val index: Int, val task: BriefTask) {
    override fun toString() = "task ${session.id} $index"
}

/** The group of the files [session] wrote that are not outputs ([OUTPUT_EXTENSIONS]); the outputs follow it directly. */
class FilesGroup(val session: ClaudeSession, val count: Int) {
    override fun toString() = "files ${session.id}"
}

/** The group of the agents [session] sent to the background ([BackgroundTask.Kind.AGENT]), [running] of them without an end. */
class AgentsGroup(val session: ClaudeSession, val count: Int, val running: Int) {
    override fun toString() = "agents ${session.id}"
}

/** A background agent of [session], in its [AgentsGroup]. */
class AgentRow(val session: ClaudeSession, val task: BackgroundTask) {
    override fun toString() = "agent ${session.id} ${task.id}"
}

/** A milestone of [folder]'s plan; toString() is the TreeState id. */
class MilestoneRow(val folder: Folder, val milestone: Milestone) {
    override fun toString() = milestone.id
}

/** A task of [folder]'s plan, holding the sessions whose brief names it. */
class PlanTaskRow(val folder: Folder, val task: PlanTask) {
    override fun toString() = task.id
}

/** The last group of plan folder [folder]: its sessions that name no task of the plan. */
class NoTask(val folder: Folder) {
    override fun toString() = "no task ${folder.id}"
}

/** The fixed last folder of Folders mode: every session not filed in a user folder, grouped by project. */
object UnfiledSessions {
    override fun toString() = "sessions"
}

/** The fixed first folder of Folders mode: the sessions with the newest last message (by default [RECENT_COUNT]), wherever they are filed. */
object RecentSessions {
    override fun toString() = "recent"
}

const val RECENT_COUNT = 10

/** The numbers of sessions [RecentSessions] can hold, as View Options offers them. */
val RECENT_COUNTS = listOf(RECENT_COUNT, 20, 50, 100)

/** The group of [folder]'s linked worktrees, after its subfolders: a view, like [RecentSessions], that takes no drop. */
class WorktreesGroup(val folder: Folder) {
    override fun toString() = "worktrees ${folder.id}"
}

/**
 * A linked worktree at [path] of the main checkout [root], with the [branch] checked out there (null when detached), made
 * at [created], [gone] once its folder is; it holds the sessions working in it.
 */
data class WorktreeRow(val path: Path, val root: Path, val branch: String?, val created: Instant, val gone: Boolean) {
    override fun toString() = "worktree $path"
}

/** Projects mode: projects ordered by their most recent session; [sessions] arrive newest first; [branchOf] as [sessionNode] takes it. */
fun projectsTree(sessions: List<ClaudeSession>, branchOf: (Path) -> String?) = node(null, projectNodes(sessions, branchOf))

/**
 * Folders mode: [RecentSessions] first, then the user's folders in their order, each with its subfolders and then its sessions newest first (see
 * [SessionFolders.placeOf]), then [UnfiledSessions] last. [RecentSessions] holds [recentCount] sessions. A plan folder holds, after its subfolders,
 * its milestones with their tasks, each task the sessions whose brief names it, then [NoTask] with its other sessions
 * when there are any. A folder bound to directories [worktreesOf] finds linked worktrees of holds, after its subfolders, a
 * [WorktreesGroup] of them all newest first, each with the sessions whose work dir or cwd lies in it (as text, as
 * [SessionFolders.projectFolder] tells), wherever they are
 * filed, so they show there and in their own place. Sessions filed but absent from [sessions] are not shown. A [filter] keeps the sessions it accepts,
 * the folders, milestones, tasks and worktrees on their path, [RecentSessions] and [UnfiledSessions]; [sessions] arrive newest first;
 * [branchOf] as [sessionNode] takes it.
 */
fun foldersTree(
    structure: SessionFolders, sessions: List<ClaudeSession>, branchOf: (Path) -> String?, worktreesOf: (Path) -> List<WorktreeRow>,
    filter: ((ClaudeSession) -> Boolean)?,
) = foldersTree(structure, sessions, branchOf, worktreesOf, RECENT_COUNT, filter, false)

fun foldersTree(
    structure: SessionFolders, sessions: List<ClaudeSession>, branchOf: (Path) -> String?, worktreesOf: (Path) -> List<WorktreeRow>,
    recentCount: Int, filter: ((ClaudeSession) -> Boolean)?, showSettled: Boolean = false,
): DefaultMutableTreeNode {
    val sessionNode = { session: ClaudeSession -> sessionNode(session, branchOf) }
    val shown = filter?.let(sessions::filter) ?: sessions
    val (tasked, untasked) = shown.partition { structure.taskOf(it) != null }
    val byTask = tasked.groupBy { it.brief!!.planTask!! }
    val places = untasked.groupBy { structure.placeOf(it) }
    fun keep(item: Any, children: List<DefaultMutableTreeNode>) = if (filter != null && children.isEmpty()) null else node(item, children)
    fun planNodes(folder: Folder) = folder.plan!!.milestones.mapNotNull { m ->
        keep(MilestoneRow(folder, m), m.tasks.mapNotNull { t -> keep(PlanTaskRow(folder, t), byTask[t.id].orEmpty().map(sessionNode)) })
    }
    fun worktreesNode(folder: Folder): DefaultMutableTreeNode? {
        val rows = folder.dirs.flatMap { worktreesOf(Path.of(it)) }.sortedByDescending { it.created }
        if (rows.isEmpty()) return null
        return keep(WorktreesGroup(folder), rows.mapNotNull { row ->
            keep(row, shown.filter { listOf(it.workDir, it.cwd).any { dir -> dir.isAtOrUnder(row.path.toString()) } }.map(sessionNode))
        })
    }
    fun folderNode(folder: Folder): DefaultMutableTreeNode? {
        if (!showSettled && folder.plan?.settled == true) return null
        val own = places[folder.id].orEmpty().map(sessionNode)
        val children = folder.folders.mapNotNull(::folderNode) + listOfNotNull(worktreesNode(folder)) +
            if (folder.plan == null) own else planNodes(folder) + listOfNotNull(own.takeIf { it.isNotEmpty() }?.let { node(NoTask(folder), it) })
        return keep(folder, children)
    }
    return node(
        null,
        listOf(node(RecentSessions, shown.take(recentCount).map(sessionNode))) + structure.folders.mapNotNull(::folderNode) +
            node(UnfiledSessions, projectNodes(places[null].orEmpty(), branchOf)),
    )
}

/**
 * Whether [session] works or started in the work tree at [root], by the work trees [heads] reads for its work dir and
 * cwd; a session whose directory [heads] lacks is a bug and throws.
 */
fun inWorkTree(session: ClaudeSession, root: Path, heads: Map<Path, Git.Head?>) =
    listOf(session.workDir, session.cwd).any { heads.getValue(it)?.root == root }

/** What makes a session call for attention, most urgent first. */
enum class Urgency { NEEDS_INPUT, UNREAD, WORKING }

/** A session's [Urgency]: its live status, an idle one only when it has an unread reply; null for none. */
fun urgencyOf(live: LiveSession?, unread: Boolean): Urgency? = when (live?.status) {
    SessionStatus.NEEDS_INPUT -> Urgency.NEEDS_INPUT
    SessionStatus.WORKING -> Urgency.WORKING
    SessionStatus.IDLE -> Urgency.UNREAD.takeIf { unread }
    null -> null
}

/** What a group row shows on its right: how many sessions it holds and the most urgent of them. */
data class FolderSummary(val sessions: Int, val urgent: Urgency?, val blockers: Int = 0)

/**
 * The [FolderSummary] of a group node (folder, project, worktree, recent or unfiled sessions), counting the sessions below it
 * as shown, a session under both its folder and a worktree once; null for a session and its children.
 */
fun folderSummary(node: DefaultMutableTreeNode, blockers: (Folder) -> Int = { 0 }, urgency: (ClaudeSession) -> Urgency?): FolderSummary? = when (node.userObject) {
    is ClaudeSession, is WorkDirRow, is AddedDir, is BranchRow, is BriefGroup, is BriefGoal, is BriefTaskRow, is AgentsGroup, is AgentRow, is FilesGroup, is ChangedFile -> null
    is Folder, is Path, RecentSessions, UnfiledSessions, is MilestoneRow, is PlanTaskRow, is NoTask, is WorktreesGroup, is WorktreeRow, is WorkspaceItem, is WorkspaceWorktree -> {
        val sessions = groupSessions(node).distinctBy { it.id }
        FolderSummary(sessions.size, sessions.mapNotNull(urgency).minOrNull(), (node.userObject as? Folder)?.let(blockers) ?: 0)
    }
    else -> error("Unexpected tree node ${node.userObject}")
}

/** The standing blockers of [folder]'s review ([blockerCount]); null when it is no review folder, 0 when its `review.json` cannot be read. */
fun reviewBlockers(folder: Folder, reviews: Map<String, Result<BranchReview>>): Int? =
    reviews[folder.id]?.let { it.getOrNull()?.let(::blockerCount) ?: 0 }

/** The sessions below [node], not looking inside a session. */
fun groupSessions(node: DefaultMutableTreeNode): List<ClaudeSession> = node.children().toList().flatMap {
    val child = it as DefaultMutableTreeNode
    (child.userObject as? ClaudeSession)?.let(::listOf) ?: groupSessions(child)
}

/** The rows of [paths] as their nodes' ids (toString of the user object) from below the root, for [pathsOf] in a rebuilt tree. */
fun rowKeys(paths: Array<TreePath>?): List<List<String>> =
    paths.orEmpty().map { path -> path.path.drop(1).map { (it as DefaultMutableTreeNode).userObject.toString() } }

/**
 * The paths below [root] that [keys] name, id by id from the root; a row whose path no longer exists yields nothing, never
 * a parent or a sibling (as TreeState's selection does), since a menu action would then act on another row.
 */
fun pathsOf(root: DefaultMutableTreeNode, keys: List<List<String>>): List<TreePath> = keys.mapNotNull { key ->
    key.fold(root as DefaultMutableTreeNode?) { node, id ->
        node?.children()?.asSequence()?.map { it as DefaultMutableTreeNode }?.firstOrNull { it.userObject.toString() == id }
    }?.let { TreePath(it.path) }
}

/** The folder [path] points into, for a new folder or a drop: the nearest user folder above it, none under [UnfiledSessions]. */
fun targetFolder(path: TreePath): String? = path.path.map { (it as DefaultMutableTreeNode).userObject }.filterIsInstance<Folder>().lastOrNull()?.id

/**
 * The directory a session started from the node at [path] runs in: a project row's, or for a folder or a row of its plan
 * the working directory or first bound directory of it or the nearest folder above it having either ([startFolder]); a
 * worktree row's directory, so a session started there keeps its branch; null for any other node.
 */
fun nodeDir(path: TreePath): Path? = when (val item = (path.lastPathComponent as DefaultMutableTreeNode).userObject) {
    is Path -> item
    is WorktreeRow -> item.path
    is WorkspaceItem -> item.path
    is WorkspaceWorktree -> item.path
    is Folder, is MilestoneRow, is PlanTaskRow, is NoTask -> startFolder(path.path.map { (it as DefaultMutableTreeNode).userObject }.filterIsInstance<Folder>())?.startDir?.let(Path::of)
    else -> null
}

/** The project of a session started from the node at [path]: a worktree row's main checkout, as other worktree starts give it, else [nodeDir]. */
fun nodeProject(path: TreePath): Path? = when (val item = (path.lastPathComponent as DefaultMutableTreeNode).userObject) {
    is WorktreeRow -> item.root
    is WorkspaceWorktree -> item.workspace
    else -> nodeDir(path)
}

/**
 * Where New Review starts from the node at [path]: a session's work dir and the branch [branchOf] says is checked out
 * there, in the folder it shows in; a worktree row's branch, in its project's bound folder; for a project row or a folder
 * with a start directory ([nodeDir]) a branch to pick, in that folder or the project's. Null elsewhere, and without a branch.
 */
fun reviewStart(path: TreePath, structure: SessionFolders, branchOf: (ClaudeSession) -> String?): ReviewStart? =
    when (val item = (path.lastPathComponent as DefaultMutableTreeNode).userObject) {
        is ClaudeSession -> branchOf(item)?.let { ReviewStart(item.workDir, it, structure.placeOf(item)) }
        is WorktreeRow -> item.branch?.let { ReviewStart(item.path, it, structure.projectFolder(item.root)?.id) }
        is WorkspaceWorktree -> item.branch?.let { ReviewStart(item.path, it, structure.projectFolder(item.workspace)?.id) }
        is WorkspaceItem -> ReviewStart(item.path, null, structure.projectFolder(item.path)?.id)
        is Path -> ReviewStart(item, null, structure.projectFolder(item)?.id)
        is Folder -> nodeDir(path)?.let { ReviewStart(it, null, item.id) }
        else -> null
    }

/** The directory to open from the node at [path]: a session's own cwd, else [nodeDir]. */
fun openDir(path: TreePath): Path? = ((path.lastPathComponent as DefaultMutableTreeNode).userObject as? ClaudeSession)?.cwd ?: nodeDir(path)

/** A drop as it will happen: the [change], and where the tree shows it: [childIndex] -1 frames [path]'s row, otherwise a line before that child. */
class Drop(val change: (SessionFolders) -> SessionFolders, val path: TreePath, val childIndex: Int)

/**
 * What dropping [dragged] (sessions, one folder, one project from under [UnfiledSessions], one milestone or one task) on
 * the node at [path] does, or null where the drop is refused. A milestone moves among its plan's milestones, before the
 * one it is dropped in front of or after the last; a task into a milestone of its plan, before the task it is dropped in
 * front of or last. A session whose brief names a task stays under it, so it does not move, and no session drops onto a
 * milestone or task, which only a brief puts it under. A plan folder does not go into another, nor a folder where the
 * review folders of [reviews] and canvas folders of [canvases] forbid it ([placementProblem]). [childIndex] is JTree's: -1 drops onto the node, otherwise between its children.
 * Sessions land in the folder of whatever they are dropped on or into, and that folder is what the drop shows; under
 * [UnfiledSessions] they stay there ([SessionFolders.unfile]), whatever their project or brief say. A folder goes into a folder or the top level, before the folder it is dropped in front of, or after the last one;
 * the drop shows that spot, not the pointer's, since [RecentSessions] always comes before the folders and [UnfiledSessions] after them. Nothing drops on or into [RecentSessions] or a [WorktreesGroup]. A project
 * lands the same way, as a new folder named after its directory and bound to it.
 */
fun dropChange(structure: SessionFolders, reviews: Set<String>, dragged: List<Any>, path: TreePath, childIndex: Int, canvases: Set<String> = emptySet(), bots: Set<String> = emptySet()): Drop? {
    val target = path.lastPathComponent as DefaultMutableTreeNode
    // Recent sessions and worktrees are views of the others: nothing is filed into them.
    if (path.path.any { (it as DefaultMutableTreeNode).userObject.let { item -> item == RecentSessions || item is WorktreesGroup } }) return null
    when (val row = dragged.singleOrNull()) {
        is MilestoneRow -> return milestoneDrop(structure, row, target, path, childIndex)
        is PlanTaskRow -> return taskDrop(structure, row, target, path, childIndex)
    }
    val moved = dragged.singleOrNull()?.takeIf { it is Folder || it is Path } ?: run {
        if (target.isRoot || path.path.any { (it as DefaultMutableTreeNode).userObject.let { item -> item is MilestoneRow || item is PlanTaskRow } }) return null
        if (dragged.any { structure.taskOf(it as ClaudeSession) != null }) return null
        val folderId = targetFolder(path)
        val home = generateSequence(path) { it.parentPath }
            .first { (it.lastPathComponent as DefaultMutableTreeNode).userObject.let { item -> item is Folder || item == UnfiledSessions } }
        return Drop({ dragged.fold(it) { folders, session -> (session as ClaudeSession).id.let { id -> if (folderId == null) folders.unfile(id) else folders.assign(id, folderId) } } }, home, -1)
    }
    val parentId = when (val item = target.userObject) {
        null -> null
        is Folder -> item.id
        else -> return null
    }
    val place: (Int) -> (SessionFolders) -> SessionFolders = when (moved) {
        is Folder -> {
            val current = structure.find(moved.id) ?: return null
            if (current.subtree().any { it.id == parentId } || structure.nameTaken(parentId, moved.name, except = moved.id) || !structure.canHold(parentId, current) ||
                placementProblem(structure, structure.moveFolder(moved.id, parentId, 0), reviews, canvases, bots = bots) != null) return null
            { index -> { it.moveFolder(moved.id, parentId, index) } }
        }
        else -> {
            val project = moved as Path
            val name = projectName(project)
            if (structure.projectFolder(project) != null || structure.nameTaken(parentId, name)) return null
            // Created last among its siblings, where moveFolder counts it after every index the tree can give.
            { index -> { UUID.randomUUID().toString().let { id -> it.createFolder(parentId, id, name, listOf(project.toString())).moveFolder(id, parentId, index) } } }
        }
    }
    val siblings = structure.children(parentId)
    if (childIndex < 0) return Drop(place(siblings.size), path, -1)
    // A position in the tree, which a filter may have thinned, becomes the index of the folder it lands before.
    val items = target.children().toList().map { (it as DefaultMutableTreeNode).userObject }
    // Above the fixed first row means first among the folders, which the line shows below it.
    if (items.getOrNull(childIndex) == RecentSessions) return Drop(place(0), path, childIndex + 1)
    val before = items.getOrNull(childIndex) as? Folder
    if (before != null) return Drop(place(siblings.indexOfFirst { f -> f.id == before.id }), path, childIndex)
    val afterFolders = maxOf(items.indexOfLast { it is Folder }, items.indexOf(RecentSessions)) + 1
    return Drop(place(siblings.size), path, afterFolders)
}

/** A milestone dropped between the children of its plan folder's row: the line goes after the last milestone unless it falls before one. */
private fun milestoneDrop(structure: SessionFolders, row: MilestoneRow, target: DefaultMutableTreeNode, path: TreePath, childIndex: Int): Drop? {
    if ((target.userObject as? Folder)?.id != row.folder.id || childIndex < 0) return null
    val milestones = structure.find(row.folder.id)?.plan?.milestones ?: return null
    val current = milestones.indexOfFirst { it.id == row.milestone.id }.takeIf { it >= 0 } ?: return null
    val items = target.children().toList().map { (it as DefaultMutableTreeNode).userObject }
    val before = items.getOrNull(childIndex) as? MilestoneRow
    val index = before?.let { b -> milestones.indexOfFirst { it.id == b.milestone.id } } ?: milestones.size
    val line = if (before != null) childIndex else items.indexOfLast { it is MilestoneRow } + 1
    return Drop({ it.moveMilestone(row.milestone.id, if (current < index) index - 1 else index) }, path, line)
}

/** A task dropped onto a milestone of its plan (last there) or before one of its tasks. */
private fun taskDrop(structure: SessionFolders, row: PlanTaskRow, target: DefaultMutableTreeNode, path: TreePath, childIndex: Int): Drop? {
    val milestone = (target.userObject as? MilestoneRow)?.takeIf { it.folder.id == row.folder.id }?.milestone ?: return null
    val tasks = structure.findMilestone(milestone.id)?.second?.tasks ?: return null
    if (structure.findTask(row.task.id) == null) return null
    val items = target.children().toList().map { (it as DefaultMutableTreeNode).userObject }
    val before = if (childIndex < 0) null else items.getOrNull(childIndex) as? PlanTaskRow
    val index = before?.let { b -> tasks.indexOfFirst { it.id == b.task.id } } ?: tasks.size
    val current = tasks.indexOfFirst { it.id == row.task.id }
    return Drop({ it.moveTask(row.task.id, milestone.id, if (current in 0 until index) index - 1 else index) }, path, if (before != null) childIndex else -1)
}

/** The name of the folder a project becomes: its directory's name. */
fun projectName(project: Path) = (project.fileName ?: project).toString()

private fun projectNodes(sessions: List<ClaudeSession>, branchOf: (Path) -> String?) =
    sessions.groupBy { it.cwd }.map { (cwd, group) -> node(cwd, group.map { sessionNode(it, branchOf) }) }

/**
 * A session with, below it, the folder it works in, the directories added to it, each followed by the branch [branchOf]
 * finds checked out there (none outside a repository, on a detached HEAD or before it is read), its brief (goal and
 * tasks) as a group, the files it wrote other than outputs as a group, and its outputs.
 */
internal fun sessionNode(session: ClaudeSession, branchOf: (Path) -> String?): DefaultMutableTreeNode {
    fun branch(dir: Path) = listOfNotNull(branchOf(dir)?.let { node(BranchRow(session, dir, it)) })
    val (outputs, files) = session.changedFiles.partition { it.extension.lowercase() in OUTPUT_EXTENSIONS }
    val brief = session.brief?.let {
        node(BriefGroup(session), listOfNotNull(it.goal?.let { goal -> node(BriefGoal(session, goal)) }) + it.tasks.mapIndexed { i, task -> node(BriefTaskRow(session, i, task)) })
    }
    val agents = session.background.filter { it.kind == BackgroundTask.Kind.AGENT }.sortedWith(BACKGROUND_ORDER).takeIf { it.isNotEmpty() }?.let {
        node(AgentsGroup(session, it.size, it.count { task -> task.end == null }), it.map { task -> node(AgentRow(session, task)) })
    }
    return node(
        session,
        listOf(node(WorkDirRow(session))) + branch(session.workDir) + session.addedDirs.flatMap { listOf(node(AddedDir(session, it))) + branch(it) } +
            listOfNotNull(brief, agents) +
            listOfNotNull(files.takeIf { it.isNotEmpty() }?.let { node(FilesGroup(session, it.size), it.map { f -> node(ChangedFile(f, session.cwd)) }) }) +
            outputs.map { node(ChangedFile(it, session.cwd)) },
    )
}

private fun node(item: Any?, children: List<DefaultMutableTreeNode> = emptyList()) = DefaultMutableTreeNode(item).apply { children.forEach(::add) }
