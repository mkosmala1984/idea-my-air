package dev.myair.planview

import java.awt.Rectangle
import dev.myair.editor.sessionState
import dev.myair.editor.folderIcon
import dev.myair.editor.SessionState
import dev.myair.editor.PROJECT_ICON
import com.intellij.ui.components.ActionLink
import com.intellij.openapi.application.ApplicationManager
import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.Row
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.GraphicsUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.myair.actions.NewSessionInDirAction
import dev.myair.claude.ClaudeSession
import dev.myair.editor.ClaudeSessionOpener
import dev.myair.editor.NEEDS_INPUT_AMBER
import dev.myair.editor.PlanStart
import dev.myair.editor.SessionPane
import dev.myair.editor.projectBase
import dev.myair.editor.sessionIcon
import dev.myair.folders.ChangeSource
import dev.myair.folders.PlanStatus
import dev.myair.folders.PlanTask
import dev.myair.folders.SessionFolders
import dev.myair.folders.progress
import dev.myair.projects.ProjectsService
import dev.myair.projects.projectSessions
import dev.myair.projects.usageOf
import dev.myair.prompt.Rounded
import dev.myair.service.ClaudeSessionsService
import dev.myair.service.LatestRead
import dev.myair.toolwindow.Chip
import dev.myair.toolwindow.NEEDS_INPUT_TINT
import dev.myair.toolwindow.PaneFont
import dev.myair.toolwindow.Urgency
import dev.myair.toolwindow.commentLabel
import dev.myair.toolwindow.deleteMilestone
import dev.myair.toolwindow.deleteTask
import dev.myair.toolwindow.icon
import dev.myair.toolwindow.shortAge
import dev.myair.toolwindow.shrinkable
import dev.myair.toolwindow.urgencyOf
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.geom.RoundRectangle2D
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.event.DocumentEvent

/**
 * The plan side of a plan tab, in the composer's look: the plan's name and progress, what waits for the user ([attentionOf]),
 * the grey cards of the sections of now ([PlanView.sectionsAbove], [sectionCard]), the tasks' filter, a grey card per
 * milestone listing its tasks one line each, then the cards of the other sections; an open task is a white card with its
 * next step, description and sessions. Each task's actions, status included, are one menu beside its title. Sections,
 * milestones and tasks fold by [Folding]; every text is edited in place ([PlanEdit]).
 * [PlanEditor] hands it each new [PlanView]; it rebuilds only when what it shows changed, keeping an open edit's text component.
 */
