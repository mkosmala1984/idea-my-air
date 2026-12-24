package dev.myair.toolwindow

import dev.myair.editor.REVIEW_ICON
import dev.myair.editor.PROJECT_ICON
import dev.myair.editor.PLAN_ICON
import com.intellij.icons.AllIcons
import com.intellij.ide.RecentProjectsManagerBase
import com.intellij.ide.util.PropertiesComponent
import com.intellij.ide.util.treeView.TreeState
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonShortcuts
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.KeepPopupOnPerform
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.SearchTextField
import com.intellij.ui.hover.ListHoverListener
import com.intellij.ui.render.RenderingUtil
import com.intellij.ui.tree.ui.DefaultTreeUI
import com.intellij.util.ui.JBFont
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.StatusText
import com.intellij.util.ui.tree.TreeUtil
import com.intellij.openapi.application.ApplicationManager
import dev.myair.planview.PlanOpener
import dev.myair.planview.canCoordinate
import dev.myair.planview.coordinateThreads
import dev.myair.planview.sessionFileOf
import dev.myair.planview.shownSessionFiles
import dev.myair.actions.Git
import dev.myair.actions.NewSessionInDirAction
import dev.myair.bots.BotService
import dev.myair.botview.BotOpener
import dev.myair.botview.NewBotAction
import dev.myair.canvas.CanvasService
import dev.myair.editor.BOT_ICON
import dev.myair.canvasview.CanvasOpener
import dev.myair.canvasview.AddCanvasAction
import dev.myair.canvasview.NewCanvasAction
import dev.myair.editor.CANVAS_ICON
import dev.myair.review.ReviewService
import dev.myair.reviewview.NewReviewAction
import dev.myair.reviewview.ReviewOpener
import dev.myair.actions.openInIdeaAction
import dev.myair.actions.openInTerminalAction
import dev.myair.actions.DistillContinueAction
import dev.myair.actions.PresetsGroup
import dev.myair.actions.SameSettingsAction
import dev.myair.actions.SaveAsPresetAction
import dev.myair.actions.ShowChangesVsBaseAction
import dev.myair.worktrees.openWorktreesManager
import dev.myair.claude.ClaudeSession
import dev.myair.claude.SessionStatus
import dev.myair.editor.ClaudeSessionOpener
import dev.myair.editor.CopySessionReferenceAction
import dev.myair.editor.OpenInAnotherDirectoryAction
import dev.myair.editor.projectBase
import dev.myair.folders.ChangeSource
import dev.myair.folders.Folder
import dev.myair.service.ActiveSession
import dev.myair.service.ClaudeSessionsService
import dev.myair.service.gitWorktrees
import dev.myair.store.pinnedSessions
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Graphics
import java.awt.Point
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import java.time.Instant
import javax.swing.DropMode
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import kotlin.math.max
import javax.swing.SwingUtilities
import javax.swing.ToolTipManager
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeExpansionListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

class SessionsPanel(private val project: Project, toolWindow: ToolWindow) : SimpleToolWindowPanel(true, true) {
    private val service = ClaudeSessionsService.getInstance()
    private var viewMode: SessionsViewMode = viewModeFrom(
        PropertiesComponent.getInstance().getValue(VIEW_MODE),
        PropertiesComponent.getInstance().getBoolean(FOLDERS_MODE),
    )
    private val foldersMode get() = viewMode == SessionsViewMode.FOLDERS
    private val inboxMode get() = viewMode == SessionsViewMode.INBOX
    private var showSettled = PropertiesComponent.getInstance().getBoolean(SHOW_SETTLED)
    /** The tree hides sessions whose last message is this many days old or older; 0 hides none. */
    private var maxAgeDays = PropertiesComponent.getInstance().getInt(MAX_AGE_DAYS, 0)
    /** How many sessions the tree's recent folder holds. */
    private var recentCount = PropertiesComponent.getInstance().getInt(RECENT_COUNT_KEY, RECENT_COUNT)
    private var density = PropertiesComponent.getInstance().getValue(DENSITY)?.let(Density::valueOf) ?: Density.COMPACT
    /** A single click on a session's row opens it, as a double-click does. */
    private var singleClick = PropertiesComponent.getInstance().getBoolean(SINGLE_CLICK)
    /** The tree selects, and both lists scroll to, the session of the window's active session tab when it changes. */
    private var followActive = PropertiesComponent.getInstance().getBoolean(FOLLOW_ACTIVE, true)
    /** A search also looks in what was said in the sessions ([searchContent]), not only in their titles, directories and branches. */
    private var inConversations = PropertiesComponent.getInstance().getBoolean(IN_CONVERSATIONS, true)
    /** The session of this window's active session tab ([ActiveSession]); its rows carry a bar and its pinned row a tint. */
    private var activeId: String? = null
    /** A session [followActive] has yet to select, as the tree did not show it yet; selected by the [render] that shows it. */
    private var pendingReveal: String? = null
    /** The tree shows only the sessions of [windowRoot] ([inWorkTree]); kept per project, so each window has its own. */
    private var workTreeOnly = PropertiesComponent.getInstance(project).getBoolean(WORK_TREE_ONLY)
    /** The work tree this window's project lies in, read off the EDT once; null until read and outside a repository. */
    private var windowRoot: Path? = null
    /** Whether [windowRoot] has been read. */
    private var rootRead = false
    private var shown: List<Any?> = emptyList()
    /** The nodes the tree shows expanded outside a search, by [stateKey]; kept in application properties. */
    private val states = HashMap<String, TreeState>()
    /** While [render] swaps the model and applies the state, whose expansion events must not replace it. */
    private var rendering = false
    /** The branch checked out in each project and folder directory the tree shows, read off the EDT by [readBranches]. */
    private var branches: Map<Path, String?> = emptyMap()

    /** The linked worktrees of every directory a folder is bound to, newest first, read with [branches]. */
    private var worktrees: Map<Path, List<WorktreeRow>> = emptyMap()

