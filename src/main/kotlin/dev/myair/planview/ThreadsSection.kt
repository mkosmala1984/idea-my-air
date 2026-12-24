package dev.myair.planview

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.myair.actions.Git
import dev.myair.actions.background
import dev.myair.actions.showChangesVsBase
import dev.myair.editor.NEEDS_INPUT_AMBER
import dev.myair.editor.sessionIcon
import dev.myair.folders.PlanStatus
import dev.myair.folders.PlanTask
import dev.myair.projects.ProjectChange
import dev.myair.projects.ProjectView
import dev.myair.projects.ProjectsService
import dev.myair.projects.SUGGESTED_SHOWN
import dev.myair.projects.ThreadRequest
import dev.myair.projects.ThreadRow
import dev.myair.projects.ThreadStart
import dev.myair.projects.ThreadState
import dev.myair.projects.startPrompt
import dev.myair.projects.threadStart
import dev.myair.reviewview.startReview
import dev.myair.store.ProfileStore
import dev.myair.store.ProjectMemory
import dev.myair.toolwindow.commentLabel
import dev.myair.toolwindow.shortAge
import dev.myair.worktrees.RemovalMode
import dev.myair.worktrees.WorktreeRemovalInstruction
import dev.myair.worktrees.removeWorktreesAsking
import dev.myair.worktrees.worktreeItem
import dev.myair.worktrees.worktreeScanInputs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Color
import java.awt.Component
import java.time.Instant
import javax.swing.JComponent
import javax.swing.JPanel
import kotlin.io.path.isDirectory

/* The cards a plan has while it is a Claude project: its threads and its memory. */

private const val NOTE_CHARS = 140

/** What the Threads and Memory cards show of [view], for [PlanPanel] to tell whether it changed: a working thread's last message is another one all the time. */
internal fun threadsShown(view: ProjectView, now: Instant): Any =
    listOf(view.copy(threads = view.threads.map { it.copy(at = Instant.EPOCH) }), view.threads.map { shortAge(it.at, now) })

/** Pause or Resume, and the settings. */
internal fun PlanPanel.threadsActions(): Array<AnAction> {
    val view = claudeProject?.getOrNull() ?: return emptyArray()
    val pause = if (view.project.paused) action("Resume Project", AllIcons.Actions.Resume) { apply("Resume Project", ProjectChange.Settings { it.copy(paused = false) }) }
    else action("Pause Project", AllIcons.Actions.Pause) { pause(view) }
    return arrayOf(pause, action("Project Settings...", AllIcons.General.Settings) { editSettings(view) })
}

internal fun PlanPanel.threadRows(): List<JComponent> {
    val view = checkNotNull(claudeProject) { "$folderId is no Claude project" }.getOrElse { return listOf(problemLine(it.message ?: it.toString())) }
    val deaf = if (ProjectsService.getInstance().deaf(folderId)) listOf(deafLine()) else emptyList()
    if (view.threads.isEmpty() && view.suggested.isEmpty()) {
        return deaf + noteLine("No threads yet. Ask the coordinator for work, or add tasks to the plan.")
    }
    return deaf + ThreadsPart.entries.flatMap { part ->
        val threads = view.threads.filter { it.view.state.group == part.group }
        val count = if (part.group == null) view.suggested.size else threads.size
        if (count == 0) return@flatMap emptyList()
        val open = folding.open(part)
        val name = JBLabel(part.label).apply { font = JBFont.label().asBold() }
        val head = head(part.id, chevron(open), name, listOf(commentLabel("$count")), label = null)
        listOf(head) + when {
            !open -> emptyList()
            part.group == null -> suggestedRows(view)
            else -> threads.map(::threadRow)
        }
    }
}

private fun PlanPanel.deafLine() = itemRow(
    listOf(JBLabel(AllIcons.General.Warning)),
    commentLabel("Reports do not reach it:").apply { toolTipText = "The coordinator runs without the hook that brings it thread reports, until it is started again" },
    listOf(ActionLink("Restart Coordinator") { restartCoordinator(project, folderId) }),
)

private fun PlanPanel.threadRow(row: ThreadRow): JComponent {
    val record = row.view.record
    val title = SelectableTitle(row.title).apply { toolTipText = listOfNotNull(record.branch, record.cwd.toString()).joinToString(" · ") }
    val diff = action("Show Changes vs Base", AllIcons.Actions.Diff) { showChangesVsBase(project, record.cwd, record.base) }.takeIf { row.view.state == ThreadState.READY }
    val trail = listOf(commentLabel(shortAge(row.at, Instant.now())), buttons(*listOfNotNull(diff, more(*threadMenu(row))).toTypedArray()))
    val head = head(JBLabel(sessionIcon(row.view.live, unread = false)), title, trail, record.task) { openThread(row) }
    val color = when (row.view.state) {
        ThreadState.FAILED -> UIUtil.getErrorForeground()
        ThreadState.NEEDS_INPUT -> NEEDS_INPUT_AMBER
        else -> null
    }
    return withNote(head, row.note, color)
}