class PlanPanel(
    internal val project: Project,
    internal val folderId: String,
    parent: Disposable,
    private val pane: () -> SessionPane? = { null },
    private val managerRuns: () -> Boolean = { false },
    private val managerId: () -> String? = { null },
) : CardPage(parent) {
    internal val service = ClaudeSessionsService.getInstance()
    private var view: PlanView? = null
    /** The Claude project the plan is ([PlanView.project]). */
    internal val claudeProject get() = view?.project
    internal var open: OpenEdit<PlanEdit>? = null
        private set
    /** The open edit's component takes the focus on the next build: it was just opened, or saved and left open empty. */
    private var focusOpen = false
    /** What the project's sessions used; its text is set on every refresh without a rebuild, as it grows all the time while they work. */
    private val usageLabel = commentLabel("")
    /** What the panel was last built from. */
    private var rendered: Any? = null
    internal var folding = Folding()
        private set

    /** Opens or focuses the Claude Code session [sessionId] (exact or unique prefix) in My Air. */
    internal fun openSessionById(sessionId: String) {
        val session = service.listed.firstOrNull { it.id == sessionId } ?: service.listed.singleOrNull { it.id.startsWith(sessionId) }
        if (session != null) ClaudeSessionOpener.open(project, session)
    }
    /** In-progress answers per open question id, preserved across refreshes until sent or the question closes. */
    internal val questionDrafts = mutableMapOf<String, QuestionDraft>()
    private val answerFields = mutableMapOf<String, JBTextField>()
    private var sendAnswersHint: JBLabel? = null
    private var sendAnswersButton: JButton? = null
    private var hideClosed: Boolean
        get() = PropertiesComponent.getInstance().getBoolean(HIDE_CLOSED_KEY)
        set(value) = PropertiesComponent.getInstance().setValue(HIDE_CLOSED_KEY, value)
    private var codeshape: Boolean
        get() = PropertiesComponent.getInstance().getBoolean(CODESHAPE_KEY)
        set(value) = PropertiesComponent.getInstance().setValue(CODESHAPE_KEY, value)
    private var codeshapeContext: CodeshapeContext = CodeshapeContext.EMPTY
    private val branchExecutor = AppExecutorUtil.createBoundedApplicationPoolExecutor("MyAirPlanBranches", 1)
    private val branchReader = LatestRead.onPool<Path, Set<String>>(
        branchExecutor,
        { ModalityState.stateForComponent(this) },
        { dir -> readRepoBranches(dir) },
    ) { _, result ->
        val branches = result.getOrDefault(emptySet())
        if (branches != codeshapeContext.branches) {
            codeshapeContext = CodeshapeContext(branches)
            render()
        }
    }
    private var filterMode: FilterMode = if (hideClosed) FilterMode.OPEN else FilterMode.ALL
    private val filterField = JBTextField(14).apply {
        emptyText.text = "Filter tasks..."
        document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                render(force = true)
            }
        })
    }
    private val currentFilter get() = PlanFilter(filterMode, filterField.text)
    /**
     * The panel holding each section's and milestone's card, by section or milestone id, so a fold swaps that card alone.
     * A holder stays put: [VerticalLayout] keeps its own order and puts a component added again last, whatever its index.
     */
    private val cards = mutableMapOf<String, JPanel>()
    /** The row or card of each task shown, by its id. */
    private val taskRows = mutableMapOf<String, JComponent>()

    fun show(view: PlanView) {
        this.view = view
        refreshBranches()
        render()
    }

    private fun refreshBranches() {
        if (!codeshape) return
        val dir = startDir()
        if (branchReader.asked != dir) branchReader.request(dir)
    }

    override fun render(force: Boolean) {
        val view = view ?: return
        // A task or milestone the manager deleted meanwhile takes its open edit along.
        open = open?.takeIf { it.edit.current(view.plan) != null }
        val openQuestionIds = view.plan.questions.filter { !it.resolved }.map { it.id }.toSet()
        questionDrafts.keys.retainAll(openQuestionIds)
        showUsage(view)
        val sessions = taskSessions(view)
        val now = Instant.now()
        val filter = currentFilter
        val manager = managerId()
        // What the panel shows, not whole sessions: a working session's transcript changes them on every refresh.
        val shown = listOf(view.plan, view.project?.fold({ threadsShown(it, now) }, { it.toString() }), view.folder.name, open?.edit, filter, codeshape, codeshapeContext.branches, managerRuns(), managerState(), FolderMarks.state(folderId), planKind(folderId), ProjectsService.getInstance().deaf(folderId), manager, manager?.let { it in service.pins.sessions }, view.milestones.map { m -> m.tasks.map { t -> t.sessions.map { it.id } } },
            sessions.map { listOf(it.title, service.live[it.id]?.status, it.id in service.unread, shortAge(it.lastMessage, now)) })
        if (!force && shown == rendered && !focusOpen) return
        rendered = shown
        val focused = open?.component?.isFocusOwner == true
        val filterFocused = filterField.isFocusOwner
        val focusedAnswerId = answerFields.entries.firstOrNull { it.value.isFocusOwner }?.key
        answerFields.clear()
        sendAnswersHint = null
        sendAnswersButton = null
        val filteredMilestones = filterMilestones(view.milestones, view.plan, filter, open?.edit?.itemId)
        val content = JPanel(VerticalLayout(JBUI.scale(GAP))).apply {
            isOpaque = false
            // Apart, so a wide line of the progress does not push the title's buttons out of a narrow tab.
            add(JPanel(VerticalLayout(0)).apply { isOpaque = false; add(card { title(view) }); add(card { progress(view) }) })
            attentionOf(view.plan).takeIf { it.isNotEmpty() }?.let { add(attentionCard(it)) }
            cards.clear()
            taskRows.clear()
            fun sections(of: List<Section>) = of.forEach { s -> add(holder(sectionCard(s, view.plan)).also { cards[s.id] = it }) }
            sections(view.sectionsAbove)
            add(card { taskFilter(view) })
            filteredMilestones.forEach { m -> add(holder(milestoneCard(m)).also { cards[m.milestone.id] = it }) }
            add(card { addRow(PlanEdit.NewMilestone, "+ Add milestone") })
            sections(view.sectionsBelow)
        }
        PaneFont.growAll(content)
        removeAll()
        add(content, BorderLayout.NORTH)
        revalidate()
        repaint()
        when {
            open?.component != null && (focused || focusOpen) -> IdeFocusManager.getInstance(project).requestFocus(open!!.component, true)
            filterFocused -> IdeFocusManager.getInstance(project).requestFocus(filterField, true)
            focusedAnswerId != null -> answerFields[focusedAnswerId]?.let { IdeFocusManager.getInstance(project).requestFocus(it, true) }
        }
        focusOpen = false
    }

    private fun milestones() = checkNotNull(view).plan.milestones

    private fun managerState() = managerId()?.let { sessionState(service.live[it]?.status, it in service.unread) } ?: SessionState.OFFLINE

    private fun Panel.title(view: PlanView) {
        row {
            icon(folderIcon(planKind(folderId), FolderMarks.state(folderId)))
            label(view.folder.name).applyToComponent { font = JBFont.h3().asBold() }.shrinkable().resizableColumn()
            if (view.plan.settled) cell(Chip("Settled"))
            actions(pinToggleAction(), more(*listOfNotNull(
                action("Expand All", AllIcons.Actions.Expandall) { foldAll(true) },
                action("Collapse All", AllIcons.Actions.Collapseall) { foldAll(false) },
                Separator.getInstance(),
                codeshapeToggleAction(),
                settleToggleAction(),
                action("Coordinate Threads...", PROJECT_ICON) { coordinateThreads(project, folderId) }.takeIf { view.project == null },
            ).toTypedArray()))
        }
    }

    /** How far the plan's tasks and requirements are, and what its sessions do now. */
    private fun Panel.progress(view: PlanView) {
        val tasks = milestones().flatMap { it.tasks }
        val counts = statusCounts(tasks)
        row {
            cell(commentLabel(progress(tasks)))
            cell(ProgressLine(counts, PLAN_BAR))
            openWork(counts).takeIf { it.isNotEmpty() }?.let { cell(commentLabel(it)) }
            requirementsSummary(view.plan.requirements)?.let { cell(commentLabel(it)) }
        }
        if (view.project != null) row { cell(usageLabel) }
        activityLine(managerState(), taskSessions(view).map { sessionState(service.live[it.id]?.status, it.id in service.unread) })
            ?.let { row { cell(commentLabel(it)) } }
    }

    private fun showUsage(view: PlanView) {
        val project = view.project?.getOrNull()
        val ids = project?.let { projectSessions(managerId(), it.threads, view.folder.items.map { item -> item.id }, taskSessions(view)) }.orEmpty()
        val usage = usageOf(service.sessions.filter { it.id in ids })
        usageLabel.text = usage?.summary.orEmpty()
        usageLabel.toolTipText = usage?.details?.joinToString("<br>", "<html>", "</html>")
        usageLabel.isVisible = usage != null
    }

    private fun taskSessions(view: PlanView) = view.milestones.flatMap { m -> m.tasks.flatMap { it.sessions } }

    /** What waits for the user, each line leading to the card that shows it. */
    private fun attentionCard(items: List<Attention>): JComponent = Rounded(NEEDS_INPUT_TINT, JBUI.scale(TASK_ARC), squareTop = false).apply {
        layout = BorderLayout()
        border = JBUI.Borders.empty(6, 12)
        add(JPanel(VerticalLayout(JBUI.scale(2))).apply {
            isOpaque = false
            add(JBLabel("Needs you").apply { font = JBFont.label().asBold() })
            items.forEach { item ->
                // One line: a wide text is cut and whole in the tooltip.
                val text = JBLabel(StringUtil.shortenTextWithEllipsis(item.text, NEXT_CHARS, 0)).apply { toolTipText = item.text; minimumSize = Dimension(0, minimumSize.height) }
                add(Hover { reveal(item.target) }.apply {
                    border = JBUI.Borders.empty(2, 0)
                    add(text)
                    add(ActionLink("Show") { reveal(item.target) }, BorderLayout.EAST)
                })
            }
        })
    }

    /** Which tasks the milestones below show. */
    private fun Panel.taskFilter(view: PlanView) {
        val tasks = milestones().flatMap { it.tasks }
        val counts = statusCounts(tasks)
        val waiting = counts[PlanStatus.WAITING] ?: 0
        val working = counts[PlanStatus.IN_PROGRESS] ?: 0
        val ready = tasks.count { !it.status.closed && view.plan.openDependenciesOf(it.id).isEmpty() }
        fun Row.modeLink(mode: FilterMode, text: String) {
            link(text) {
                filterMode = mode
                if (mode == FilterMode.ALL) hideClosed = false
                else if (mode == FilterMode.OPEN) hideClosed = true
                render(force = true)
            }.apply { if (filterMode == mode) bold() }
        }
        row {
            modeLink(FilterMode.ALL, "All")
            modeLink(FilterMode.OPEN, "Open")
            if (waiting > 0 || filterMode == FilterMode.WAITING) modeLink(FilterMode.WAITING, "Waiting ($waiting)")
            if (working > 0 || filterMode == FilterMode.IN_PROGRESS) modeLink(FilterMode.IN_PROGRESS, "In progress ($working)")
            if (tasks.any { it.dependsOn.isNotEmpty() } || filterMode == FilterMode.READY) modeLink(FilterMode.READY, "Ready ($ready)")
            cell(filterField).align(AlignX.RIGHT)
        }
    }

    /** Unfolds the section or task [id], the tasks' filter lifted when it hides that one, and scrolls to it. */
    internal fun reveal(id: String) {
        val plan = checkNotNull(view).plan
        val section = Section.entries.firstOrNull { it.id == id }
        val task = plan.tasks().firstOrNull { it.id == id }
        // A requirement may name a task deleted since.
        if (section == null && task == null) return
        if (section != null) {
            if (!folding.open(section, plan)) folding = folding.toggle(id)
        } else {
            val milestone = plan.milestones.first { m -> m.tasks.any { it.id == id } }
            if (!folding.open(milestone)) folding = folding.toggle(milestone.id)
            if (!folding.open(checkNotNull(task))) folding = folding.toggle(id)
            if (filterMilestones(checkNotNull(view).milestones, plan, currentFilter).none { m -> m.tasks.any { it.task.id == id } }) {
                filterMode = FilterMode.ALL
                filterField.text = ""
            }
        }
        render(force = true)
        // Once laid out: the unfolded card has no height before.
        ApplicationManager.getApplication().invokeLater({
            val shown = (if (section != null) cards[id] else taskRows[id])?.takeIf { it.isShowing } ?: return@invokeLater
            // As far up as it goes, so what follows a head shows too.
            shown.scrollRectToVisible(Rectangle(0, 0, 1, visibleRect.height))
        }, ModalityState.stateForComponent(this))
    }

    private fun milestoneCard(m: MilestoneView): JComponent {
        val milestone = m.milestone
        val unfolded = currentFilter.narrowing || folding.open(milestone) || open?.edit?.let { it.itemId == milestone.id || it.itemId in m.tasks.map { t -> t.task.id } } == true
        val rows = JPanel(VerticalLayout(0)).apply {
            isOpaque = false
            add(head(milestone.id, chevron(unfolded), title(PlanEdit.Title(milestone.id), milestone.title),
                activity(m.tasks.flatMap { it.sessions }) + listOf(commentLabel(m.progress), ProgressLine(statusCounts(milestone.tasks)), buttons(more(
                    action("Rename") { openEdit(PlanEdit.Title(milestone.id)) },
                    action(if (milestone.done) "Reopen" else "Mark Done") { change { it.editMilestone(milestone.id) { x -> x.copy(done = !milestone.done) } } },
                    action("Edit Description") { openEdit(PlanEdit.Description(milestone.id)) },
                    action("Delete") { deleteMilestone(project, milestone) },
                )))))
            if (unfolded) {
                add(card { markdown(PlanEdit.Description(milestone.id), milestone.description, null) }.apply { border = JBUI.Borders.emptyLeft(ID_COLUMN) })
                m.tasks.forEach {
                    val row = if (folding.open(it.task) || open?.edit?.itemId == it.task.id) taskCard(it) else taskHead(it, unfolded = false)
                    taskRows[it.task.id] = row
                    add(row)
                }
                add(card { indent { addRow(PlanEdit.NewTask(milestone.id), "+ Add task") } })
            }
        }
        return greyCard(rows)
    }

    /** A section's, milestone's or task's head ([head]); a click folds [id]. */
    internal fun head(id: String, lead: JComponent, title: JComponent, trail: List<JComponent>, label: String? = id) = head(lead, title, trail, label) { fold(id) }

    /** The icon of the most urgent of [sessions] and the age of the newest; nothing without a session. */
    private fun activity(sessions: List<ClaudeSession>): List<JComponent> {
        val urgent = sessions.minByOrNull { urgencyOf(service.live[it.id], it.id in service.unread)?.ordinal ?: Urgency.entries.size } ?: return emptyList()
        return listOf(JBLabel(sessionIcon(service.live[urgent.id]?.status, urgent.id in service.unread)), commentLabel(shortAge(sessions.maxOf { it.lastMessage }, Instant.now())))
    }

    /** An unfolded task: a white card, its head folding it on a click, then its next step, deps/refs, description and sessions, if any. */
    private fun taskCard(t: TaskView): JComponent {
        val task = t.task
        val editing = open?.edit.let { it == PlanEdit.Next(task.id) || it == PlanEdit.Description(task.id) }
        val hasMeta = task.dependsOn.isNotEmpty() || task.refs.isNotEmpty()
        val body = if (task.next == null && task.description == null && t.sessions.isEmpty() && !hasMeta && !editing) null else card {
            indent {
                val next = PlanEdit.Next(task.id)
                if (open?.edit == next) row { inline(next) }
                else task.next?.let { row { comment("Next: $it", MAX_LINE_LENGTH_WORD_WRAP).selectable() } }
                if (task.dependsOn.isNotEmpty()) {
                    val byId = checkNotNull(view).plan.tasks().associateBy { it.id }
                    val deps = task.dependsOn.joinToString(", ") { id -> "$id (${byId[id]?.status?.label ?: "?"})" }
                    row { comment("Depends on: $deps", MAX_LINE_LENGTH_WORD_WRAP).selectable() }
                }
                if (task.refs.isNotEmpty()) row { comment("Refs: ${task.refs.joinToString(" · ")}", MAX_LINE_LENGTH_WORD_WRAP).selectable() }
                markdown(PlanEdit.Description(task.id), task.description, null)
                for (session in t.sessions) row {
                    val unread = session.id in service.unread
                    icon(sessionIcon(service.live[session.id]?.status, unread))
                    link(session.title) { ClaudeSessionOpener.open(project, session) }.shrinkable().apply { if (unread) bold() }
                    comment(shortAge(session.lastMessage, Instant.now())).align(AlignX.RIGHT)
                }
            }
        }
        return Rounded(PAGE, JBUI.scale(TASK_ARC), squareTop = false).apply {
            layout = BorderLayout()
            add(taskHead(t, unfolded = true), BorderLayout.NORTH)
            body?.let { add(JPanel(BorderLayout()).apply { isOpaque = false; border = JBUI.Borders.empty(0, 4, 6, 4); add(it) }, BorderLayout.CENTER) }
        }
    }

    /** The statuses as toggles, the task's own selected, under the task's status icon: its status button and the Status of its menu. */
    private fun statusGroup(task: PlanTask) = DefaultActionGroup("Status", PlanStatus.entries.map { s ->
        object : DumbAwareToggleAction(s.label.replace('_', ' '), null, s.icon) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun isSelected(e: AnActionEvent) = s == task.status
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                if (s != task.status) change { it.editTask(task.id) { x -> x.copy(status = s) } }
            }
        }
    }).apply {
        isPopup = true
        templatePresentation.icon = task.status.icon
        templatePresentation.putClientProperty(ActionUtil.HIDE_DROPDOWN_ICON, true)
    }

    /** Every action on a task, its [status] among them, in one `⋯` menu beside its title. */
    private fun taskMenu(task: PlanTask, status: AnAction): AnAction {
        val plan = { PlanStart(folderId, task.id) }
        return more(
            *threadActions(task),
            status,
            Separator.getInstance(),
            NewSessionInDirAction("New Session", false, ::startDir, ::startDir, plan) { folderId },
            NewSessionInDirAction("New Session in Worktree...", true, ::startDir, ::startDir, plan) { folderId },
            Separator.getInstance(),
            action("Rename") { openEdit(PlanEdit.Title(task.id)) },
            action("Edit Next Step") { openEdit(PlanEdit.Next(task.id)) },
            action("Edit Description") { openEdit(PlanEdit.Description(task.id)) },
            Separator.getInstance(),
            action("Delete") { deleteTask(project, task) },
        )
    }

    /**
     * A task's head: its status button, id and full title, optional ref/dependency chips, activity and `⋯` menu.
     * For a folded task with a `next` step (and no active session), `Next:` sits on a secondary indented line below
     * the title so the title is never truncated by a long `next` text.
     */
    private fun taskHead(t: TaskView, unfolded: Boolean): JComponent {
        val task = t.task
        val status = statusGroup(task)
        val openDeps = checkNotNull(view).plan.openDependenciesOf(task.id)
        val chips = buildList<JComponent> {
            task.refs.take(2).forEach { add(Chip(it)) }
            if (openDeps.isNotEmpty()) add(Chip("after ${openDeps.joinToString(",")}"))
        }
        val row = head(
            task.id, buttons(status), title(PlanEdit.Title(task.id), task.title, bold = unfolded, grey = !unfolded && task.status.closed),
            chips + activity(t.sessions) + buttons(taskMenu(task, status)),
        )
        val nextText = task.next?.takeIf { !unfolded && t.sessions.isEmpty() } ?: return row
        return JPanel(VerticalLayout(0)).apply {
            isOpaque = false
            add(row)
            add(commentLabel("Next: " + StringUtil.shortenTextWithEllipsis(nextText, NEXT_CHARS, 0)).apply {
                border = JBUI.Borders.empty(0, ID_COLUMN, 3, HEAD_INSET)
            })
        }
    }

    /** A title, its text selectable; the field while its Rename is open. */
    internal fun title(edit: PlanEdit.Title, text: String, bold: Boolean = true, grey: Boolean = false): JComponent =
        if (open?.edit == edit) checkNotNull(open).component
        else SelectableTitle(text).apply {
            if (bold) font = font.deriveFont(Font.BOLD)
            if (grey) foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
        }

    /** [markdown] as [markdownOrArea] shows it, the area while [edit] is open. */
    internal fun Panel.markdown(edit: PlanEdit, markdown: String?, empty: String?) =
        markdownOrArea(open?.takeIf { it.edit == edit }?.component, markdown, empty, colors, ::save, ::cancel, if (codeshape) codeshapeColors else null, codeshapeContext)

    private fun pinToggleAction(): AnAction = object : DumbAwareToggleAction(
        "Pin Plan",
        "Keep this plan's manager session in the pinned list after its process ends",
        AllIcons.General.Pin_tab,
    ) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            super.update(e)
            e.presentation.isEnabled = managerId() != null
        }
        override fun isSelected(e: AnActionEvent): Boolean = managerId()?.let { it in service.pins.sessions } == true
        override fun setSelected(e: AnActionEvent, state: Boolean) {
            val id = managerId() ?: return
            if (state && view?.plan?.settled == true) change { it.setPlanSettled(folderId, false) }
            service.updatePins { pins -> if (state) pins.pin(listOf(id)) else pins.unpin(listOf(id)) }
        }
    }

    private fun settleToggleAction(): AnAction = object : DumbAwareToggleAction(
        "Settled",
        "Hide this plan and its sessions from the sessions list and the dashboard; Show All Sessions shows it again",
        AllIcons.Actions.Checked,
    ) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun isSelected(e: AnActionEvent) = view?.plan?.settled == true
        override fun setSelected(e: AnActionEvent, state: Boolean) {
            if (view?.plan?.settled == state) return
            change { it.setPlanSettled(folderId, state) }
            if (state) managerId()?.let { id -> service.updatePins { it.unpin(listOf(id)) } }
        }
    }

    private fun codeshapeToggleAction(): AnAction = object : DumbAwareToggleAction(
        "Codeshape",
        "Format descriptions, questions and decisions like code",
        AllIcons.Actions.ShowCode,
    ) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun isSelected(e: AnActionEvent) = codeshape
        override fun setSelected(e: AnActionEvent, state: Boolean) {
            if (codeshape == state) return
            codeshape = state
            refreshBranches()
            render(force = true)
        }
    }

    /** A `+ Add ...` link that opens [edit], the field while it is open. */
    internal fun Panel.addRow(edit: PlanEdit, text: String) = row {
        if (open?.edit == edit) inline(edit) else link(text) { openEdit(edit) }
    }

    private fun Row.inline(edit: PlanEdit) = cell(checkNotNull(open) { "no open edit for $edit" }.component).align(AlignX.FILL).resizableColumn()

    private fun Row.actions(vararg actions: AnAction) = cell(buttons(*actions))

    /** Flips section, part of the Threads card, milestone, task or requirement [id], rebuilding the card holding it. */
    internal fun fold(id: String) {
        folding = folding.toggle(id)
        val view = checkNotNull(view)
        rebuild(listOf(when {
            id in cards -> id
            ThreadsPart.entries.any { it.id == id } -> Section.THREADS.id
            view.plan.requirements.any { it.id == id } -> Section.REQUIREMENTS.id
            else -> view.milestones.first { m -> m.tasks.any { it.task.id == id } }.milestone.id
        }))
    }

    private fun foldAll(open: Boolean) {
        folding = Folding.all(open, checkNotNull(view).plan)
        rebuild(cards.keys.toList())
    }

    /**
     * Builds the cards of the sections and milestones [ids] again in place, the rest of the panel kept as it is: a whole
     * rebuild lays out every Markdown text anew, whose height settles only on a second pass, and the panel flickers.
     */
    private fun rebuild(ids: List<String>) {
        val view = checkNotNull(view)
        val filtered = filterMilestones(view.milestones, view.plan, currentFilter, open?.edit?.itemId)
        for (id in ids) cards[id]?.apply {
            if (id == Section.QUESTIONS.id) {
                answerFields.clear()
                sendAnswersHint = null
                sendAnswersButton = null
            }
            removeAll()
            val section = Section.entries.firstOrNull { it.id == id }
            add((if (section != null) sectionCard(section, view.plan) else milestoneCard(filtered.first { it.milestone.id == id })).also(PaneFont::growAll))
            revalidate()
            repaint()
        }
    }

    /** Where a session started on a task runs: as from the plan folder in the tree, else in the IDE project's directory. */
    private fun startDir(): Path = service.folders.startFolder(folderId)?.startDir?.let(Path::of) ?: projectBase(project)

    internal fun openEdit(edit: PlanEdit) {
        val text = checkNotNull(edit.current(checkNotNull(view).plan)) { "$edit names an item gone" }
        val component = if (edit.multiline) inlineArea(text, ::save, ::cancel) else inlineField(text, ::save, ::cancel)
        open = OpenEdit(edit, component)
        focusOpen = true
        render()
    }

    /** Applies the open edit; a blank title is refused and its field stays. A new item's field stays open, empty, for the next. */
    private fun save() {
        val open = checkNotNull(open) { "nothing to save" }
        val op = open.edit.apply(folderId, open.component.text, LocalDate.now()) ?: return
        if (open.edit.isNew) {
            open.component.text = ""
            focusOpen = true
        } else this.open = null
        change(op)
        render()
    }

    private fun cancel() {
        open = null
        render()
    }

    internal fun change(op: (SessionFolders) -> SessionFolders) = service.updateFolders(ChangeSource.UI, op)

    internal fun registerAnswerBar(hint: JBLabel, button: JButton) {
        sendAnswersHint = hint
        sendAnswersButton = button
        refreshSendAnswersBar()
    }

    internal fun registerAnswerField(questionId: String, field: JBTextField) {
        answerFields[questionId] = field
    }

    internal fun updateQuestionDraft(questionId: String, change: (QuestionDraft) -> QuestionDraft) {
        val next = change(questionDrafts[questionId] ?: QuestionDraft())
        if (next.selectedOption == null && next.customText.isEmpty()) questionDrafts.remove(questionId)
        else questionDrafts[questionId] = next
        refreshSendAnswersBar()
    }

    internal fun refreshSendAnswersBar() {
        val questions = view?.plan?.questions ?: return
        val openTotal = questions.count { !it.resolved }
        val answeredCount = answeredQuestions(questions, questionDrafts).size
        val running = managerRuns()
        sendAnswersHint?.text = if (answeredCount > 0) "$answeredCount of $openTotal answered" else "Select an option or type an answer below"
        sendAnswersButton?.apply {
            text = if (answeredCount > 0) "Send answers ($answeredCount)" else "Send answers"
            isEnabled = answeredCount > 0 && running
            toolTipText = when {
                !running -> "Manager session is not running"
                answeredCount == 0 -> "Answer at least one open question first"
                else -> "Send all $answeredCount answers to the plan manager"
            }
        }
    }

    internal fun sendQuestionAnswers() {
        val questions = view?.plan?.questions ?: return
        val answered = answeredQuestions(questions, questionDrafts)
        val message = formatQuestionAnswers(questions, questionDrafts) ?: return
        val target = pane() ?: return
        if (!target.send(message)) return
        answered.forEach { (q, _) -> questionDrafts.remove(q.id) }
        rebuild(listOf(Section.QUESTIONS.id))
    }

    private companion object {
        const val GAP = 6
        const val PLAN_BAR = 160
        const val TASK_ARC = 12
        const val NEXT_CHARS = 110
        const val HIDE_CLOSED_KEY = "dev.myair.planView.hideClosed"
        const val CODESHAPE_KEY = "dev.myair.planView.codeshape"
    }
}

