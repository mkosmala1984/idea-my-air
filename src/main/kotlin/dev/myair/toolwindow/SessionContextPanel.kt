package dev.myair.toolwindow

import com.intellij.markdown.utils.convertMarkdownToHtml
import dev.myair.planview.PlanOpener
import dev.myair.store.DEFAULT_PROFILE
import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.ide.util.PropertiesComponent
import com.intellij.ui.InplaceButton
import com.intellij.ide.DataManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.Disposer
import dev.myair.claude.BackgroundLiveTelemetry
import dev.myair.claude.resolveBackgroundTaskFile
import dev.myair.editor.BackgroundTaskOpener
import dev.myair.editor.backgroundTaskIcon
import dev.myair.editor.SessionPaneHost
import dev.myair.editor.ClaudeSessionOpener
import java.awt.datatransfer.StringSelection
import java.time.Instant
import java.time.format.DateTimeFormatter
import javax.swing.Timer
import dev.myair.planview.sessionIcon
import dev.myair.editor.CONTINUE_SESSION_ICON
import dev.myair.editor.COPY_SESSION_REF_TOOLTIP
import dev.myair.editor.NEW_SESSION_HERE_ICON
import dev.myair.editor.NEW_SESSION_HERE_TOOLTIP
import dev.myair.editor.copySessionReference
import dev.myair.editor.newSessionHere
import dev.myair.editor.showNewSessionHereMenu
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vcs.FileStatus
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.Row
import com.intellij.util.ui.EmptyIcon
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.myair.actions.FileChange.Kind
import dev.myair.actions.FileChange.Stage
import com.intellij.ui.JBColor
import dev.myair.actions.Git
import dev.myair.actions.GitState
import dev.myair.actions.PresetDialog
import dev.myair.actions.background
import dev.myair.actions.distillAndContinue
import dev.myair.actions.showContinueMenu
import dev.myair.editor.projectBase
import dev.myair.store.PresetStore
import dev.myair.store.presetOf
import dev.myair.actions.BaseChoices
import dev.myair.actions.basePopup
import dev.myair.actions.openInIdea
import dev.myair.actions.openInTerminal
import dev.myair.actions.showBaseDiff
import dev.myair.actions.showUncommittedDiff
import dev.myair.actions.plannotator
import dev.myair.actions.reviewInPlannotator
import dev.myair.actions.showBaseChangesTree
import dev.myair.actions.showCommitDiff
import dev.myair.actions.Commit
import dev.myair.actions.FileChange
import dev.myair.actions.showCombinedBaseDiff
import dev.myair.actions.status
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.treeStructure.Tree
import dev.myair.claude.BackgroundTask
import dev.myair.claude.ClaudeSession
import dev.myair.claude.ContextLevel
import dev.myair.claude.LiveSession
import dev.myair.claude.SkillFiles
import dev.myair.claude.TaskStatus
import dev.myair.claude.formatTokens
import dev.myair.claude.formatUsd
import dev.myair.claude.skillFiles
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.Icon
import javax.swing.JTree
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeExpansionListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import kotlin.io.path.name
import dev.myair.reviewview.openQuickReviewDialog
import dev.myair.service.ActiveSession
import dev.myair.service.ClaudeSessionsService
import dev.myair.service.LatestRead
import dev.myair.planview.tabFileOf
import com.intellij.ui.dsl.gridLayout.UnscaledGaps
import java.awt.BorderLayout
import java.awt.Font
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.HierarchyEvent
import java.nio.file.Path
import java.time.ZoneId
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Scrollable
import javax.swing.SwingConstants
import kotlin.io.path.exists

/**
 * The environment, brief, files, outputs, artifacts, background tasks, MCP servers, skills and git changes of the session in
 * [ActiveSession]'s tab, as Branch Diff shows it; a selected file that is no session tab keeps the session shown while
 * its tab stays open, so an output opened from here does not empty the pane. Follows that tab and every service change.
 */
class SessionContextPanel(private val project: Project, parent: Disposable) : JPanel(BorderLayout()), Scrollable {
    private val service = ClaudeSessionsService.getInstance()
    // Before the panel subscribes to the service, so the active tab is current when the panel's own listener runs.
    private val active = ActiveSession.getInstance(project)
    /** The session the pane shows and what git last said of it. */
    private var shownId: String? = null
    private var git: GitRead? = null
    /**
     * Keyed by the session, its live entry and [ActiveSession.baseGeneration] (a base set here or in Branch Diff), so
     * notifications about other sessions read nothing again; on one thread, so reads never pile up.
     */
    private val gitReads = LatestRead.onPool<Triple<ClaudeSession, LiveSession?, Int>, GitRead>(
        AppExecutorUtil.createBoundedApplicationPoolExecutor("Session context git", 1), { ModalityState.any() }, { gitRead(it.first) },
    ) { _, read ->
        git = read.getOrThrow()
        render()
    }
    /** The lists showing all their rows, by section; the others show [FILES_SHOWN]. */
    private val fullLists = HashSet<String>()
    /** The folders of the changes tree opened or closed by hand, by path relative to the work tree; the others as [openByDefault]. */
    private val changeFolders = HashMap<String, Boolean>()
    /** The opened commits of Changes vs base by sha, with their files once read (null while reading). */
    private val commitFiles = HashMap<String, Result<List<FileChange>>?>()
    /** The opened skills by the session's folder and name, with their files once read (null while reading). */
    private val skills = HashMap<Pair<Path, String>, Result<SkillFiles?>?>()
    /** The folders opened in each skill's tree. */
    private val skillFolders = HashMap<Pair<Path, String>, MutableSet<Path>>()
    /** Background tasks expanded inline in the Background card, by task id. */
    private val expandedTasks = HashSet<String>()
    /** Live telemetry read off the EDT for running and inline-expanded background tasks, by task id. */
    private val bgTelemetry = HashMap<String, BackgroundLiveTelemetry?>()
    private var telemetryTick = 0
    private val telemetryReads = LatestRead.onPool<Triple<ClaudeSession, List<BackgroundTask>, Int>, Map<String, BackgroundLiveTelemetry?>>(
        AppExecutorUtil.createBoundedApplicationPoolExecutor("Session context telemetry", 1),
        { ModalityState.any() },
        { (session, tasks, _) -> tasks.associate { it.id to BackgroundLiveTelemetry.read(it, session) } },
    ) { (session, _, _), read ->
        if (session.id != shownId) return@onPool
        bgTelemetry.clear()
        bgTelemetry.putAll(read.getOrThrow())
        render()
    }
    private val telemetryTimer = Timer(TELEMETRY_POLL_MS) {
        telemetryTick++
        requestTelemetry()
    }.apply { isRepeats = true }
    /** What the pane was last built from, by [render]. */
    private var rendered: Any? = null