/** Opens the thread's session in a tab, attached to its job while that runs. */
private fun PlanPanel.openThread(row: ThreadRow) {
    val session = row.view.record.session?.takeIf { id -> service.listed.any { it.id == id } }
    if (session == null) Messages.showInfoMessage(project, "Thread ${row.view.record.task} has no session yet.", "Open Thread")
    else openSessionById(session)
}

private fun PlanPanel.threadMenu(row: ThreadRow): Array<AnAction> {
    val record = row.view.record
    val task = record.task
    val projects = ProjectsService.getInstance()
    fun noWorktree() = when {
        record.worktree == null -> "It works in ${record.dir}, in no worktree of its own"
        !record.worktree.isDirectory() -> "Its worktree is gone: ${record.worktree}"
        else -> null
    }
    val planTask = planTask(task)
    return arrayOf(
        action("Open Session") { openThread(row) },
        Separator.getInstance(),
        actionUnless("Show Changes vs Base", ::noWorktree) { showChangesVsBase(project, record.cwd, record.base) },
        actionUnless("Start Review", ::noWorktree) {
            startReview(project, checkNotNull(record.branch), record.cwd, folderId, null, ProfileStore.getInstance().byName(record.profile))
        },
        Separator.getInstance(),
        actionUnless(if (record.session == null) "Start Again..." else "Continue in Background...", { if (planTask == null) "Its task was deleted" else startProblem(planTask) }) {
            startAsking(checkNotNull(planTask), if (record.session == null) startPrompt(planTask) else "")
        },
        actionUnless("Stop", { projects.stopProblem(row.view) }) { launched("Stop Thread") { stop(folderId, task) } },
        actionUnless("Resolve", {
            when {
                planTask == null || planTask.status.closed -> "It is resolved"
                row.view.state.works -> "It works: stop it first"
                else -> null
            }
        }) { resolve(row) },
        actionUnless("Remove Worktree...", { if (row.view.runs) "It runs: stop it first" else noWorktree() }) { removeWorktree(row) },
    )
}

/** Sets the thread's task done, as the user took its result, and ends its idle job. */
private fun PlanPanel.resolve(row: ThreadRow) {
    val task = row.view.record.task
    launched("Resolve Thread") {
        if (stopProblem(row.view) == null) stop(folderId, task)
        withContext(Dispatchers.EDT) { change { it.editTask(task) { t -> t.copy(status = PlanStatus.DONE) } } }
    }
}

/** Asks with everything only the worktree holds; the branch stays. */
private fun PlanPanel.removeWorktree(row: ThreadRow) {
    val record = row.view.record
    val worktree = checkNotNull(record.worktree)
    background(project, "Reading worktrees", {
        val main = Git.mainRoot(record.dir)
        main to checkNotNull(Git.listWorktrees(main).firstOrNull { it.path == worktree }) { "git lists no worktree $worktree" }
    }) { (main, tree) ->
        val instruction = WorktreeRemovalInstruction(worktreeItem(main, tree, worktreeScanInputs()), RemovalMode.FORCE_DISCARD, deleteBranch = false, settleSessions = false)
        removeWorktreesAsking(project, listOf(instruction), acceptLosses = true, alwaysAsk = true, stale = {}) {
            service.notifyWorktreesChanged()
            ProjectsService.getInstance().refresh()
        }
    }
}

private fun PlanPanel.suggestedRows(view: ProjectView): List<JComponent> {
    val rows = view.suggested.take(SUGGESTED_SHOWN).map { task ->
        val problem = startProblem(task)
        val start = ActionLink("Start") { start(task, startPrompt(task)) }.apply {
            isEnabled = problem == null
            toolTipText = problem ?: "Start a thread on this task"
        }
        itemRow(listOf(commentLabel(task.id)), SelectableTitle(task.title), listOf(start))
    }
    val more = view.suggested.size - rows.size
    return if (more > 0) rows + noteLine("$more more pending in the milestones below; Start Thread is in a task's menu.") else rows
}

/** What a task's menu offers in a Claude project: a thread for a task without one. */
internal fun PlanPanel.threadActions(task: PlanTask): Array<AnAction> {
    val view = claudeProject?.getOrNull() ?: return emptyArray()
    val thread = view.thread(task.id)
    if (thread != null) return arrayOf(action("Open Thread") { openThread(thread) }, Separator.getInstance())
    return arrayOf(
        actionUnless("Start Thread", { startProblem(task) }) { start(task, startPrompt(task)) },
        actionUnless("Start Thread with Message...", { startProblem(task) }) { startAsking(task, startPrompt(task)) },
        Separator.getInstance(),
    )
}

/** Why the user cannot start or continue the thread of [task] now, null when they can. */
private fun PlanPanel.startProblem(task: PlanTask): String? {
    val view = claudeProject?.getOrNull() ?: return "The project cannot be read"
    val asked = ThreadRequest(startPrompt(task), byUser = true)
    return (threadStart(service.folders.pathOf(folderId), view.project, task, view.threads.map { it.view }, asked) as? ThreadStart.Refused)?.reason
}