    /** The directories of [branches] that do not exist, read with them. */
    private var gone: Set<Path> = emptySet()
    /** The number of [readBranches] calls; only the latest read lands. */
    private var branchReads = 0
    /** User-selected IntelliJ IDEA project paths for Browse Workspaces; null means default (open IDEA projects). */
    private var selectedWorkspaces: Set<Path>? = parseSelectedWorkspaces(PropertiesComponent.getInstance().getValue(INBOX_WORKSPACES))
    /** All discovered IDEA projects (open + recent + saved), read off the EDT by [readWorkspaces]. */
    private var allWorkspaceChoices: List<WorkspaceChoice> = emptyList()
    /** Git worktrees per visible IDEA workspace path, read off the EDT by [readWorkspaces]. */
    private var workspaceWorktrees: Map<Path, List<WorkspaceWorktree>> = emptyMap()
    private var workspacesLoaded = false
    private var workspaceReads = 0
    private val tree = DropLineTree().apply {
        isRootVisible = false
        // Double-click opens a session, so it must not also expand its changed files.
        toggleClickCount = 0
        cellRenderer = SessionRenderer({ service.live[it.id] }, ::isSettled, ::isUnread, ::density, branches::get) { it in gone }
        allowSpinner()
        dropMode = DropMode.ON_OR_INSERT
        // The room above the first row the design leaves.
        border = JBUI.Borders.emptyTop(4)
    }
    private val inboxFoldersTree = DropLineTree().apply {
        isRootVisible = false
        toggleClickCount = 0
        cellRenderer = SessionRenderer({ service.live[it.id] }, ::isSettled, ::isUnread, ::density, branches::get) { it in gone }
        allowSpinner()
        dropMode = DropMode.ON_OR_INSERT
    }
    private val inboxWorkspacesTree = DropLineTree().apply {
        isRootVisible = false
        toggleClickCount = 0
        cellRenderer = SessionRenderer({ service.live[it.id] }, ::isSettled, ::isUnread, ::density, branches::get) { it in gone }
        allowSpinner()
    }
    private val pinned: TrailerList = TrailerList().apply {
        cellRenderer = PinnedRenderer({ service.live[it.id] }, ::isSettled, ::isUnread, service::branchOf, ::pinnedLayout, ::pinnedBackground) { repaint() }
        allowSpinner()
    }
    /** The pinned list's rows for the font and [density]; set by [applyFontSize]. */
    private lateinit var pinnedLayout: PinnedLayout
    private val lists = JPanel(BorderLayout())
    private val mainContent = JPanel(CardLayout())
    /** Says above the lists why they are not what is on disk ([listProblem]); hidden while they are. */
    /** A text area and not the platform's InlineBanner, which grows wider than a narrow panel over a long path. */
    private val problem = JBTextArea().apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        font = JBUI.Fonts.label()
        background = JBUI.CurrentTheme.Banner.WARNING_BACKGROUND
        border = JBUI.Borders.compound(JBUI.Borders.customLine(JBUI.CurrentTheme.Banner.WARNING_BORDER_COLOR), JBUI.Borders.empty(6, 10))
        isVisible = false
        // Its height follows its width, which a layout pass learns only once the new width is set.
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) = revalidate()
        })
    }
    private val inboxPanel: InboxPanel
    /** The height, in unscaled pixels, the user dragged the pinned list's lower edge to; 0 until dragged, [PINNED_MAX_SHARE] of the panel then. */
    private var pinnedMax = PropertiesComponent.getInstance().getInt(PINNED_MAX, 0)
    /** The pinned list as high as dragged to ([pinnedMax]), else as its rows, scrolling beyond ([pinnedHeight]); hidden when loaded and empty. */
    private val pinnedPane = object : JBScrollPane(pinned) {
        override fun getPreferredSize(): Dimension {
            // The list's own height counts its insets; before the first load it shows its empty text in one row.
            val content = if (service.loaded) pinned.preferredSize.height else pinned.fixedCellHeight
            val dragged = if (pinnedMax > 0) JBUI.scale(pinnedMax) else null
            val share = (lists.height * PINNED_MAX_SHARE).toInt()
            return Dimension(0, pinnedHeight(content, pinned.fixedCellHeight, dragged, share, lists.height, JBUI.scale(TREE_MIN)))
        }
    }.apply {
        horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        border = JBUI.Borders.empty()
    }
    /** The pinned list's lower edge: a line the user drags to set [pinnedMax]. */
    private val pinnedEdge = object : JComponent() {
        init {
            cursor = Cursor.getPredefinedCursor(Cursor.N_RESIZE_CURSOR)
            preferredSize = Dimension(0, JBUI.scale(EDGE))
            val drag = object : MouseAdapter() {
                private var startY = 0
                private var startHeight = 0
                override fun mousePressed(e: MouseEvent) {
                    startY = e.yOnScreen
                    startHeight = pinnedPane.height
                }
                override fun mouseDragged(e: MouseEvent) {
                    pinnedMax = max(1, ((startHeight + e.yOnScreen - startY) / JBUIScale.scale(1f)).toInt())
                    fitPinned()
                }
                override fun mouseReleased(e: MouseEvent) = PropertiesComponent.getInstance().setValue(PINNED_MAX, pinnedMax, 0)
            }
            addMouseListener(drag)
            addMouseMotionListener(drag)
        }
        override fun paintComponent(g: Graphics) {
            g.color = JBColor.border()
            g.fillRect(0, height / 2, width, 1)
        }
    }
    private val trailerButtons = listOf(SETTLE, PIN).map { mark ->
        TrailerButton(mark.icon, { it.id in mark.marked(service.pins) }) { session ->
            service.updatePins { mark.change(it, listOf(session.id), session.id !in mark.marked(it)) }
        }
    }
    private val filter = SearchTextField(false).apply {
        addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                renderPinned()
                render()
            }
        })
    }
    /** A search of the conversations' text: for [query] as the index stood at [generation] ([ClaudeSessionsService.indexGeneration]). */
    private data class Search(val query: String, val generation: Int)

    private var requested: Search? = null

    /** The transcripts the index found for the query the text answers, once its search has landed; a search that has not keeps the sessions it matches by title. */
    private var found: Pair<String, Set<Path>>? = null

    /** The toolbar, or the search field in its place. */
    private val top = JPanel(CardLayout())

    init {
        // All session lists and trees take their tooltips from their renderers.
        listOf(tree, pinned, inboxFoldersTree, inboxWorkspacesTree).forEach(ToolTipManager.sharedInstance()::registerComponent)
        tree.transferHandler = FolderDrop(tree, service, ::canEditFolders)
        inboxFoldersTree.transferHandler = FolderDrop(inboxFoldersTree, service) { service.foldersError == null }
        fun installTrailerAndBars(target: DropLineTree) {
            target.trailer = SessionTrailer(
                target, { target.getClosestRowForLocation(it.x, it.y) }, target::getRowBounds,
                { (target.getPathForRow(it).lastPathComponent as DefaultMutableTreeNode).userObject as? ClaudeSession },
                { folderSummary(target.getPathForRow(it).lastPathComponent as DefaultMutableTreeNode, { f -> reviewBlockers(f, ReviewService.getInstance().reviews) ?: 0 }) { s -> urgencyOf(service.live[s.id], isUnread(s)) } },
                { DefaultTreeUI.getBackground(target, target.getPathForRow(it), it, target.isRowSelected(it)) ?: target.background }, trailerButtons, ::density,
            )
            target.activeRows = {
                activeId?.let { id ->
                    (0 until target.rowCount).filter { sessionAt(target.getPathForRow(it))?.id == id }.map(target::getRowBounds)
                }.orEmpty()
            }
        }
        installTrailerAndBars(tree)
        installTrailerAndBars(inboxFoldersTree)
        installTrailerAndBars(inboxWorkspacesTree)
        tree.addTreeExpansionListener(object : TreeExpansionListener {
            override fun treeExpanded(event: TreeExpansionEvent) = rememberState()
            override fun treeCollapsed(event: TreeExpansionEvent) = rememberState()
        })
        inboxFoldersTree.addTreeExpansionListener(object : TreeExpansionListener {
            override fun treeExpanded(event: TreeExpansionEvent) = rememberTreeState(inboxFoldersTree, inboxFoldersStateKey())
            override fun treeCollapsed(event: TreeExpansionEvent) = rememberTreeState(inboxFoldersTree, inboxFoldersStateKey())
        })
        inboxWorkspacesTree.addTreeExpansionListener(object : TreeExpansionListener {
            override fun treeExpanded(event: TreeExpansionEvent) = rememberTreeState(inboxWorkspacesTree, inboxWorkspacesStateKey())
            override fun treeCollapsed(event: TreeExpansionEvent) = rememberTreeState(inboxWorkspacesTree, inboxWorkspacesStateKey())
        })
        pinned.trailer = SessionTrailer(
            pinned, pinned::locationToIndex, { pinned.getCellBounds(it, it) }, { pinned.model.getElementAt(it) }, { null },
            ::pinnedBackground, trailerButtons, ::density, { pinnedLayout.firstLine(it) },
        )
        pinned.activeRows = { activePinnedRow()?.let { listOf(pinned.getCellBounds(it, it)) }.orEmpty() }
        inboxPanel = InboxPanel(
            parentDisposable = toolWindow.disposable,
            liveOf = { service.live[it.id] },
            isPinned = { it.id in service.pins.sessions },
            isSettled = ::isSettled,
            isUnread = ::isUnread,
            branchOf = service::branchOf,
            density = ::density,
            singleClick = { singleClick },
            activeId = { activeId },
            onOpenSession = { ClaudeSessionOpener.open(project, it) },
            onTogglePin = { s -> service.updatePins { PIN.change(it, listOf(s.id), s.id !in PIN.marked(it)) } },
            onSettle = { s -> service.updatePins { SETTLE.change(it, listOf(s.id), s.id !in SETTLE.marked(it)) } },
            onUndoSettle = { undo ->
                service.updatePins { pins ->
                    pins.unsettle(listOf(undo.sessionId)).let { if (undo.wasPinned) it.pin(listOf(undo.sessionId)) else it }
                }
            },
            onSessionPopup = ::showSingleSessionPopup,
            onChooseWorkspaces = ::chooseWorkspaces,
            foldersTree = inboxFoldersTree,
            workspacesTree = inboxWorkspacesTree,
        )
        lists.add(JPanel(BorderLayout()).apply {
            add(pinnedPane, BorderLayout.CENTER)
            add(pinnedEdge, BorderLayout.SOUTH)
        }, BorderLayout.NORTH)
        lists.add(ScrollPaneFactory.createScrollPane(tree), BorderLayout.CENTER)
        mainContent.add(lists, CLASSIC_CARD)
        mainContent.add(inboxPanel, INBOX_CARD)
        (mainContent.layout as CardLayout).show(mainContent, if (inboxMode) INBOX_CARD else CLASSIC_CARD)
        setContent(JPanel(BorderLayout()).apply {
            add(problem, BorderLayout.NORTH)
            add(mainContent, BorderLayout.CENTER)
        })
        applyFontSize()
        val refresh = object : DumbAwareAction("Refresh", null, AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) {
                service.refresh()
                if (inboxMode) readWorkspaces()
            }
        }
        fun modeOption(title: String, description: String, icon: javax.swing.Icon, target: SessionsViewMode) =
            object : ToggleAction(title, description, icon), DumbAware {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun isSelected(e: AnActionEvent) = viewMode == target
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    if (state) setViewMode(target)
                }
            }
        val inboxOption = modeOption("Inbox", "Zero-Shift Inbox with Browse folders and Browse workspaces", AllIcons.Actions.ListFiles, SessionsViewMode.INBOX)
        val foldersOption = modeOption("Folders", "Arrange sessions in your own folders", AllIcons.Nodes.Folder, SessionsViewMode.FOLDERS)
        val projectsOption = modeOption("Projects", "Group sessions by project directory", AllIcons.Nodes.Module, SessionsViewMode.PROJECTS)
        val chooseWorkspacesAction = object : DumbAwareAction("Choose Workspaces...", "Pick which IntelliJ IDEA projects show under Browse workspaces", AllIcons.Nodes.Folder) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabledAndVisible = inboxMode
            }
            override fun actionPerformed(e: AnActionEvent) = chooseWorkspaces()
        }
        val showAll = object : ToggleAction("Show All Sessions", "Show settled sessions and plans in the list and the tree too", AllIcons.Actions.Show), DumbAware {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun isSelected(e: AnActionEvent) = showSettled
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                showSettled = state
                PropertiesComponent.getInstance().setValue(SHOW_SETTLED, state)
                renderPinned()
                render()
            }
        }
        val workTree = object : ToggleAction("This Work Tree", null, AllIcons.Vcs.Branch), DumbAware {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                super.update(e)
                e.presentation.isEnabled = windowRoot != null
                e.presentation.description = when {
                    !rootRead -> "Reading the work tree of this project..."
                    windowRoot == null -> "Not in a Git work tree"
                    else -> "Show only sessions that work or started in $windowRoot"
                }
            }
            override fun isSelected(e: AnActionEvent) = workTreeOnly
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                workTreeOnly = state
                PropertiesComponent.getInstance(project).setValue(WORK_TREE_ONLY, state)
                renderPinned()
                render()
            }
        }
        fun installFolderTreePopup(target: DropLineTree, showFolderActions: () -> Boolean, editable: () -> Boolean): FolderAction {
            val ed = FolderEditing(project, target, service)
            val nf = FolderAction("New Folder", AllIcons.Actions.NewFolder, showFolderActions, editable, ed::newFolder)
            val rn = FolderAction("Rename...", null, showFolderActions, { editable() && ed.canRename() }, ed::rename)
            val del = FolderAction("Delete...", AllIcons.Actions.GC, showFolderActions, { editable() && ed.canRename() }, ed::delete)
            del.registerCustomShortcutSet(CommonShortcuts.getDelete(), target)
            fun on(test: (Any?) -> Boolean) = { showFolderActions() && test(ed.selected()) }
            val settlePlan = object : ToggleAction("Settled", "Hide this plan and its sessions from the sessions list and the dashboard; Show All Sessions shows it again", AllIcons.Actions.Checked), DumbAware {
                init {
                    templatePresentation.keepPopupOnPerform = KeepPopupOnPerform.Never
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun update(e: AnActionEvent) {
                    super.update(e)
                    val plan = ed.selectedFolder()?.plan
                    e.presentation.isVisible = showFolderActions() && plan != null
                    e.presentation.isEnabled = editable() && plan != null
                }
                override fun isSelected(e: AnActionEvent) = ed.selectedFolder()?.plan?.settled == true
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    ed.selectedFolder()?.let { folder ->
                        service.updateFolders(ChangeSource.UI) { it.setPlanSettled(folder.id, state) }
                    }
                }
            }
            val plans = listOf(
                FolderAction("Open Plan", PLAN_ICON, on { ed.selectedPlanFolder() != null }, { true }) { PlanOpener.open(project, ed.selectedPlanFolder()!!.id) },
                settlePlan,
                FolderAction("Open Review", REVIEW_ICON, on { it is Folder && it.id in ReviewService.getInstance().reviews }, { true }) { ReviewOpener.open(project, ed.selectedFolder()!!.id) },
                FolderAction("Open Canvas", CANVAS_ICON, on { it is Folder && it.id in CanvasService.getInstance().canvases }, { true }) { CanvasOpener.open(project, ed.selectedFolder()!!.id) },
                FolderAction("Open Bot", BOT_ICON, on { it is Folder && it.id in BotService.getInstance().bots }, { true }) { BotOpener.open(project, ed.selectedFolder()!!.id) },
                FolderAction("New Plan...", PLAN_ICON, showFolderActions, { editable() && ed.canNewPlan() }, ed::newPlan),
                FolderAction("New Claude Project...", PROJECT_ICON, showFolderActions, { editable() && ed.canNewPlan() }, ed::newClaudeProject),
                FolderAction("Coordinate Threads...", PROJECT_ICON, on { it is Folder && canCoordinate(it.id) }, editable) { coordinateThreads(project, ed.selectedFolder()!!.id) },
                FolderAction("Make Folder a Plan", null, on { it is Folder && ed.canAddPlan() }, editable, ed::addPlan),
                FolderAction("Remove Plan", null, on { it is Folder && it.plan != null }, { editable() && ed.canRemovePlan() }, ed::removePlan),
                FolderAction("Bind Directory...", null, on { it is Folder }, editable, ed::bindDirectory),
                FolderAction("Unbind Directory...", null, on { it is Folder && it.dirs.isNotEmpty() }, editable, ed::unbindDirectory),
                FolderAction("Set Working Directory...", null, on { it is Folder }, editable, ed::setWorkingDirectory),
                FolderAction("Clear Working Directory", null, on { it is Folder && it.workdir != null }, editable, ed::clearWorkingDirectory),
                FolderAction("Add Milestone...", AllIcons.Nodes.Bookmark, on { (it is Folder && it.plan != null) || it is MilestoneRow }, editable, ed::addMilestone),
                FolderAction("Add Task...", AllIcons.General.Add, on { it is MilestoneRow || it is PlanTaskRow }, editable, ed::addTask),
                FolderAction("Mark Milestone Done", AllIcons.Actions.Checked, on { it is MilestoneRow && !it.milestone.done }, editable) { ed.setMilestoneDone(true) },
                FolderAction("Reopen Milestone", null, on { it is MilestoneRow && it.milestone.done }, editable) { ed.setMilestoneDone(false) },
                ed.statusGroup(on { it is PlanTaskRow }, editable),
                FolderAction("Edit Next Step...", null, on { it is PlanTaskRow }, editable, ed::editNext),
                FolderAction("Edit Description...", AllIcons.Actions.Edit, on { (it is Folder && it.plan != null) || it is MilestoneRow || it is PlanTaskRow }, editable, ed::editDescription),
            )
            val sessions = { target.selectionPaths.orEmpty().mapNotNull { (it.lastPathComponent as DefaultMutableTreeNode).userObject as? ClaudeSession } }
            val dir = { target.selectionPaths?.singleOrNull()?.let(::nodeDir) }
            val item = { (target.selectionPaths?.singleOrNull()?.lastPathComponent as? DefaultMutableTreeNode)?.userObject }
            val openD = { target.selectionPaths?.singleOrNull()?.let(::openDir) }
            val cleanUpWorktrees = object : DumbAwareAction("Clean Up Worktrees...", "Preview and safely remove merged or unused linked worktrees", AllIcons.Actions.GC) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun update(e: AnActionEvent) {
                    val selected = item()
                    val visible = when (selected) {
                        is WorktreesGroup -> selected.folder.dirs.isNotEmpty()
                        is WorktreeRow -> true
                        is WorkspaceWorktree -> !selected.isMain
                        is WorkspaceItem -> true
                        is Folder -> selected.dirs.isNotEmpty()
                        else -> false
                    }
                    e.presentation.isEnabledAndVisible = visible
                    e.presentation.text = if (selected is WorktreeRow || selected is WorkspaceWorktree) "Manage Worktree..." else "Manage Worktrees..."
                }
                override fun actionPerformed(e: AnActionEvent) {
                    val selected = item() ?: return
                    val (dirs, focus) = when (selected) {
                        is WorktreesGroup -> selected.folder.dirs.map(Path::of) to null
                        is WorktreeRow -> listOf(selected.root) to selected.path
                        is WorkspaceWorktree -> listOf(selected.workspace) to selected.path
                        is WorkspaceItem -> listOf(selected.path) to null
                        is Folder -> selected.dirs.map(Path::of) to null
                        else -> return
                    }
                    openWorktreesManager(project, focusWorktree = focus, extraCandidateDirs = dirs)
                }
            }
            PopupHandler.installPopupMenu(
                target,
                DefaultActionGroup(
                    NewSessionInDirAction("New Claude Session", false, dir, { target.selectionPaths?.singleOrNull()?.let(::nodeProject) }, ed::selectedPlanStart) { ed.selectedFolder()?.id },
                    NewSessionInDirAction("New Claude Session in Worktree...", true, { dir().takeUnless { item() is WorktreeRow || item() is WorkspaceWorktree } }, dir, ed::selectedPlanStart) { ed.selectedFolder()?.id },
                    cleanUpWorktrees,
                    NewReviewAction({ target.selectionPaths?.singleOrNull()?.let { reviewStart(it, service.folders) { s -> service.heads[s.workDir]?.branch } } }) { service.foldersError == null },
                    NewCanvasAction({ target.selectionPath?.let(::targetFolder) }, showFolderActions, editable),
                    NewBotAction({ target.selectionPath?.let(::targetFolder) }, showFolderActions, editable),
                    openInIdeaAction(openD), openInTerminalAction(openD), Separator.getInstance(),
                    pinAction(service, sessions), settleAction(service, sessions), Separator.getInstance(), OpenInAnotherDirectoryAction(sessions), CopySessionReferenceAction(sessions), DistillContinueAction(sessions), SameSettingsAction(sessions), SaveAsPresetAction(sessions), ShowChangesVsBaseAction(sessions), TurnIntoPlanAction(sessions), TurnIntoClaudeProjectAction(sessions), AddCanvasAction(sessions),
                    Separator.getInstance(), nf, rn, del, Separator.getInstance(), *plans.toTypedArray(),
                ),
                "ClaudeSessionsPopup",
            )
            return nf
        }
        val newFolder = installFolderTreePopup(tree, ::foldersMode, ::canEditFolders)
        installFolderTreePopup(inboxFoldersTree, { true }, { service.foldersError == null })
        installFolderTreePopup(inboxWorkspacesTree, { false }, { false })
        // A plain list keeps its selection on a right click, so the row under the pointer is selected first.
        val remove = object : DumbAwareAction("Remove from List", "Unpin; a running session comes back when it waits for you again", AllIcons.General.Remove) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = !pinned.isSelectionEmpty
            }
            override fun actionPerformed(e: AnActionEvent) {
                val removed = pinned.selectedValuesList
                service.updatePins { it.remove(removed, service.live) }
            }
        }
        remove.registerCustomShortcutSet(CommonShortcuts.getDelete(), pinned)
        val inList = { pinned.selectedValuesList }
        val pinnedPopup = DefaultActionGroup(
            pinAction(service, inList), settleAction(service, inList), remove, Separator.getInstance(), OpenInAnotherDirectoryAction(inList), CopySessionReferenceAction(inList), DistillContinueAction(inList), SameSettingsAction(inList), SaveAsPresetAction(inList), ShowChangesVsBaseAction(inList), TurnIntoPlanAction(inList), TurnIntoClaudeProjectAction(inList), AddCanvasAction(inList),
        )
        pinned.addMouseListener(object : PopupHandler() {
            override fun invokePopup(comp: Component, x: Int, y: Int) {
                val row = pinned.locationToIndex(Point(x, y))
                if (row >= 0 && !pinned.isSelectedIndex(row)) pinned.selectedIndex = row
                ActionManager.getInstance().createActionPopupMenu("ClaudePinnedPopup", pinnedPopup).component.show(comp, x, y)
            }
        })
        val withPrompt = ActionManager.getInstance().getAction("dev.myair.NewSessionWithPrompt")
        val newSession = ActionManager.getInstance().getAction("dev.myair.NewClaudeSession")
        val newSessionInWorktree = ActionManager.getInstance().getAction("dev.myair.NewClaudeSessionInWorktree")
        val startFromJira = ActionManager.getInstance().getAction("dev.myair.StartFromJira")
        val dashboard = ActionManager.getInstance().getAction("dev.myair.OpenSessionsDashboard")
        val scheduled = ActionManager.getInstance().getAction("dev.myair.OpenScheduledTasks")
        val worktrees = ActionManager.getInstance().getAction("dev.myair.CleanUpWorktrees")
        val clickToOpen = object : ToggleAction("Open Sessions with Single Click"), DumbAware {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun isSelected(e: AnActionEvent) = singleClick
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                singleClick = state
                PropertiesComponent.getInstance().setValue(SINGLE_CLICK, state)
            }
        }
        val follow = object : ToggleAction("Select Session of Active Tab"), DumbAware {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun isSelected(e: AnActionEvent) = followActive
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                followActive = state
                PropertiesComponent.getInstance().setValue(FOLLOW_ACTIVE, state, true)
                if (state) activeId?.let(::reveal)
            }
        }
        val options = DefaultActionGroup("View Options", true).apply {
            templatePresentation.icon = AllIcons.Actions.Properties
            addAll(
                Separator.create("View Mode"),
                inboxOption, foldersOption, projectsOption, chooseWorkspacesAction,
                Separator.getInstance(),
                showAll, clickToOpen, follow, Separator.create("Hide Sessions Older Than"),
                MaxAge(3), MaxAge(7), MaxAge(14), MaxAge(30), Separator.create("Sessions in Recent"),
                *RECENT_COUNTS.map(::RecentCountOption).toTypedArray(), Separator.create("Density"),
                *Density.entries.map(::DensityOption).toTypedArray(), Separator.getInstance(),
                FontSize("Increase Font Size") { it + 1 }, FontSize("Decrease Font Size") { it - 1 }, FontSize("Reset Font Size") { 0 },
                Separator.getInstance(), refresh,
            )
        }
        val conversations = object : ToggleAction(
            "Search in Conversations", "Also find sessions by what was said in them, not only by title, project path and branch", AllIcons.Toolwindows.ToolWindowMessages,
        ), DumbAware {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun isSelected(e: AnActionEvent) = inConversations
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                inConversations = state
                PropertiesComponent.getInstance().setValue(IN_CONVERSATIONS, state, true)
                render()
            }
        }
        val search = object : DumbAwareAction("Search", "Filter sessions by title, project path, branch or conversation", AllIcons.Actions.Search) {
            override fun actionPerformed(e: AnActionEvent) = showSearch(true)
        }
        search.registerCustomShortcutSet(CommonShortcuts.getFind(), this)
        fun bar(place: String, vararg actions: AnAction) =
            ActionManager.getInstance().createActionToolbar(place, DefaultActionGroup(*actions), true).apply { targetComponent = this@SessionsPanel }.component
        val actions = JPanel(BorderLayout()).apply {
            add(bar("ClaudeSessions", withPrompt, newSession, newSessionInWorktree, startFromJira, PresetsGroup(), newFolder, dashboard, scheduled, worktrees), BorderLayout.CENTER)
            add(bar("ClaudeSessionsView", workTree, options, search), BorderLayout.EAST)
        }
        val close = InplaceButton(IconButton("Close Search", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered)) { showSearch(false) }
        filter.textEditor.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ESCAPE) showSearch(false)
            }
        })
        top.add(actions, TOOLBAR_CARD)
        top.add(JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(2, 4)
            add(filter, BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply {
                add(bar("ClaudeSessionsSearch", conversations), BorderLayout.CENTER)
                add(close, BorderLayout.EAST)
            }, BorderLayout.EAST)
        }, SEARCH_CARD)
        toolbar = top
        // With a single click the first click of a double-click has already toggled a group row, so the second must not.
        fun wireTreeClicks(target: DropLineTree) {
            onOpen(target, target.trailer, { openSelectedIn(target) }) {
                val node = target.selectionPath?.lastPathComponent as? DefaultMutableTreeNode
                if (singleClick && node != null && sessionOf(node.userObject) == null && !node.isLeaf) true else openSelectedIn(target)
            }
            onClick(target, target.trailer, { target.getRowForLocation(it.x, it.y) >= 0 }) { clickTreeIn(target) }
        }
        wireTreeClicks(tree)
        wireTreeClicks(inboxFoldersTree)
        wireTreeClicks(inboxWorkspacesTree)
        onOpen(pinned, pinned.trailer, { pinned.selectedValue?.let { ClaudeSessionOpener.open(project, it) } != null })
        onClick(pinned, pinned.trailer, { p -> pinned.locationToIndex(p).let { it >= 0 && pinned.getCellBounds(it, it).contains(p) } }) {
            pinned.selectedValuesList.singleOrNull()?.let { ClaudeSessionOpener.open(project, it) }
        }
        // Ages change with time alone, while the service notifies only on changes; with [maxAgeDays] they also drop sessions.
        val ages = Timer(60_000) {
            updateTree()
            pinned.repaint()
            if (inboxMode) {
                inboxPanel.repaintAll()
                readWorkspaces()
            }
        }
        ages.start()
        Disposer.register(toolWindow.disposable) { ages.stop() }
        PaneFont.subscribe(toolWindow.disposable, ::applyFontSize)
        service.subscribe(toolWindow.disposable) {
            renderProblem()
            renderPinned()
            updateTree()
        }
        // A review folder's row paints its blocker count, which a triage in the review tab changes alone.
        ReviewService.getInstance().subscribe(toolWindow.disposable) {
            tree.repaint()
            inboxFoldersTree.repaint()
            inboxWorkspacesTree.repaint()
        }
        // A folder's row has the canvas icon once its canvas.json is read, which may land after the structure.
        CanvasService.getInstance().subscribe(toolWindow.disposable) {
            tree.repaint()
            inboxFoldersTree.repaint()
            inboxWorkspacesTree.repaint()
        }
        BotService.getInstance().subscribe(toolWindow.disposable) {
            tree.repaint()
            inboxFoldersTree.repaint()
            inboxWorkspacesTree.repaint()
        }
        renderProblem()
        renderPinned()
        render()
        if (inboxMode) readWorkspaces()
        ActiveSession.getInstance(project).subscribe(toolWindow.disposable, ::activeChanged)
        project.messageBus.connect(toolWindow.disposable).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun fileOpened(source: FileEditorManager, file: VirtualFile) {
                    if (sessionFileOf(file) != null) renderPinned()
                }
                override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                    if (sessionFileOf(file) != null) renderPinned()
                }
            },
        )
        activeChanged()
        val base = projectBase(project)
        ApplicationManager.getApplication().executeOnPooledThread {
            val root = Git.head(base)?.root
            ApplicationManager.getApplication().invokeLater({
                windowRoot = root
                rootRead = true
                renderPinned()
                render()
            }, project.disposed)
        }
    }

    /** The search field takes the toolbar's place; closing it clears the filter. */
    private fun showSearch(on: Boolean) {
        (top.layout as CardLayout).show(top, if (on) SEARCH_CARD else TOOLBAR_CARD)
        if (on) filter.textEditor.requestFocusInWindow()
        else {
            filter.text = ""
            if (!inboxMode) tree.requestFocusInWindow()
        }
    }

    private fun setViewMode(target: SessionsViewMode) {
        if (viewMode == target) return
        viewMode = target
        PropertiesComponent.getInstance().setValue(VIEW_MODE, target.name)
        if (target != SessionsViewMode.INBOX) {
            PropertiesComponent.getInstance().setValue(FOLDERS_MODE, target == SessionsViewMode.FOLDERS)
        }
        (mainContent.layout as CardLayout).show(mainContent, if (inboxMode) INBOX_CARD else CLASSIC_CARD)
        renderPinned()
        render()
        if (inboxMode) readWorkspaces()
    }

    private fun showSingleSessionPopup(session: ClaudeSession, comp: Component, x: Int, y: Int) {
        val single = { listOf(session) }
        val remove = object : DumbAwareAction("Remove from List", "Unpin; a running session comes back when it waits for you again", AllIcons.General.Remove) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun actionPerformed(e: AnActionEvent) {
                service.updatePins { it.remove(single(), service.live) }
            }
        }
        val group = DefaultActionGroup(
            pinAction(service, single), settleAction(service, single), remove, Separator.getInstance(),
            OpenInAnotherDirectoryAction(single), CopySessionReferenceAction(single), DistillContinueAction(single), SameSettingsAction(single), SaveAsPresetAction(single), ShowChangesVsBaseAction(single),
            TurnIntoPlanAction(single), TurnIntoClaudeProjectAction(single), AddCanvasAction(single),
        )
        ActionManager.getInstance().createActionPopupMenu("ClaudePinnedPopup", group).component.show(comp, x, y)
    }

    /** Discovers open and recent IDEA projects off the EDT, then opens [WorkspaceChooserDialog]. */
    private fun chooseWorkspaces() {
        val open = ProjectManager.getInstance().openProjects.mapNotNull { it.basePath }
        val recent = RecentProjectsManagerBase.getInstanceEx().getRecentPaths()
        val saved = selectedWorkspaces?.map { it.toString() }.orEmpty()
        ApplicationManager.getApplication().executeOnPooledThread {
            val choices = workspaceChoices(open, recent, saved) { it.isDirectory() }
            ApplicationManager.getApplication().invokeLater({
                val current = visibleWorkspaces(choices, selectedWorkspaces).mapTo(LinkedHashSet()) { it.path }
                val dialog = WorkspaceChooserDialog(project, choices, current)
                if (dialog.showAndGet()) {
                    val chosen = dialog.selectedWorkspaces()
                    selectedWorkspaces = chosen
                    PropertiesComponent.getInstance().setValue(INBOX_WORKSPACES, serializeSelectedWorkspaces(chosen))
                    readWorkspaces()
                }
            }, project.disposed)
        }
    }

    /** Reads IDEA workspaces and their Git worktrees off the EDT and refreshes Browse workspaces when changed. */
    private fun readWorkspaces() {
        val open = ProjectManager.getInstance().openProjects.mapNotNull { it.basePath }
        val recent = RecentProjectsManagerBase.getInstanceEx().getRecentPaths()
        val selected = selectedWorkspaces
        val saved = selected?.map { it.toString() }.orEmpty()
        val read = ++workspaceReads
        ApplicationManager.getApplication().executeOnPooledThread {
            val choices = workspaceChoices(open, recent, saved) { it.isDirectory() }
            val visible = visibleWorkspaces(choices, selected)
            // One whose repository cannot be read shows its sessions without worktrees, and does not hide the others.
            val wtMap = visible.associate { workspace ->
                workspace.path to runCatching { discoverWorkspaceWorktrees(workspace.path) }
                    .getOrElse { thisLogger().warn("Cannot read the worktrees of ${workspace.path}", it); emptyList() }
            }
            ApplicationManager.getApplication().invokeLater({
                if (read != workspaceReads) return@invokeLater
                val changed = !workspacesLoaded || choices != allWorkspaceChoices || wtMap != workspaceWorktrees
                allWorkspaceChoices = choices
                workspaceWorktrees = wtMap
                workspacesLoaded = true
                if (changed && inboxMode) renderInboxTrees(filter.text.trim(), treeFilter(filter.text.trim()))
            }, project.disposed)
        }
    }

    /** Both session lists in the label font grown by [PaneFont]; their rows are as high as [density] says, grown with the font's height. */
    private fun applyFontSize() {
        val base = JBFont.label()
        val font = PaneFont.grow(base)
        tree.font = font
        pinned.font = font
        tree.rowHeight = JBUI.scale(density.rowHeight) + tree.getFontMetrics(font).height - tree.getFontMetrics(base).height
        pinnedLayout = PinnedLayout(font, density, pinned::getFontMetrics)
        pinned.fixedCellHeight = pinnedLayout.height
        fitPinned()
        inboxPanel.applyFont(font)
    }

    /** Lays the panel out again for [pinnedPane]'s height; the scroll pane is a validate root, so the panel above it is revalidated. */
    private fun fitPinned() {
        pinnedPane.isVisible = !service.loaded || pinned.model.size > 0
        pinnedEdge.isVisible = pinnedPane.isVisible
        // Invalidates from the pane up: its parent caches its preferred size while valid, which lists.revalidate() keeps.
        pinnedPane.revalidate()
        lists.repaint()
    }

    /** Sets [density] to [option] and lays both lists out anew. */
    private inner class DensityOption(private val option: Density) :
        ToggleAction(option.name.lowercase().replaceFirstChar(Char::uppercase)), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun isSelected(e: AnActionEvent) = density == option
        override fun setSelected(e: AnActionEvent, state: Boolean) {
            density = option
            PropertiesComponent.getInstance().setValue(DENSITY, option.name)
            applyFontSize()
            tree.repaint()
            pinned.repaint()
        }
    }

    /** Sets [PaneFont.points] to [next] of it; disabled where that leaves it as it is or outside [PaneFont.RANGE]. */
    private class FontSize(text: String, private val next: (Int) -> Int) : DumbAwareAction(text) {
        init {
            // Several steps in a row, without reopening the menu.
            templatePresentation.keepPopupOnPerform = KeepPopupOnPerform.Always
        }
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            val size = PaneFont.points
            e.presentation.isEnabled = next(size).let { it != size && it in PaneFont.RANGE }
        }
        override fun actionPerformed(e: AnActionEvent) {
            PaneFont.points = next(PaneFont.points)
        }
    }

    /** Sets [maxAgeDays] to [days]; choosing the selected one again shows sessions of every age. */
    private inner class MaxAge(private val days: Int) : ToggleAction("$days Days"), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun isSelected(e: AnActionEvent) = maxAgeDays == days
        override fun setSelected(e: AnActionEvent, state: Boolean) {
            maxAgeDays = if (state) days else 0
            PropertiesComponent.getInstance().setValue(MAX_AGE_DAYS, maxAgeDays, 0)
            render()
        }
    }

    /** Sets [recentCount] to [count]. */
    private inner class RecentCountOption(private val count: Int) : ToggleAction("$count Sessions"), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun isSelected(e: AnActionEvent) = recentCount == count
        override fun setSelected(e: AnActionEvent, state: Boolean) {
            recentCount = count
            PropertiesComponent.getInstance().setValue(RECENT_COUNT_KEY, count, RECENT_COUNT)
            render()
        }
    }

    /** Double-click and Enter on [component] run [open]; a double-click on a [trailer] button does not. */
    private fun onOpen(component: JComponent, trailer: SessionTrailer, open: () -> Boolean, doubleClick: () -> Boolean = open) {
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent) = !trailer.isButton(event.point) && doubleClick()
        }.installOn(component)
        component.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) open()
            }
        })
    }

    /**
     * While [singleClick] is on, a plain left click on a row of [component] ([onRow]) runs [act] on the selection the
     * click made; a click with a modifier extends the selection and a click on a [trailer] button runs it, so neither acts.
     */
    private fun onClick(component: JComponent, trailer: SessionTrailer, onRow: (Point) -> Boolean, act: () -> Unit) {
        component.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (!singleClick || e.clickCount != 1 || !SwingUtilities.isLeftMouseButton(e) || e.modifiersEx != 0) return
                if (trailer.isButton(e.point) || !onRow(e.point)) return
                act()
            }
        })
    }

    /** Marks the session of the active session tab anew; when it is another one and [followActive] is on, [reveal]s it. */
    private fun activeChanged() {
        val id = ActiveSession.getInstance(project).tab?.sessionId
        if (id == activeId) return
        activeId = id
        if (followActive && id != null) reveal(id)
        tree.repaint()
        pinned.repaint()
        if (inboxMode) inboxPanel.repaintAll()
    }

    /**
     * Scrolls the pinned list to session [id] and selects its first row in the tree, expanding the rows above it; a tree
     * that shows it nowhere yet (not loaded, filtered out) selects it once a [render] does ([pendingReveal]). A selected
     * row of it stays, so a click on one of a session's several rows does not jump to another.
     */
    private fun reveal(id: String) {
        activePinnedRow()?.let(pinned::ensureIndexIsVisible)
        pendingReveal = null
        if (tree.selectionPaths.orEmpty().any { sessionAt(it)?.id == id }) return
        val node = (tree.model.root as DefaultMutableTreeNode).preorderEnumeration().asSequence()
            .firstOrNull { ((it as DefaultMutableTreeNode).userObject as? ClaudeSession)?.id == id }
        if (node == null) {
            pendingReveal = id
            return
        }
        val path = TreePath((node as DefaultMutableTreeNode).path)
        tree.makeVisible(path)
        TreeUtil.selectPath(tree, path)
    }

    private fun activePinnedRow() = (0 until pinned.model.size).firstOrNull { pinned.model.getElementAt(it).id == activeId }

    /** The session of a session's own row; null for any other. */
    private fun sessionAt(path: TreePath) = (path.lastPathComponent as DefaultMutableTreeNode).userObject as? ClaudeSession

    /** Session ids currently open in an editor tab (including plan/review/canvas/bot managers) across open IDE windows. */
    private fun openSessionTabIds(): Set<String> = ProjectManager.getInstance().openProjects
        .asSequence()
        .filter { !it.isDisposed }
        .flatMap { shownSessionFiles(FileEditorManager.getInstance(it)).asSequence() }
        .mapNotNull { it.sessionId }
        .toSet()

    private fun renderProblem() {
        val text = listProblem(service.loaded, service.refreshError, service.broken)
        if (text != null) problem.text = text
        problem.isVisible = text != null
    }

    /** What a list says before the first refresh worked. */
    private fun notLoaded() = if (service.refreshError == null) "Loading sessions..." else "No sessions read"

    /** Rebuilt on every change, since a status change reorders it; the selection follows the session ids. */
    private fun renderPinned() {
        val selected = pinned.selectedValuesList.map { it.id }.toSet()
        pinned.emptyText.text = if (service.loaded) "No running or pinned sessions" else notLoaded()
        val visible = shownSessions()
        val items = pinnedSessions(visible, service.live, service.pins, service.unread)
        pinned.setListData(items.toTypedArray())
        pinned.selectedIndices = items.indices.filter { items[it].id in selected }.toIntArray()
        fitPinned()
        val openTabIds = openSessionTabIds()
        val seenIds = items.mapTo(HashSet()) { it.id }
        val inboxCandidates = items + visible.filter { it.id in openTabIds && seenIds.add(it.id) }
        val inboxFilter = treeFilter(filter.text.trim())
        val inboxItems = if (inboxFilter != null) inboxCandidates.filter(inboxFilter) else inboxCandidates
        inboxPanel.updateInbox(
            inboxSections(
                sessions = inboxItems,
                live = service.live,
                unread = service.unread,
                openTabs = openTabIds,
                pinnedIds = service.pins.sessions,
            ),
        )
    }

    /** Statuses alone only repaint, which keeps expansion and selection; anything else rebuilds the model. */
    private fun updateTree() = if (snapshot() != shown) render() else {
        tree.repaint()
        inboxFoldersTree.repaint()
        inboxWorkspacesTree.repaint()
        readBranches()
    }

    /**
     * Reads the branch of every directory a project, folder or session row shows and which of them are gone, then the
     * linked worktrees of every bound directory (of all folders, as a filter may hide some), off the EDT, and rebuilds the
     * tree when either changed, since a session's directories have [BranchRow]s of their own. The two land apart, so a
     * worktree whose files cannot be read (it throws) leaves the branches current. Runs
     * with every refresh of the tree, so a checkout or a removal shows within the minute of [updateTree]'s timer.
     */
    private fun readBranches() {
        val roots = if (inboxMode) listOf(inboxFoldersTree, inboxWorkspacesTree) else listOf(tree)
        val dirs = roots.flatMap { (it.model.root as DefaultMutableTreeNode).depthFirstEnumeration().toList() }.flatMap {
            when (val item = (it as DefaultMutableTreeNode).userObject) {
                is Folder -> (item.dirs + listOfNotNull(item.workdir)).map(Path::of)
                is Path -> listOf(item)
                is WorkspaceItem -> listOf(item.path)
                is WorkspaceWorktree -> listOf(item.path)
                is WorkDirRow -> listOf(item.session.workDir)
                is AddedDir -> listOf(item.path)
                else -> emptyList()
            }
        }.toSet()
        val bound = service.folders.all().flatMap { it.dirs }.map(Path::of).toSet()
        val read = ++branchReads
        fun land(changed: () -> Boolean, apply: () -> Unit) = ApplicationManager.getApplication().invokeLater {
            if (read == branchReads && changed()) {
                apply()
                render()
            }
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            val found = dirs.associateWith(Git::headBranch)
            val missing = dirs.filterNot { it.exists() }.toSet()
            land({ found != branches || missing != gone }) {
                branches = found
                gone = missing
            }
            val trees = bound.associateWith { root ->
                gitWorktrees(root).map { WorktreeRow(it.path, root, Git.headBranch(it.path), it.created, !it.path.exists()) }
            }
            land({ trees != worktrees }) { worktrees = trees }
        }
    }

    // The heads, since a checkout changes what the work tree filter and a search by branch keep.
    private fun snapshot() = listOf(
        service.loaded, service.refreshError, viewMode, showSettled, treeSessions(), service.pins.settled, service.folders, service.foldersError, service.heads,
    )

    /** The work tree the tree is narrowed to: [windowRoot] while [workTreeOnly] is on, else null. */
    private fun workTreeRoot() = windowRoot.takeIf { workTreeOnly }

    /**
     * What the tree keeps of [treeSessions]: those of [workTreeRoot] matching [query] by title, directory or branch, or by
     * a message of theirs ([searchContent]); null keeps all.
     */
    private fun treeFilter(query: String): ((ClaudeSession) -> Boolean)? {
        val root = workTreeRoot()
        if (root == null && query.isEmpty()) return null
        val heads = service.heads
        val inConversation = found?.takeIf { it.first == query }?.second.orEmpty()
        return {
            (root == null || inWorkTree(it, root, heads)) &&
                (it.matches(query, service.branchOf(it)) || it.transcript?.let(inConversation::contains) == true)
        }
    }

    /**
     * Asks the conversation index, off the EDT, for the sessions whose messages hold [query] and renders again when it
     * answers; asks again when the index has grown since, but not twice for the same question.
     */
    private fun searchContent(query: String) {
        val ask = Search(query, service.indexGeneration)
        if (ask == requested) return
        requested = ask
        if (query.isEmpty()) {
            found = null
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            val hits = service.searchContent(query).keys
            ApplicationManager.getApplication().invokeLater({
                if (requested != ask) return@invokeLater
                found = query to hits
                renderPinned()
                render()
            }, project.disposed)
        }
    }

    private fun shownSessions(): List<ClaudeSession> {
        val byPins = service.pins.shown(service.listed, showSettled)
        return if (showSettled) byPins else byPins.filterNot(service.folders::inSettledPlan)
    }

    /** [shownSessions] less those older than [maxAgeDays]; the list above keeps them, as it holds running and pinned ones. */
    private fun treeSessions(): List<ClaudeSession> {
        if (maxAgeDays == 0) return shownSessions()
        val now = Instant.now()
        return shownSessions().filter { it.isWithin(maxAgeDays, now) }
    }

    /**
     * A pinned row's background, which its renderer paints over the list UI's, so a selected row shows none: hovered, the
     * hover colour (null when hover painting is off), else amber when its session needs input, else the list's.
     */
    private fun pinnedBackground(row: Int): Color =
        RenderingUtil.getHoverBackground(pinned).takeIf { ListHoverListener.getHoveredIndex(pinned) == row }
            ?: NEEDS_INPUT_TINT.takeIf { service.live[pinned.model.getElementAt(row).id]?.status == SessionStatus.NEEDS_INPUT }
            ?: RenderingUtil.getBackground(pinned)

    private fun isSettled(session: ClaudeSession) = session.id in service.pins.settled || service.folders.inSettledPlan(session)

    private fun isUnread(session: ClaudeSession) = session.id in service.unread

    private fun canEditFolders() = foldersMode && service.foldersError == null

    private fun openSelectedIn(target: DropLineTree): Boolean {
        val path = target.selectionPath ?: return false
        val item = (path.lastPathComponent as DefaultMutableTreeNode).userObject
        val session = sessionOf(item)
        when {
            session != null -> ClaudeSessionOpener.open(project, session)
            item is ChangedFile -> openFile(project, item.path)
            item is AgentRow -> dev.myair.editor.BackgroundTaskOpener.open(project, item.session, item.task)
            else -> toggleIn(target, path)
        }
        return true
    }

    private fun toggleIn(target: DropLineTree, path: TreePath) =
        if (target.isExpanded(path)) target.collapsePath(path) else target.expandPath(path)

    /** A single click ([singleClick]): opens what a session row opens, and expands or collapses a row that has children. */
    private fun clickTreeIn(target: DropLineTree) {
        val path = target.selectionPaths?.singleOrNull() ?: return
        val node = path.lastPathComponent as DefaultMutableTreeNode
        val session = sessionOf(node.userObject)
        when {
            session != null -> ClaudeSessionOpener.open(project, session)
            !node.isLeaf -> toggleIn(target, path)
        }
    }

    /** The session a row opens: a session's own, or that of a row about it other than a file; null for any other row. */
    private fun sessionOf(item: Any?): ClaudeSession? = when (item) {
        is ClaudeSession -> item
        is BriefGoal -> item.session
        is BriefTaskRow -> item.session
        is AddedDir -> item.session
        is WorkDirRow -> item.session
        is BranchRow -> item.session
        else -> null
    }

    /** The narrowed tree keeps its own state, so turning the filter off brings back the tree as it was. */
    private fun stateKey() = "$TREE_STATE." + (if (foldersMode) "folders" else "projects") + if (workTreeRoot() != null) ".workTree" else ""

    private fun inboxFoldersStateKey() = "$TREE_STATE.inboxFolders" + if (workTreeRoot() != null) ".workTree" else ""

    private fun inboxWorkspacesStateKey() = "$TREE_STATE.inboxWorkspaces" + if (workTreeRoot() != null) ".workTree" else ""

    private fun treeStateFor(key: String) = states.getOrPut(key) { treeStateOf(PropertiesComponent.getInstance().getValue(key)) }

    private fun state() = treeStateFor(stateKey())

    /**
     * Takes what the user expanded or collapsed as the tree's state; not during a search, which expands the tree down to the sessions, so
     * closing it brings back the tree as it was before.
     */
    private fun rememberState() = rememberTreeState(tree, stateKey())

    private fun rememberTreeState(target: DropLineTree, key: String) {
        if (rendering || filter.text.isNotBlank()) return
        val state = TreeState.createOn(target)
        states[key] = state
        PropertiesComponent.getInstance().setValue(key, treeStateXml(state))
    }

    /**
     * Keeps expanded nodes across rebuilds and restarts ([state]); a non-empty filter expands
     * everything above the session rows, so all matching sessions are visible at once. Folders mode with an unreadable `structure.json` shows the error
     * instead of the tree.
     */
    private fun render() {
        shown = snapshot()
        val query = filter.text.trim()
        searchContent(if (inConversations) query else "")
        val error = service.foldersError.takeIf { foldersMode }
        tree.emptyText.text = when {
            !service.loaded -> notLoaded()
            error != null -> "Cannot read ${service.structureFile}: $error"
            workTreeRoot() != null -> "No sessions in this work tree"
            else -> StatusText.getDefaultEmptyText()
        }
        val filter = treeFilter(query)
        tree.dragEnabled = foldersMode
        // The drop shown refers to nodes of the old model; the next pointer move computes it on the new one.
        tree.drop = null
        // A new model clears the selection, which the menu's actions read when clicked; TreeState keeps none.
        val selected = rowKeys(tree.selectionPaths)
        rendering = true
        try {
            tree.model = DefaultTreeModel(
                when {
                    error != null -> DefaultMutableTreeNode()
                    foldersMode -> foldersTree(service.folders, treeSessions(), branches::get, { worktrees[it].orEmpty() }, recentCount, filter, showSettled)
                    else -> projectsTree(filter?.let(treeSessions()::filter) ?: treeSessions(), branches::get)
                },
            )
            // Before the state, which selects (none) only when nothing is selected.
            tree.selectionPaths = pathsOf(tree.model.root as DefaultMutableTreeNode, selected).toTypedArray()
            if (query.isNotEmpty()) expandAboveSessions(tree, tree.model.root as DefaultMutableTreeNode) else state().applyTo(tree)
        } finally {
            rendering = false
        }
        if (inboxMode) renderInboxTrees(query, filter)
        pendingReveal?.let(::reveal)
        readBranches()
    }

    private fun renderInboxTrees(query: String, activeFilter: ((ClaudeSession) -> Boolean)?) {
        val sessions = treeSessions()
        val foldersRoot = if (service.foldersError != null) DefaultMutableTreeNode() else
            foldersTree(service.folders, sessions, branches::get, { worktrees[it].orEmpty() }, recentCount, activeFilter, showSettled)
        val visibleWs = visibleWorkspaces(allWorkspaceChoices, selectedWorkspaces)
            .map { WorkspaceItem(it.path, it.name, it.open) }
        val wsRoot = workspacesTree(visibleWs, { workspaceWorktrees[it].orEmpty() }, sessions, branches::get, activeFilter)

        val foldersSel = rowKeys(inboxFoldersTree.selectionPaths)
        val wsSel = rowKeys(inboxWorkspacesTree.selectionPaths)
        inboxFoldersTree.dragEnabled = service.foldersError == null
        inboxFoldersTree.drop = null
        inboxWorkspacesTree.dragEnabled = false
        inboxWorkspacesTree.drop = null
        rendering = true
        try {
            inboxFoldersTree.model = DefaultTreeModel(foldersRoot)
            inboxFoldersTree.selectionPaths = pathsOf(foldersRoot, foldersSel).toTypedArray()
            if (query.isNotEmpty()) expandAboveSessions(inboxFoldersTree, foldersRoot)
            else treeStateFor(inboxFoldersStateKey()).applyTo(inboxFoldersTree)

            inboxWorkspacesTree.model = DefaultTreeModel(wsRoot)
            inboxWorkspacesTree.selectionPaths = pathsOf(wsRoot, wsSel).toTypedArray()
            if (query.isNotEmpty()) expandAboveSessions(inboxWorkspacesTree, wsRoot)
            else treeStateFor(inboxWorkspacesStateKey()).applyTo(inboxWorkspacesTree)
        } finally {
            rendering = false
        }

        val folderSessions = groupSessions(foldersRoot).distinctBy { it.id }
        val folderUrgency = folderSessions.mapNotNull { urgencyOf(service.live[it.id], isUnread(it)) }.minOrNull()
        inboxPanel.updateFoldersMeta(folderSessions.size, folderUrgency, service.foldersError, forceExpand = query.isNotEmpty())

        val wsSessions = groupSessions(wsRoot).distinctBy { it.id }
        val wsUrgency = wsSessions.mapNotNull { urgencyOf(service.live[it.id], isUnread(it)) }.minOrNull()
        inboxPanel.updateWorkspacesMeta(
            sessionCount = wsSessions.size,
            urgency = wsUrgency,
            visibleCount = visibleWs.size,
            totalCount = allWorkspaceChoices.size,
            loaded = workspacesLoaded,
            forceExpand = query.isNotEmpty(),
        )
    }

    /** Expands every node above the session rows, so a search shows all matches without opening what lies under them. */
    private fun expandAboveSessions(target: DropLineTree, node: DefaultMutableTreeNode) {
        if (node.userObject is ClaudeSession) return
        target.expandPath(TreePath(node.path))
        node.children().asSequence().forEach { expandAboveSessions(target, it as DefaultMutableTreeNode) }
    }

    companion object {
        private const val VIEW_MODE = "dev.myair.viewMode"
        private const val FOLDERS_MODE = "dev.myair.foldersMode"
        private const val INBOX_WORKSPACES = "dev.myair.inbox.workspaces"
        private const val SHOW_SETTLED = "dev.myair.showSettled"
        private const val MAX_AGE_DAYS = "dev.myair.maxAgeDays"
        private const val RECENT_COUNT_KEY = "dev.myair.recentCount"
        private const val TREE_STATE = "dev.myair.treeState"
        private const val WORK_TREE_ONLY = "dev.myair.thisWorkTree"
        private const val DENSITY = "dev.myair.density"
        private const val PINNED_MAX_SHARE = 0.4
        private const val PINNED_MAX = "dev.myair.pinnedMaxHeight"
        /** The least the tree keeps below a pinned list dragged long. */
        private const val TREE_MIN = 60
        /** The pinned list's lower edge, its line in the middle, high enough to grab. */
        private const val EDGE = 5
        private const val SINGLE_CLICK = "dev.myair.singleClick"
        private const val FOLLOW_ACTIVE = "dev.myair.followActiveTab"
        private const val IN_CONVERSATIONS = "dev.myair.searchConversations"
        private const val TOOLBAR_CARD = "toolbar"
        private const val SEARCH_CARD = "search"
        private const val CLASSIC_CARD = "classic"
        private const val INBOX_CARD = "inbox"
        /** A tree row at the label font, taller than the platform's for the design's spacing. */
    }
}

/** A working session's spinner turns only where the renderer's parent allows it. */
private fun JComponent.allowSpinner() = putClientProperty(AnimatedIcon.ANIMATION_IN_RENDERER_ALLOWED, true)