    init {
        border = JBUI.Borders.empty(CARD_GAP)
        active.subscribe(parent, ::update)
        service.subscribe(parent, ::update)
        PaneFont.subscribe(parent) { render(force = true) }
        Disposer.register(parent) { telemetryTimer.stop() }
        // A hidden pane reads nothing; it catches up when shown.
        addHierarchyListener {
            if (it.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) {
                if (isShowing) update() else telemetryTimer.stop()
            }
        }
        update()
    }

    // The pane takes the width of its scroll pane, never scrolling sideways: long rows give way through [shrinkable] cells.
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false
    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableUnitIncrement(visible: Rectangle, orientation: Int, direction: Int) = JBUI.scale(16)
    override fun getScrollableBlockIncrement(visible: Rectangle, orientation: Int, direction: Int) =
        if (orientation == SwingConstants.VERTICAL) visible.height else visible.width

    /** Renders at once with what is known, then again when `git` has read the session's folder. */
    private fun update() {
        val id = active.tab?.sessionId
        if (id != shownId) {
            git = null
            gitReads.forget()
            telemetryReads.forget()
            telemetryTimer.stop()
            fullLists.clear()
            changeFolders.clear()
            commitFiles.clear()
            expandedTasks.clear()
            bgTelemetry.clear()
        }
        shownId = id
        render()
        val session = service.sessions.firstOrNull { it.id == id } ?: return
        val key = Triple(session, service.live[session.id], active.baseGeneration)
        if (isShowing && key != gitReads.asked && session.workDir.exists()) gitReads.request(key)
        requestTelemetry()
    }

    private fun requestTelemetry() {
        val id = shownId ?: return
        val session = service.sessions.firstOrNull { it.id == id } ?: return
        val live = session.id in service.live
        val hasRunning = live && session.background.any { it.end == null }
        if (isShowing && hasRunning && !telemetryTimer.isRunning) telemetryTimer.start()
        else if ((!isShowing || !hasRunning) && telemetryTimer.isRunning) telemetryTimer.stop()
        if (!isShowing) return
        val interesting = session.background.filter { (live && it.end == null) || it.id in expandedTasks }
        if (interesting.isEmpty()) return
        val req = Triple(session, interesting, telemetryTick)
        if (req != telemetryReads.asked) telemetryReads.request(req)
    }

    /**
     * Builds the pane anew, unless all it shows is as last built ([force]: the font changed): the service notifies about
     * every session, and a rebuild loses the scroll position of whatever the pane holds.
     */
    private fun render(force: Boolean = false) {
        val id = shownId
        val session = service.sessions.firstOrNull { it.id == id }
        val context = session?.let { contextOf(it, it.workDir.exists(), it.id in service.live, git) }
        val plan = session?.let { planContextOf(it, service.folders, service.sessions) }
        val planShown = plan?.let {
            listOf(it.folderId, it.path, it.milestone, it.task, it.others.map { o -> listOf(o.id, o.title, service.live[o.id]?.status, o.id in service.unread) })
        }
        val shown = listOf(
            id, context, planShown, fullLists.toSet(), skills.toMap(), commitFiles.toMap(),
            pinnedSkills(), changesAsTree(), changesFilter(), backgroundFilter(), expandedTasks.toSet(), bgTelemetry.toMap(),
        )
        if (!force && shown == rendered) return
        rendered = shown
        val content = when {
            id == null -> panel { row { comment("No session tab selected") } }
            context == null || session == null -> panel { row { comment("Starting...") } }
            else -> content(session, context, plan)
        }
        PaneFont.growAll(content)
        removeAll()
        add(content, BorderLayout.NORTH)
        // WrapLine learns its wrapped height on its first layout; settle both passes before the first paint.
        if (width > 0) {
            validate()
            validate()
        }
        revalidate()
        repaint()
    }