/** The milestone or task an edit is about; null for a new milestone and the edits of the sections. */
private val PlanEdit.itemId: String?
    get() = when (this) {
        is PlanEdit.Title -> id
        is PlanEdit.Next -> taskId
        is PlanEdit.Description -> id
        is PlanEdit.NewTask -> milestoneId
        PlanEdit.NewMilestone, PlanEdit.Constraints, PlanEdit.NewDecision, PlanEdit.NewQuestion, PlanEdit.NewRequirement, PlanEdit.NewBlocker -> null
    }

/**
 * The progress of the tasks counted in [counts] ([statusCounts]): a thin bar [px] wide, a segment each for those done, in
 * progress, waiting and blocked, the pending ones left as track.
 */
private class ProgressLine(private val counts: Map<PlanStatus, Int>, private val px: Int = 60) : JComponent() {
    init {
        require(PlanStatus.CANCELED !in counts) { "canceled tasks counted: $counts" }
    }

    override fun getPreferredSize() = Dimension(JBUI.scale(px), JBUI.scale(4))

    override fun getMaximumSize() = Dimension(preferredSize.width, Int.MAX_VALUE)

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            GraphicsUtil.setupAAPainting(g2)
            val h = JBUI.scale(4)
            val y = (height - h) / 2
            val track = RoundRectangle2D.Float(0f, y.toFloat(), width.toFloat(), h.toFloat(), h.toFloat(), h.toFloat())
            g2.color = TRACK
            g2.fill(track)
            g2.clip(track)
            val total = counts.values.sum()
            var x = 0
            var seen = 0
            for ((status, color) in SEGMENTS) {
                seen += counts[status] ?: continue
                val end = width * seen / total
                g2.color = color
                g2.fillRect(x, y, end - x, h)
                x = end
            }
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        val TRACK = JBColor(0xD5D8DE, 0x4A4D52)
        val SEGMENTS = listOf(
            PlanStatus.DONE to JBColor(0x4C8D5A, 0x5FA06C),
            PlanStatus.IN_PROGRESS to Color(0xD97757),
            PlanStatus.WAITING to NEEDS_INPUT_AMBER,
            PlanStatus.BLOCKED to JBColor(0xC75450, 0xDB5C5C),
        )
    }
}