private fun PlanPanel.start(task: PlanTask, prompt: String) = launched("Start Thread") { start(folderId, task.id, ThreadRequest(prompt, byUser = true)) }

private fun PlanPanel.startAsking(task: PlanTask, initial: String) {
    val prompt = Messages.showMultilineInputDialog(project, "Message to the thread:", "${task.id} ${task.title}", initial, null, null) ?: return
    start(task, prompt)
}

/** Pausing stops the threads at work, so it asks when any is. */
private fun PlanPanel.pause(view: ProjectView) {
    val working = view.threads.filter { it.view.state.works }
    if (working.isNotEmpty()) {
        val message = "Pausing stops ${working.size} working thread(s): ${working.joinToString { it.view.record.task }}.\nThey keep their sessions, branches and worktrees and can be continued."
        if (Messages.showOkCancelDialog(project, message, "Pause Project", "Pause", "Keep Working", Messages.getQuestionIcon()) != Messages.OK) return
    }
    apply("Pause Project", ProjectChange.Settings { it.copy(paused = true) })
}

private fun PlanPanel.editSettings(view: ProjectView) {
    val settings = ProjectSettingsDialog(project, "Project Settings", view.project, "Save").ask() ?: return
    // Paused is no field of the dialog, and may change while it is open.
    apply("Project Settings", ProjectChange.Settings { settings.copy(paused = it.paused) })
}

private fun PlanPanel.apply(title: String, change: ProjectChange) = launched(title) { apply(folderId, listOf(change)) }

/** Runs [block] off the EDT; what goes wrong is shown under [title]. */
private fun PlanPanel.launched(title: String, block: suspend ProjectsService.() -> Unit) =
    ProjectsService.getInstance().launch({ if (!project.isDisposed) Messages.showErrorDialog(project, it, title) }, block)

private fun PlanPanel.planTask(id: String): PlanTask? = service.folders.find(folderId)?.plan?.tasks()?.firstOrNull { it.id == id }

/** `3 notes`, and how many of the files cannot be read. */
internal fun memorySummary(memory: ProjectMemory): String = listOfNotNull(
    if (memory.notes.size == 1) "1 note" else "${memory.notes.size} notes",
    memory.problems.size.takeIf { it > 0 }?.let { "$it unreadable" },
).joinToString(" · ")

internal fun PlanPanel.memoryRows(): List<JComponent> {
    val memory = checkNotNull(claudeProject) { "$folderId is no Claude project" }.getOrElse { return listOf(problemLine(it.message ?: it.toString())) }.memory
    if (memory.notes.isEmpty() && memory.problems.isEmpty()) {
        return listOf(noteLine("No notes yet. The coordinator and the threads keep here what later threads need to know."))
    }
    val icon = AllIcons.FileTypes.Text
    val notes = memory.notes.map { note ->
        val menu = buttons(more(action("Open") { openNote("${note.name}.md") }, action("Delete...") { deleteNote(note.name) }))
        withNote(head(JBLabel(icon), SelectableTitle(note.name), listOf(menu), null) { openNote("${note.name}.md") }, note.description, null)
    }
    return notes + memory.problems.map { (file, problem) ->
        withNote(head(JBLabel(icon), SelectableTitle(file), emptyList(), null) { openNote(file) }, problem, UIUtil.getErrorForeground())
    }
}

private fun PlanPanel.openNote(fileName: String) = launched("Open Note") {
    val path = noteFile(folderId, fileName)
    val file = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)) { "$path is gone" }
    withContext(Dispatchers.EDT) { if (!project.isDisposed) FileEditorManager.getInstance(project).openFile(file, true) }
}

private fun PlanPanel.deleteNote(name: String) {
    if (Messages.showYesNoDialog(project, "Delete the note \"$name\"? Threads started from now on will not know it.", "Delete Note", Messages.getQuestionIcon()) != Messages.YES) return
    apply("Delete Note", ProjectChange.Forget(name))
}

/** [head] with [note] on a line of its own under the title. */
private fun withNote(head: JComponent, note: String?, color: Color?): JComponent {
    if (note == null) return head
    return JPanel(VerticalLayout(0)).apply {
        isOpaque = false
        add(head)
        add(noteLine(note, color))
    }
}

private fun problemLine(text: String) = noteLine(text, UIUtil.getErrorForeground())

private fun noteLine(text: String, color: Color? = null): JComponent = commentLabel(StringUtil.shortenTextWithEllipsis(text, NOTE_CHARS, 0)).apply {
    color?.let { foreground = it }
    if (text.length > NOTE_CHARS) toolTipText = StringUtil.escapeXmlEntities(text)
    border = JBUI.Borders.empty(0, ID_COLUMN, 3, HEAD_INSET)
    alignmentX = Component.LEFT_ALIGNMENT
}