    /** One card per section, the session itself first, as artboard I of the panel's design lays them out. */
    private fun content(session: ClaudeSession, context: SessionContext, plan: PlanContext?) = JPanel(VerticalLayout(JBUI.scale(CARD_GAP))).apply {
        isOpaque = false
        add(ContextCard(header(context)))
        val footprint = contextFootprint(context.mcpServers, context.mcpToolCounts, context.skills, context.addedDirs)
        if (context.meter != null || footprint != null) card("Context & Usage") {
            context.meter?.let { meter ->
                val cap = formatTokens(meter.window.capacity)
                val fillLabel = if (meter.compactedSinceLastReply) {
                    val pre = meter.lastCompactionPreTokens?.let { " (was ${formatTokens(it)})" }.orEmpty()
                    "Compacted$pre · $cap window"
                } else {
                    "${formatTokens(meter.contextTokens)} / $cap (${meter.percent}%)"
                }
                row {
                    val titleLbl = JBLabel(fillLabel).apply {
                        font = font.deriveFont(Font.BOLD)
                        foreground = when (meter.level) {
                            ContextLevel.NORMAL -> foreground
                            ContextLevel.HIGH -> JBColor(0xB45309, 0xFBBF24)
                            ContextLevel.CRITICAL -> JBColor(0xB91C1C, 0xF87171)
                        }
                    }
                    val parts = mutableListOf<JComponent>(titleLbl)
                    if (meter.window.explicit1m || meter.window.inferred1m) parts.add(Chip("1M"))
                    if (meter.compactions > 0) parts.add(commentLabel("${meter.compactions} compact${if (meter.compactions == 1) "" else "s"}"))
                    cell(WrapLine(parts)).align(AlignX.FILL)
                }
                row {
                    cell(ContextMeterBar(meter.percent, meter.level)).align(AlignX.FILL)
                }
                if (meter.level != ContextLevel.NORMAL) {
                    val msg = if (meter.level == ContextLevel.CRITICAL) "Approaching auto-compaction" else "Heavy context window"
                    row {
                        val parts = mutableListOf<JComponent>(commentLabel("$msg —"))
                        if (context.cwdExists && session.transcript != null) {
                            parts.add(ActionLink("Distill & Continue…") {
                                distillAndContinue(project, session, context.cwd, openInComposer = true)
                            })
                        } else {
                            parts.add(commentLabel("consider starting a fresh session."))
                        }
                        cell(WrapLine(parts)).align(AlignX.FILL)
                    }
                }
                val summaryParts = buildList<JComponent> {
                    meter.cacheHitPercent?.let { add(commentLabel("Cache hit: $it%")) }
                    meter.estimatedCostUsd?.let {
                        add(commentLabel("Est. ${formatUsd(it)}").apply {
                            toolTipText = "Notional API-equivalent cost estimate (subscription billing may differ)"
                        })
                    }
                    context.usage?.let { u -> add(commentLabel("${u.apiCalls} API call${if (u.apiCalls == 1) "" else "s"}")) }
                }
                if (summaryParts.isNotEmpty()) {
                    row { cell(WrapLine(summaryParts)).align(AlignX.FILL) }
                }
                context.usage?.let { u ->
                    val breakdown = buildList {
                        add("In ${formatTokens(u.inputTokens)}")
                        add("Out ${formatTokens(u.outputTokens)}")
                        add("Cache read ${formatTokens(u.cacheReadTokens)}")
                        add("Cache write ${formatTokens(u.cacheCreationTokens)}")
                        if (context.subagentTokens > 0L) add("Subagents ${formatTokens(context.subagentTokens)}")
                    }.joinToString(" · ")
                    row { comment(breakdown).shrinkable() }
                }
            }
            footprint?.let { fp ->
                row { comment(fp).shrinkable() }
            }
        }
        card("Environment") {
            // The project, the folder the session runs in when it is another one (a worktree as a rule), and opening that folder.
            row {
                val parts = mutableListOf<JComponent>(JBLabel(AllIcons.Nodes.Folder), JBLabel(context.project).apply { toolTipText = context.projectPath.toString() })
                parts.add(
                    if (context.worktree) commentLabel(fileLabel(context.cwd, context.projectPath)).apply { toolTipText = context.cwd.toString() }
                    else commentLabel(context.projectPath.toString()),
                )
                if (context.cwdExists) {
                    parts.add(ActionLink("IDEA") { openInIdea(project, context.cwd) }.apply { toolTipText = "Open in IDEA" })
                    parts.add(ActionLink("Terminal") { openInTerminal(project, context.cwd) }.apply { toolTipText = "Open in Terminal" })
                }
                cell(WrapLine(parts)).align(AlignX.FILL)
            }
            context.git?.let { git ->
                // The branch of that folder and the base its changes are counted against; the base gives way first.
                row {
                    icon(AllIcons.Vcs.Branch)
                    val base = git.base?.let { base ->
                        // A detached HEAD has no branch to store a base for.
                        if (git.detached) commentLabel(base)
                        else ActionLink(base + if (git.baseStored) "" else " (default)") { pickBase(git, it.source as JComponent) }
                            .apply { toolTipText = "The base branch the changes are counted against" }
                    }
                    cell(ShrinkingLine(listOfNotNull(JBLabel(git.branch), base?.let { commentLabel(" → ") }, base))).shrinkable()
                }
            }
            if (context.startedIn != null || context.startBranch != null) row {
                // Where it was before EnterWorktree or a checkout moved it.
                val where = context.startedIn?.let { " in " + if (it == context.projectPath) context.project else fileLabel(it, context.projectPath) }
                comment("Started" + where.orEmpty() + context.startBranch?.let { " on $it" }.orEmpty())
                    .applyToComponent { toolTipText = context.startedIn?.toString() }.shrinkable()
            }
            if (context.desktop) row { comment("Runs in Claude Desktop") }
            if (!context.cwdExists) row { comment("Folder no longer exists") }
            for (dir in context.addedDirs) {
                row {
                    icon(if (dir.branch == null) AllIcons.Nodes.Folder else AllIcons.Vcs.Branch)
                    dir.branch?.let { label(it) }
                    comment(dir.path.toString()).shrinkable()
                }
                dir.error?.let { row { comment(it) } }
            }
        }
        if (context.gitError != null) card("Changes vs base") { row { comment(context.gitError) } }
        else context.git?.let { git ->
            card("Changes vs base") {
                val changes = git.changes
                val asTree = changesAsTree()
                val filter = changesFilter()
                if (changes == null) row { comment(checkNotNull(git.problem)) }
                else {
                    val uncommitted = checkNotNull(git.uncommitted)
                    // Uncommitted lists the work tree against HEAD, the others against the merge base.
                    val (listed, diff) = if (filter == ChangesFilter.UNCOMMITTED) uncommitted to ::showUncommittedDiff else changes to ::showBaseDiff
                    val shown = listed.withIndex().filter { filter.shows(it.value) }
                    val commits = context.commits
                    // Which changes show, each choice with its count (the chosen one plain text), then the view toggle and the menu.
                    if (changes.isEmpty() && uncommitted.isEmpty() && commits.isEmpty()) row { comment("No changes") }
                    else {
                        row {
                            val parts = ChangesFilter.entries.map<ChangesFilter, JComponent> { choice ->
                                val count = when (choice) {
                                    ChangesFilter.COMMITS -> commits.size
                                    ChangesFilter.UNCOMMITTED -> uncommitted.size
                                    else -> changes.count(choice::shows)
                                }
                                val text = "${choice.label} $count"
                                if (choice == filter) JBLabel(text).apply { font = font.deriveFont(Font.BOLD) }
                                else ActionLink(text) {
                                    PropertiesComponent.getInstance().setValue(CHANGES_FILTER, choice.name)
                                    render()
                                }
                            } + InplaceButton(if (asTree) "Show as list" else "Show as tree", if (asTree) AllIcons.Actions.ListFiles else AllIcons.Actions.ShowAsTree) {
                                PropertiesComponent.getInstance().setValue(CHANGES_AS_TREE, !asTree)
                                render()
                            } + InplaceButton("Review all changes against ${git.base}", AllIcons.Actions.More) {
                                // InplaceButton passes its mouse event as the action's source, not itself.
                                showChangesMenu(git, (it.source as MouseEvent).component as JComponent)
                            }
                            cell(WrapLine(parts)).align(AlignX.FILL)
                        }
                        if (filter == ChangesFilter.COMMITS) {
                            if (commits.isEmpty()) row { comment("No commits since ${git.base}") }
                            // The newest first; ↑ marks the ones the upstream lacks. A click opens a commit's files under it.
                            paged("Commits", commits) { commit, _ ->
                                val opened = commit.sha in commitFiles
                                row {
                                    icon(if (opened) AllIcons.General.ArrowDown else AllIcons.General.ArrowRight)
                                    if (!commit.pushed) label("↑").applyToComponent { foreground = JBColor.ORANGE; toolTipText = "Not pushed" }
                                    link(commit.subject) { toggleCommit(git, commit) }.applyToComponent { toolTipText = commit.sha }.shrinkable()
                                    comment(commit.sha.take(7))
                                }
                                if (opened) indent {
                                    val files = commitFiles[commit.sha]
                                    when {
                                        files == null -> row { comment("Reading...") }
                                        files.isFailure -> row { comment(files.exceptionOrNull()?.message.orEmpty()) }
                                        // As the tree of All, its folders kept apart from the branch's by the commit's sha.
                                        else -> files.getOrThrow().let { all ->
                                            val tree = changesTree(changeTree(all, ChangesFilter.ALL), "${commit.sha}:") { showCommitDiff(project, git.root, commit, all, it) }
                                            row { cell(wrapped(horizontallyScrolled(tree))).align(AlignX.FILL) }
                                        }
                                    }
                                }
                            }
                        } else if (shown.isEmpty()) row { comment("No ${filter.label.lowercase()} changes") }
                        else if (asTree) row { cell(wrapped(horizontallyScrolled(changesTree(changeTree(listed, filter)) { diff(project, git, it) }))).align(AlignX.FILL) }
                        else paged("Changes", shown) { (index, change), _ -> changeRow(change) { diff(project, git, index) } }
                    }
                }
            }
        }
        if (context.files.isNotEmpty()) card(if (context.git == null) "Files" else "Files outside the repo") {
            files("Files", context.files) { fileLabel(it, context.cwd) }
        }
        if (context.outputs.isNotEmpty()) card("Outputs") { files("Outputs", context.outputs) { it.fileName.toString() } }
        if (context.artifacts.isNotEmpty()) card("Artifacts") {
            for (artifact in context.artifacts) row {
                icon(AllIcons.General.Web)
                link(artifact.title) { BrowserUtil.browse(artifact.url) }.applyToComponent { toolTipText = artifact.url }.shrinkable()
            }
        }
        plan?.let {
            card("Plan") {
                row {
                    val folder = it.folderId
                    link(it.path) { PlanOpener.open(project, folder) }.shrinkable()
                    comment("› ${it.milestone.id} ${it.milestone.title}")
                }
                row {
                    icon(it.task.status.icon)
                    label("${it.task.id} ${it.task.title}").bold().shrinkable()
                    comment(it.task.status.label)
                }
                it.task.next?.let { next -> row { comment("Next: $next", MAX_LINE_LENGTH_WORD_WRAP) } }
                it.task.description?.let { description -> row { text(convertMarkdownToHtml(description), MAX_LINE_LENGTH_WORD_WRAP) } }
                for (other in it.others) row {
                    icon(sessionIcon(other.id, service.live[other.id]?.status, other.id in service.unread))
                    link(other.title) { ClaudeSessionOpener.open(project, other) }.shrinkable()
                }
            }
        }
        context.brief?.let { brief ->
            card("Brief") {
                brief.goal?.let { goal -> row { text(goal, MAX_LINE_LENGTH_WORD_WRAP) } }
                for (task in brief.tasks) row {
                    when (task.status) {
                        TaskStatus.COMPLETED -> comment(task.line(), MAX_LINE_LENGTH_WORD_WRAP)
                        TaskStatus.IN_PROGRESS -> text(task.line(), MAX_LINE_LENGTH_WORD_WRAP).bold()
                        TaskStatus.PENDING -> text(task.line(), MAX_LINE_LENGTH_WORD_WRAP)
                    }
                }
            }
        }
        if (context.background.isNotEmpty()) card(backgroundCardTitle(context.background, context.live), key = "Background") {
            val filter = backgroundFilter()
            val filterChips = BackgroundFilter.entries.mapNotNull { choice ->
                val count = context.background.count { choice.shows(it, context.live) }
                if (choice != BackgroundFilter.ALL && choice != filter && count == 0) return@mapNotNull null
                val text = "${choice.label} $count"
                if (choice == filter) JBLabel(text).apply { font = font.deriveFont(Font.BOLD) }
                else ActionLink(text) {
                    PropertiesComponent.getInstance().setValue(BACKGROUND_FILTER, choice.name)
                    render()
                }
            }
            if (filterChips.size > 1) {
                row { cell(WrapLine(filterChips)).align(AlignX.FILL) }
            }
            val filtered = context.background.filter { filter.shows(it, context.live) }
            if (filtered.isEmpty()) {
                row { comment("No ${filter.label.lowercase()} background tasks") }
            } else {
                val now = Instant.now()
                paged("Background", filtered) { task, _ ->
                    val expanded = task.id in expandedTasks
                    val statusIcon = backgroundTaskIcon(task, context.live)
                    val telemetry = bgTelemetry[task.id]
                    val resolvedFile = resolveBackgroundTaskFile(session, task)
                    // Row 1: chevron + status icon + full-width title + actions menu, so long metadata never crushes the title.
                    row {
                        cell(JBLabel(if (expanded) AllIcons.General.ArrowDown else AllIcons.General.ArrowRight).apply {
                            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                            toolTipText = if (expanded) "Collapse preview" else "Expand preview"
                            addMouseListener(object : MouseAdapter() {
                                override fun mouseClicked(e: MouseEvent) {
                                    if (!expandedTasks.add(task.id)) expandedTasks.remove(task.id)
                                    else requestTelemetry()
                                    render()
                                }
                            })
                        })
                        icon(statusIcon)
                        link(task.description) { BackgroundTaskOpener.open(project, session, task) }
                            .applyToComponent { toolTipText = task.description }
                            .shrinkable()
                        cell(InplaceButton("Task actions", AllIcons.Actions.More) {
                            showBackgroundTaskMenu(session, task, (it.source as MouseEvent).component as JComponent)
                        })
                    }
                    // Row 2: model, status, duration, usage and live counters on their own line.
                    row {
                        icon(EmptyIcon.create(statusIcon))
                        val state = backgroundState(task, context.live, ZoneId.systemDefault())
                        val liveStats = backgroundLiveStats(task, context.live, telemetry, now)
                        val combinedState = if (liveStats != null) "$state · $liveStats" else state
                        comment(combinedState).applyToComponent { toolTipText = task.end?.summary }.shrinkable()
                    }
                    // Row 3: live activity while running, meaningful result once ended, or script/prompt.
                    row {
                        icon(EmptyIcon.create(statusIcon))
                        val script = task.script
                        val subtitle = backgroundSubtitle(task, context.live, telemetry)
                        if (script != null && subtitle == null) {
                            link(script.name) { openFile(project, script) }.applyToComponent { toolTipText = script.toString() }.shrinkable()
                        } else if (subtitle != null) {
                            cell(commentLabel(subtitle).apply {
                                toolTipText = if (task.end == null && context.live) "Open live viewer" else "Open viewer (or use menu for full prompt)"
                                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                                addMouseListener(object : MouseAdapter() {
                                    override fun mouseClicked(e: MouseEvent) {
                                        BackgroundTaskOpener.open(project, session, task)
                                    }
                                })
                            }).shrinkable()
                        }
                    }
                    if (expanded) indent {
                        if (task.kind == BackgroundTask.Kind.MONITOR) {
                            val recent = task.eventLog.takeLast(5)
                            if (recent.isEmpty()) row { comment("No events yet") }
                            else for (ev in recent) {
                                val clock = MONITOR_CLOCK.format(ev.time.atZone(ZoneId.systemDefault()))
                                row { comment("$clock  ${ev.text}").shrinkable() }
                            }
                        } else {
                            val steps = telemetry?.recentSteps.orEmpty()
                            if (steps.isEmpty()) {
                                row { comment(if (resolvedFile == null) "No output file recorded" else "Reading output…") }
                            } else {
                                for (step in steps) row { comment(step).shrinkable() }
                            }
                            val touched = telemetry?.touchedFiles.orEmpty()
                            if (touched.isNotEmpty()) {
                                row {
                                    val fileLinks = touched.take(6).map<Path, JComponent> { path ->
                                        ActionLink(fileLabel(path, context.cwd)) { openFile(project, path) }.apply { toolTipText = path.toString() }
                                    }
                                    cell(WrapLine(listOf(commentLabel("Files:")) + fileLinks)).align(AlignX.FILL)
                                }
                            }
                        }
                        row {
                            val quickLinks = buildList<JComponent> {
                                add(ActionLink("Open Viewer") { BackgroundTaskOpener.open(project, session, task) })
                                if (activeSessionPane(session.id) != null) {
                                    add(ActionLink("Beside Terminal") { activeSessionPane(session.id)?.showBackgroundTask(session, task) })
                                }
                                task.command?.let { cmd ->
                                    add(ActionLink(if (task.kind == BackgroundTask.Kind.AGENT) "Prompt" else "Command") {
                                        CommandDialog(project, task.description, cmd).show()
                                    })
                                }
                                task.script?.let { sc -> add(ActionLink("Script") { openFile(project, sc) }) }
                                resolvedFile?.let { out -> add(ActionLink("Raw file") { openFile(project, out) }) }
                            }
                            cell(WrapLine(quickLinks)).align(AlignX.FILL)
                        }
                    }
                }
            }
        }
        if (context.mcpServers.isNotEmpty()) card("MCP servers (${context.mcpServers.size})", key = "MCP servers") {
            paged("MCP servers", context.mcpServers) { server, _ ->
                row {
                    icon(AllIcons.Nodes.Plugin)
                    label(server).shrinkable()
                    context.mcpToolCounts[server]?.let { count ->
                        comment("$count tool${if (count == 1) "" else "s"}")
                    }
                }
            }
            row {
                link("Save as Configuration with MCP Overrides…") {
                    val store = PresetStore.INSTANCE
                    val existing = store.read().getOrElse {
                        Messages.showErrorDialog(project, "Cannot read ${store.file}: ${it.message}", "Save Configuration")
                        return@link
                    }
                    val names = existing.map { it.name }.toSet()
                    val preset = PresetDialog(presetOf(session, session.title), names, "New Session Configuration", projectBase(project), name = "").preset()
                        ?: return@link
                    store.write(existing + preset)
                }
            }
        }
        if (context.skills.isNotEmpty()) card("Skills (${context.skills.size})", key = "Skills") {
            val (pinned, groups) = skillSections(context.skills, pinnedSkills())
            for (skill in pinned) skill(context.cwd to skill, pinned = true, context.profile)
            for ((plugin, skills) in groups) {
                section("$plugin (${skills.size})", key = "Skills/$plugin", expandedFirst = false) {
                    for (skill in skills) skill(context.cwd to skill, pinned = false, context.profile)
                }
            }
        }
    }

    /**
     * The row of a skill, with buttons pasting its command into the session and pinning it; once opened its description
     * and files. A pinned skill stands outside its plugin's group, so it is named in full.
     */
    private fun Panel.skill(key: Pair<Path, String>, pinned: Boolean, profile: String) {
        val open = key in skills
        val name = key.second
        row {
            icon(if (open) AllIcons.General.ArrowDown else AllIcons.General.ArrowRight)
            link(if (pinned) name else name.substringAfterLast(':')) { toggleSkill(key, profile) }.shrinkable()
            cell(InplaceButton("Paste /$name into the session", AllIcons.Actions.MenuPaste) { pasteCommand("/$name ") })
            cell(InplaceButton(if (pinned) "Unpin skill" else "Pin skill above the groups", if (pinned) AllIcons.General.PinSelected else AllIcons.General.Pin_tab) {
                setPinnedSkills(if (pinned) pinnedSkills() - name else pinnedSkills() + name)
                render()
            })
        }
        if (!open) return
        val read = skills[key]
        val files = read?.getOrNull()
        // The top-level builder: inside a Panel, `panel` would add a nested one to this panel's grid.
        val details = com.intellij.ui.dsl.builder.panel {
            when {
                read == null -> row { comment("Reading...") }
                read.isFailure -> row { comment(read.exceptionOrNull()?.message.orEmpty()) }
                files == null -> row { comment("Built into claude, no files") }
                else -> skillFiles(key, files)
            }
        }.apply { isOpaque = false }
        row { cell(wrapped(details)).align(AlignX.FILL) }
    }

    /**
     * [component] in a plain panel: the grid of a card makes room for what its cells paint past their bounds, and a
     * tree or a wrapped description made it move every row of the card to the right.
     */
    private fun wrapped(component: JComponent) = object : JPanel(BorderLayout()) {
        // A tree is as wide as its longest row; the pane's width, not that, decides how wide the card is.
        override fun getMinimumSize() = Dimension(0, super.getMinimumSize().height)
    }.apply {
        isOpaque = false
        add(component, BorderLayout.CENTER)
    }

    /**
     * [root]'s folders and files as Branch Diff shows them, every folder open but test folders ([openByDefault]) until opened
     * or closed here (kept by [keys] and path across renders, until another session is shown); a click on a file runs [open] with its index.
     */
    private fun changesTree(root: ChangeDir, keys: String = "", open: (Int) -> Unit): Tree {
        val nodes = HashMap<String, DefaultMutableTreeNode>()
        fun node(change: ChangeNode, path: String): DefaultMutableTreeNode = DefaultMutableTreeNode(change).also { node ->
            if (change is ChangeDir) {
                nodes[path] = node
                for (child in change.children) node.add(node(child, if (path.isEmpty()) child.name else "$path/${child.name}"))
            }
        }
        val top = node(root, "")
        val folderKeys = nodes.entries.associate { (path, node) -> node to keys + path }
        return Tree(DefaultTreeModel(top)).apply {
            isRootVisible = false
            showsRootHandles = true
            isOpaque = false
            border = JBUI.Borders.empty()
            cellRenderer = object : ColoredTreeCellRenderer() {
                override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
                    when (val change = (value as DefaultMutableTreeNode).userObject as ChangeNode) {
                        is ChangeDir -> {
                            icon = AllIcons.Nodes.Folder
                            append(change.name)
                            append("  " + if (change.files == 1) "1 file" else "${change.files} files", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                            lineCounts(change.added, change.removed)
                        }
                        is ChangeFile -> {
                            icon = fileIcon(Path.of(change.name))
                            if (change.change.stage == Stage.UNCOMMITTED) append("● ", SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, JBColor.ORANGE))
                            val style = if (change.change.kind == Kind.DELETED) SimpleTextAttributes.STYLE_STRIKEOUT else SimpleTextAttributes.STYLE_PLAIN
                            append(change.name, SimpleTextAttributes(style, change.change.kind.status.color))
                            lineCounts(change.change.added, change.change.removed)
                        }
                    }
                }

                private fun lineCounts(added: Int, removed: Int) {
                    if (added > 0) append("  +$added", SimpleTextAttributes(SimpleTextAttributes.STYLE_SMALLER, FileStatus.ADDED.color))
                    if (removed > 0) append("  −$removed", SimpleTextAttributes(SimpleTextAttributes.STYLE_SMALLER, FileStatus.DELETED.color))
                }
            }
            fun opened(node: DefaultMutableTreeNode) = node.isRoot || changeFolders[folderKeys.getValue(node)] ?: openByDefault(node.userObject as ChangeDir)
            // Only a folder with no closed folder above it: expanding one opens its parents too.
            for (node in nodes.values) {
                if (node.path.all { opened(it as DefaultMutableTreeNode) }) expandPath(TreePath(node.path))
            }
            addTreeExpansionListener(object : TreeExpansionListener {
                override fun treeExpanded(event: TreeExpansionEvent) { changeFolders[folderKeys.getValue(event.path.lastPathComponent as DefaultMutableTreeNode)] = true }
                override fun treeCollapsed(event: TreeExpansionEvent) { changeFolders[folderKeys.getValue(event.path.lastPathComponent as DefaultMutableTreeNode)] = false }
            })
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(event: MouseEvent) {
                    // The second click of a double-click would open the diff again; the preview tab is kept by a double-click on it.
                    if (event.clickCount != 1) return
                    val file = (getPathForLocation(event.x, event.y)?.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? ChangeFile ?: return
                    open(file.index)
                }
            })
        }
    }

    /** A skill's description and its files: a command's one file, a skill's directory as a tree. */
    private fun Panel.skillFiles(key: Pair<Path, String>, files: SkillFiles) {
        files.description.fold(
            { description -> row { if (description == null) comment("No description") else text(description, MAX_LINE_LENGTH_WORD_WRAP) } },
            { row { comment("Invalid frontmatter: ${it.message}") } },
        )
        files.origin?.let { origin ->
            row {
                comment(listOfNotNull(origin.source, origin.installed).joinToString(" ")).shrinkable()
                updateState(origin, ZoneId.systemDefault())?.let { state ->
                    if (origin.latest == origin.installed) comment(state) else label(state).bold()
                }
                origin.url?.let { url -> link("GitHub") { BrowserUtil.browse(url) }.applyToComponent { toolTipText = url } }
            }
        }
        row {
            if (files.files.isEmpty()) {
                icon(fileIcon(files.definition))
                link(files.definition.name) { openFile(project, files.definition) }.applyToComponent { toolTipText = files.definition.toString() }
            } else cell(skillTree(key, files)).align(AlignX.FILL)
        }
    }

    /** Selects the shown session's tab and types [command] into its prompt, to be completed and sent by hand. */
    private fun pasteCommand(command: String) {
        val tab = checkNotNull(active.tab) { "skills shown without a session tab" }
        val host = FileEditorManager.getInstance(project).openFile(tabFileOf(tab), true).filterIsInstance<SessionPaneHost>().single()
        val pane = checkNotNull(host.pane) { "the tab of session ${tab.sessionId} shows no terminal" }
        if (!pane.type(command)) Messages.showInfoMessage(project, "The session's tab does not run claude.", "Paste Skill Command")
    }

    /** A row of a changed file: its kind, name, folder and line counts; a click on the name runs [open]. */
    private fun Panel.changeRow(change: FileChange, open: () -> Unit) = row {
        label(KIND_LETTERS.getValue(change.kind)).applyToComponent { foreground = change.kind.status.color }
        // The name stays whole; the folder gives way first.
        link(change.path.substringAfterLast('/')) { open() }.applyToComponent { toolTipText = change.path }
        val folder = change.path.substringBeforeLast('/', "")
        if (folder.isNotEmpty()) cell(commentLabel(folder)).applyToComponent { toolTipText = change.path }.shrinkable()
        comment("+${change.added} −${change.removed}")
    }

    /** Opens or closes [commit] of [git]'s branch in Changes vs base, reading its files off the EDT. */
    private fun toggleCommit(git: GitState, commit: Commit) {
        if (commit.sha in commitFiles) commitFiles -= commit.sha
        else {
            commitFiles[commit.sha] = null
            val stage = if (commit.pushed) FileChange.Stage.PUSHED else FileChange.Stage.COMMITTED
            background(project, "Reading commit", { runCatching { Git.commitChanges(git.root, commit.sha, stage) } }) {
                if (commit.sha in commitFiles) commitFiles[commit.sha] = it
                render()
            }
        }
        render()
    }

    /** Opens or closes the skill [key], reading its files off the EDT from [profile]'s directory. */
    private fun toggleSkill(key: Pair<Path, String>, profile: String) {
        if (key in skills) skills -= key
        else {
            skills[key] = null
            background(project, "Reading skill", { runCatching { skillFiles(key.second, service.profileHome(profile), key.first) } }) {
                if (key in skills) skills[key] = it
                render()
            }
        }
        render()
    }

    /** The files under a skill's directory as a tree, folders first; a click on a file opens it, opened folders stay open across renders. */
    private fun skillTree(key: Pair<Path, String>, files: SkillFiles): Tree {
        val nodes = HashMap<Path, DefaultMutableTreeNode>()
        val root = DefaultMutableTreeNode(files.definition).also { nodes[files.definition] = it }
        for (path in files.files) nodes.getValue(path.parent).add(DefaultMutableTreeNode(path).also { nodes[path] = it })
        for (node in nodes.values) {
            val children = node.children().toList().map { it as DefaultMutableTreeNode }
                .sortedWith(compareBy({ it.isLeaf }, { (it.userObject as Path).name.lowercase() }))
            node.removeAllChildren()
            children.forEach(node::add)
        }
        val opened = skillFolders.getOrPut(key) { HashSet() }
        return Tree(DefaultTreeModel(root)).apply {
            isRootVisible = false
            showsRootHandles = true
            isOpaque = false
            cellRenderer = object : ColoredTreeCellRenderer() {
                override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
                    val path = (value as DefaultMutableTreeNode).userObject as Path
                    icon = if (leaf) fileIcon(path) else AllIcons.Nodes.Folder
                    append(path.name)
                }
            }
            for (folder in opened.sortedBy { it.nameCount }) nodes[folder]?.let { expandPath(TreePath(it.path)) }
            addTreeExpansionListener(object : TreeExpansionListener {
                override fun treeExpanded(event: TreeExpansionEvent) { opened.add(folderOf(event)) }
                override fun treeCollapsed(event: TreeExpansionEvent) { opened.remove(folderOf(event)) }
            })
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(event: MouseEvent) {
                    val node = getPathForLocation(event.x, event.y)?.lastPathComponent as? DefaultMutableTreeNode ?: return
                    if (node.isLeaf) openFile(project, node.userObject as Path)
                }
            })
        }
    }

    private fun folderOf(event: TreeExpansionEvent) = (event.path.lastPathComponent as DefaultMutableTreeNode).userObject as Path

    /** The session: its title, opening its tab on a click, the model and effort of its latest reply, and how long ago its last message came. */
    private fun header(context: SessionContext) = panel {
        row {
            text(context.title, MAX_LINE_LENGTH_WORD_WRAP).applyToComponent {
                font = JBFont.label().biggerOn(2f).asBold()
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                toolTipText = "Open session tab"
                // The tab is read at the click: the pane is not rebuilt when only the tab showing the session changes.
                addMouseListener(object : MouseAdapter() {
                    override fun mouseClicked(event: MouseEvent) {
                        FileEditorManager.getInstance(project).openFile(tabFileOf(checkNotNull(active.tab)), true)
                    }
                })
            }.customize(UnscaledGaps(bottom = 6)) // The text cell's default gaps without the top one, flush with the card's top.
        }
        row {
            val parts = listOfNotNull(context.model?.let(::modelName), context.effort, context.profile.takeIf { it != DEFAULT_PROFILE }).map<String, JComponent> { Chip(it) }.toMutableList()
            // The session is looked up at the click, as the tab is: the pane is not rebuilt for every change of it.
            parts.add(InplaceButton("Copy Session Reference: $COPY_SESSION_REF_TOOLTIP", AllIcons.Actions.Copy) {
                val id = shownId ?: return@InplaceButton
                val target = service.sessions.firstOrNull { it.id == id }
                copySessionReference(id, target?.title ?: context.title)
            })
            if (context.cwdExists) {
                parts.add(InplaceButton("Distill & Continue in a fresh session (or quick transcript pointer) in ${context.cwd}", CONTINUE_SESSION_ICON) {
                    val target = service.sessions.first { it.id == shownId }
                    val anchor = (it.source as? MouseEvent)?.component as? JComponent
                    if (anchor != null) showContinueMenu(project, target, context.cwd, anchor)
                    else distillAndContinue(project, target, context.cwd, openInComposer = true)
                })
                parts.add(InplaceButton("New Session Here: $NEW_SESSION_HERE_TOOLTIP", NEW_SESSION_HERE_ICON) {
                    val target = service.sessions.first { it.id == shownId }
                    val anchor = (it.source as? MouseEvent)?.component as? JComponent
                    if (anchor != null) showNewSessionHereMenu(anchor) { effort -> newSessionHere(project, target, effort) }
                    else newSessionHere(project, target)
                })
            }
            parts.add(commentLabel(context.age))
            cell(WrapLine(parts)).align(AlignX.FILL)
        }
    }.apply { isOpaque = false }

    /** A card holding a section that stays collapsed or expanded across renders. */
    private fun JPanel.card(title: String, key: String = title, init: Panel.() -> Unit) {
        add(ContextCard(panel { section(title, key = key, init = init) }.apply { isOpaque = false }))
    }

    /** Returns the [dev.myair.editor.SessionPane] of the open tab showing [sessionId], if any. */
    private fun activeSessionPane(sessionId: String): dev.myair.editor.SessionPane? {
        val manager = FileEditorManager.getInstance(project)
        val selected = (manager.selectedEditor as? SessionPaneHost)?.pane
        if (selected != null && selected.file.sessionId == sessionId) return selected
        return manager.allEditors.filterIsInstance<SessionPaneHost>().mapNotNull { it.pane }.firstOrNull { it.file.sessionId == sessionId }
    }

    /** Shows the actions menu for a background task under [anchor]. */
    private fun showBackgroundTaskMenu(session: ClaudeSession, task: BackgroundTask, anchor: JComponent) {
        val pane = activeSessionPane(session.id)
        val promptLabel = if (task.kind == BackgroundTask.Kind.AGENT) "Prompt" else "Command"
        val group = DefaultActionGroup(listOfNotNull(
            DumbAwareAction.create("Open Viewer") { BackgroundTaskOpener.open(project, session, task) },
            pane?.let { targetPane -> DumbAwareAction.create("Show Beside Terminal") { targetPane.showBackgroundTask(session, task) } },
            resolveBackgroundTaskFile(session, task)?.let { out -> DumbAwareAction.create("Open Raw Output File") { openFile(project, out) } },
            task.script?.let { sc -> DumbAwareAction.create("Open Workflow Script") { openFile(project, sc) } },
            task.command?.let { cmd -> DumbAwareAction.create("Show Full $promptLabel") { CommandDialog(project, task.description, cmd).show() } },
            task.command?.let { cmd ->
                DumbAwareAction.create("Copy $promptLabel") { CopyPasteManager.getInstance().setContents(StringSelection(cmd)) }
            },
            task.end?.result?.let { res ->
                DumbAwareAction.create("Copy Result") { CopyPasteManager.getInstance().setContents(StringSelection(res)) }
            },
        ))
        JBPopupFactory.getInstance()
            .createActionGroupPopup(null, group, DataManager.getInstance().getDataContext(anchor), JBPopupFactory.ActionSelectionAid.MNEMONICS, true)
            .showUnderneathOf(anchor)
    }

    /**
     * Asks under [anchor] for a new base of [git]'s branch among the other branches, nearest first ([Git.nearestBases]), and
     * reads the changes again against it. The point is taken at the click: the pane may be rebuilt, and [anchor] gone,
     * while the branches are read.
     */
    private fun pickBase(git: GitState, anchor: JComponent) {
        val under = RelativePoint.fromScreen(Point(anchor.locationOnScreen).apply { y += anchor.height })
        background(project, "Reading branches", { Git.nearestBases(git.root, git.branch, keepContaining = true) }) { bases ->
            if (bases.isEmpty()) return@background Messages.showInfoMessage(project, "The repository has no branch other than ${git.branch}.", "Base Branch")
            // No separators: getSeparatorAbove never meets an index past the last item.
            val choices = BaseChoices(bases, bases.size, bases.size, bases.indexOf(git.base).coerceAtLeast(0))
            basePopup("Base Branch of ${git.branch}", choices) { base ->
                background(project, "Setting base branch", { Git.setBase(git.root, git.branch, base) }) { active.baseChanged() }
            }.show(under)
        }
    }

    /** Shows under [anchor] the ways to review all of [git]'s changes against its base. */
    private fun showChangesMenu(git: GitState, anchor: JComponent) {
        val group = DefaultActionGroup(listOfNotNull(
            DumbAwareAction.create("Show Diff") { showCombinedBaseDiff(project, git) },
            DumbAwareAction.create("Show as Folder Tree") { showBaseChangesTree(project, git) },
            DumbAwareAction.create("Quick Review...") { openQuickReviewDialog(project, git.root, git.branch, git.base) },
            plannotator?.let { DumbAwareAction.create("Review in Plannotator") { reviewInPlannotator(project, git) } },
        ))
        JBPopupFactory.getInstance()
            .createActionGroupPopup(null, group, DataManager.getInstance().getDataContext(anchor), JBPopupFactory.ActionSelectionAid.MNEMONICS, true)
            .showUnderneathOf(anchor)
    }

    /** A row per file of [files], named by [label], opening it in the editor. */
    private fun Panel.files(key: String, files: List<Path>, label: (Path) -> String) = paged(key, files) { file, _ ->
        row {
            icon(fileIcon(file))
            link(label(file)) { openFile(project, file) }.applyToComponent { toolTipText = file.toString() }.shrinkable()
        }
    }

    /** The rows of each item of [items], added by [fill] with the item and its index; [FILES_SHOWN] items until Show more, kept by [key]. */
    private fun <T> Panel.paged(key: String, items: List<T>, fill: Panel.(T, Int) -> Unit) {
        val all = key in fullLists
        for ((index, item) in (if (all) items else items.take(FILES_SHOWN)).withIndex()) fill(item, index)
        if (items.size > FILES_SHOWN) row {
            link(if (all) "Show less" else "Show more (${items.size})") {
                if (all) fullLists -= key else fullLists += key
                render()
            }
        }
    }

    /**
     * A collapsible group that stays collapsed or expanded across renders, sessions, windows and restarts, kept by [key]
     * in application properties; [expandedFirst] until toggled.
     */
    private fun Panel.section(title: String, key: String = title, expandedFirst: Boolean = true, init: Panel.() -> Unit) =
        collapsibleGroup(title, false, init).apply {
            expanded = sectionExpanded(sectionStates(), key) ?: expandedFirst
            addExpandedListener { setSectionStates(withSection(sectionStates(), key, it)) }
        }

    companion object {
        /** The skills pinned in every session's pane of this IDE, by full name. */
        private const val PINNED_SKILLS = "dev.myair.context.pinnedSkills"
        private fun pinnedSkills(): Set<String> = PropertiesComponent.getInstance().getList(PINNED_SKILLS).orEmpty().toSet()
        private fun setPinnedSkills(names: Set<String>) = PropertiesComponent.getInstance().setList(PINNED_SKILLS, names.sorted())
        private const val SECTIONS = "dev.myair.context.sections"
        /** Whether Changes vs base shows its files as a tree of folders rather than a list, in every session's pane. */
        private const val CHANGES_AS_TREE = "dev.myair.context.changesAsTree"
        private fun changesAsTree() = PropertiesComponent.getInstance().getBoolean(CHANGES_AS_TREE)
        /** Which changes Changes vs base shows ([ChangesFilter]'s name), in every session's pane. */
        private const val CHANGES_FILTER = "dev.myair.context.changesFilter"
        private fun changesFilter() = ChangesFilter.valueOf(PropertiesComponent.getInstance().getValue(CHANGES_FILTER, ChangesFilter.ALL.name))
        /** Which background tasks the Background card shows ([BackgroundFilter]'s name). */
        private const val BACKGROUND_FILTER = "dev.myair.context.backgroundFilter"
        private fun backgroundFilter() = runCatching {
            BackgroundFilter.valueOf(PropertiesComponent.getInstance().getValue(BACKGROUND_FILTER, BackgroundFilter.ALL.name))
        }.getOrDefault(BackgroundFilter.ALL)
        private const val TELEMETRY_POLL_MS = 3000
        private val MONITOR_CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss")
        private fun sectionStates(): List<String> = PropertiesComponent.getInstance().getList(SECTIONS).orEmpty()
        private fun setSectionStates(states: List<String>) = PropertiesComponent.getInstance().setList(SECTIONS, states)
        private const val FILES_SHOWN = 5
        private const val CARD_GAP = 4
        private val KIND_LETTERS = mapOf(Kind.ADDED to "A", Kind.MODIFIED to "M", Kind.DELETED to "D", Kind.UNTRACKED to "U")
    }
}

/** Opens [path] in an editor of [project], or says it is gone. */
fun fileIcon(path: Path): Icon = FileTypeManager.getInstance().getFileTypeByFileName(path.name).icon ?: AllIcons.FileTypes.Any_type

fun openFile(project: Project, path: Path) {
    val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
    if (file == null) Messages.showErrorDialog(project, "File no longer exists:\n$path", "Cannot Open File")
    else FileEditorManager.getInstance(project).openFile(file, true)
}
