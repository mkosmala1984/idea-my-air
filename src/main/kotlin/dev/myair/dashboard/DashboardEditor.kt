package dev.myair.dashboard

import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.InputValidator
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.myair.actions.FileChange
import dev.myair.actions.Git
import dev.myair.actions.GitState
import dev.myair.actions.background
import dev.myair.actions.distillAndContinue
import dev.myair.actions.openInTerminal
import dev.myair.actions.showBaseDiff
import dev.myair.actions.showContinueMenu
import dev.myair.actions.showUncommittedDiff
import dev.myair.actions.showWorktreeCleanup
import dev.myair.claude.ClaudeSession
import dev.myair.claude.ContextLevel
import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import dev.myair.claude.TaskStatus
import dev.myair.claude.contextMeter
import dev.myair.claude.formatTokens
import dev.myair.claude.formatUsd
import dev.myair.claude.subagentTokens
import dev.myair.editor.ClaudeSessionOpener
import dev.myair.editor.newSessionHereArgs
import dev.myair.editor.showNewSessionHereMenu
import dev.myair.editor.SessionTerminals
import dev.myair.editor.sessionIcon
import dev.myair.folders.ChangeSource
import dev.myair.folders.PlanStatus
import dev.myair.planview.PlanOpener
import dev.myair.planview.sessionFileOf
import dev.myair.prompt.showPromptPopup
import dev.myair.review.ReviewService
import dev.myair.reviewview.ReviewOpener
import dev.myair.reviewview.chooseProfile
import dev.myair.reviewview.prNumber
import dev.myair.reviewview.startReview
import dev.myair.schedule.RunRecord
import dev.myair.schedule.RunRecords
import dev.myair.schedule.ScheduledRuns
import dev.myair.schedule.ScheduledTask
import dev.myair.schedule.ScheduledTaskStore
import dev.myair.schedule.ui.openScheduledTasks
import dev.myair.service.ClaudeSessionsService
import dev.myair.service.LatestRead
import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.Homes
import dev.myair.toolwindow.PaneFont
import dev.myair.toolwindow.WrapLine
import dev.myair.toolwindow.openFile
import dev.myair.toolwindow.shortAge
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.beans.PropertyChangeListener
import java.nio.file.Path
import java.time.Instant
import javax.swing.AbstractAction
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import kotlin.io.path.isDirectory

class DashboardEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is DashboardVirtualFile
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = DashboardEditor(project, file as DashboardVirtualFile)
    override fun getEditorTypeId() = "myair-dashboard"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/**
 * Sessions Dashboard ("Dispatch Deck"): top Flight Strip, 3 lenses (Pulse, Open Work, Cleanup),
 * Master–Detail OnePixelSplitter, and passive Live Triage Inspector.
 */
class DashboardEditor(private val project: Project, private val file: DashboardVirtualFile) : UserDataHolderBase(), FileEditor {
    private val service = ClaudeSessionsService.getInstance()
    private val terminals = SessionTerminals.getInstance()
    private val reviews = ReviewService.getInstance()
    private val facts = GitFacts(Homes.myAir.resolve("dashboard-git.json"))
    private val store = AnalysisStore(Homes.myAir.resolve("analysis"))

    private var git: Map<String, Pair<ClaudeSession, Result<SessionGit>>> = emptyMap()
    private var inFlight: List<ClaudeSession>? = null
    private var analyses: Map<String, Analysis> = emptyMap()
    private val failures = HashMap<String, String>()
    private val analyzingSingle = HashSet<String>()
    private var run: AnalysisRun? = null
    private var runCandidateIds: Set<String> = emptySet()
    private var nothingToAnalyze = false
    private var staleOpen = false

    private val gitPool = AppExecutorUtil.createBoundedApplicationPoolExecutor("Sessions dashboard git", 1)
    private val storePool = AppExecutorUtil.createBoundedApplicationPoolExecutor("Session analyses store", 1)
    private val analysisPool = AppExecutorUtil.createBoundedApplicationPoolExecutor("Session analysis", 3)
    private val inspectorPool = AppExecutorUtil.createBoundedApplicationPoolExecutor("Dashboard inspector", 1)
    private val scheduledPool = AppExecutorUtil.createBoundedApplicationPoolExecutor("Dashboard scheduled", 1)
    private val worktreePool = AppExecutorUtil.createBoundedApplicationPoolExecutor("Dashboard worktrees", 1)

    private var currentLens: Lens = readStoredLastLens() ?: Lens.PULSE
    private var initialLensResolved = false
    private var userChoseLens = false
    private var filters = DashboardFilters(
        days = readStoredDays(),
        sort = readStoredSort(),
    )
    private var updatingControls = false

    private data class ScheduledSnapshot(
        val tasks: Result<List<ScheduledTask>>,
        val runsByTask: Map<String, List<RunRecord>>,
        val brokenRecords: Map<Path, String>,
    )

    private var scheduledSnapshot = ScheduledSnapshot(Result.success(emptyList()), emptyMap(), emptyMap())
    private var scheduledLoaded = false
    private var worktreeScan: WorktreeScan? = null
    private var worktreeGeneration = 0

    private data class WorktreeScanKey(
        val candidateDirs: Set<Path>,
        val sessionDirs: List<Triple<String, Path, Path>>,
        val settled: Set<String>,
        val liveCwds: Map<String, Path>,
        val runningDirs: List<Path>,
        val generation: Int,
        val serviceWorktreeGeneration: Int,
    )

    private data class WorktreeScanRequest(
        val key: WorktreeScanKey,
        val sessions: List<ClaudeSession>,
        val live: Map<String, LiveSession>,
    ) {
        override fun equals(other: Any?): Boolean = other is WorktreeScanRequest && key == other.key
        override fun hashCode(): Int = key.hashCode()
    }

    private sealed interface ItemKey {
        data class Session(val id: String) : ItemKey
        data class Plan(val folderId: String) : ItemKey
        data class Review(val folderId: String) : ItemKey
        data class Scheduled(val taskId: String) : ItemKey
        data class OrphanWorktree(val path: Path) : ItemKey
    }

    private data class InspectorRequest(
        val id: String,
        val lastMessage: Instant,
        val workDir: Path,
        val transcript: Path?,
        val changedFiles: List<Path>,
    )

    private data class InspectorDetails(
        val request: InspectorRequest,
        val preview: TranscriptPreview?,
        val gitState: Result<GitState?>?,
    )

    private var selectedKey: ItemKey? = null
    private var pendingAdvanceKey: ItemKey? = null
    private var orderedKeys: List<ItemKey> = emptyList()
    private var rowComponents: Map<ItemKey, SelectableRowPanel> = emptyMap()
    private var latestDeck: DispatchDeck? = null

    private val inspectorCache = LinkedHashMap<InspectorRequest, InspectorDetails>()
    private var currentInspector: InspectorDetails? = null
    private var inspectorLoadingId: String? = null
    private var renderedInspectorKey: Any? = null
    private var lastInspectedItem: ItemKey? = null
    private val expandedExchanges = HashSet<String>()

    // --- UI Containers ---
    private val rootPanel = JPanel(BorderLayout()).apply { background = DECK_BG }
    private val headerPanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        background = DECK_BAR
        border = JBUI.Borders.empty(6, 12, 6, 12)
    }
    private val headerTopRow = JPanel(BorderLayout()).apply {
        isOpaque = false
        alignmentX = 0f
    }
    private val lensTabsPanel = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply { isOpaque = false }
    private val headerActionsPanel = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(8), 0)).apply { isOpaque = false }
    private val flightStripPanel = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(2))).apply {
        isOpaque = false
        alignmentX = 0f
        border = JBUI.Borders.emptyTop(4)
    }

    private val projectBox = ComboBox<String>().apply {
        addActionListener {
            if (updatingControls) return@addActionListener
            val picked = selectedItem as? String
            val next = if (picked == null || picked == ALL_PROJECTS_LABEL) null else picked
            if (filters.project != next) {
                filters = filters.copy(project = next)
                rebuild()
            }
        }
    }
    private val analyzeBtn = JButton("Analyze visible").apply {
        isFocusable = false
        addActionListener { latestDeck?.let(::toggleBatchRun) }
    }
    private val headerStatusLabel = JBLabel("").apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
    }

    // Open Work filter controls (kept persistent so typing never resets focus).
    private val searchField = SearchTextField(false).apply {
        textEditor.emptyText.text = "Filter sessions… (/)"
        preferredSize = Dimension(JBUI.scale(220), preferredSize.height)
        addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = onQueryChanged()
            override fun removeUpdate(e: DocumentEvent) = onQueryChanged()
            override fun changedUpdate(e: DocumentEvent) = onQueryChanged()
        })
    }
    private val daysBox = ComboBox(DAYS.map { it.first }.toTypedArray()).apply {
        selectedIndex = DAYS.indexOfFirst { it.second == filters.days }.coerceAtLeast(0)
        addActionListener {
            if (updatingControls) return@addActionListener
            val picked = DAYS[selectedIndex].second
            if (filters.days != picked) {
                filters = filters.copy(days = picked)
                persistDays(picked)
                rebuild()
            }
        }
    }
    private val sortBtn = ActionLink(filters.sort.label) {
        val next = if (filters.sort == OpenSort.URGENT_FIRST) OpenSort.NEWEST_FIRST else OpenSort.URGENT_FIRST
        filters = filters.copy(sort = next)
        PropertiesComponent.getInstance().setValue(OPEN_SORT_KEY, next.name)
        rebuild()
    }
    private val signalPillsPanel = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2))).apply { isOpaque = false }
    private val openFilterBar = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
        border = JBUI.Borders.empty(6, 12, 6, 12)
        val top = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), JBUI.scale(2))).apply {
            isOpaque = false
            alignmentX = 0f
            add(searchField)
            add(daysBox)
            add(sortBtn)
        }
        signalPillsPanel.alignmentX = 0f
        add(top)
        add(signalPillsPanel)
    }

    private val cleanupBatchBar = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), JBUI.scale(4))).apply {
        isOpaque = false
        border = JBUI.Borders.empty(6, 12, 6, 12)
    }

    private val contextBarHost = JPanel(BorderLayout()).apply {
        background = DECK_BG
    }

    private val listContent = VerticalScrollPanel(fillHeight = true).apply {
        isFocusable = true
        border = JBUI.Borders.emptyBottom(12)
    }
    private val listScroll = JBScrollPane(listContent).apply {
        border = JBUI.Borders.empty()
        viewport.background = DECK_BG
    }
    private val leftPane = JPanel(BorderLayout()).apply {
        background = DECK_BG
        add(contextBarHost, BorderLayout.NORTH)
        add(listScroll, BorderLayout.CENTER)
    }

    private val inspectorBody = VerticalScrollPanel(fillHeight = false).apply {
        border = JBUI.Borders.empty(12, 14)
    }
    private val inspectorScroll = JBScrollPane(inspectorBody).apply {
        border = JBUI.Borders.empty()
        viewport.background = DECK_CARD
    }
    private val inspectorActionBar = JPanel(BorderLayout()).apply {
        background = DECK_BAR
        border = JBUI.Borders.empty(8, 12)
    }
    private val inspectorFooter = JPanel(BorderLayout()).apply {
        isOpaque = false
        add(thinDivider(), BorderLayout.NORTH)
        add(inspectorActionBar, BorderLayout.CENTER)
    }
    private val inspectorPane = JPanel(BorderLayout()).apply {
        background = DECK_CARD
        add(inspectorScroll, BorderLayout.CENTER)
        add(inspectorFooter, BorderLayout.SOUTH)
    }

    private val splitter = OnePixelSplitter(false, SPLIT_KEY, 0.58f).apply {
        firstComponent = leftPane
        secondComponent = inspectorPane
    }

    // --- Off-EDT LatestRead instances ---
    private val storeReads = LatestRead<Unit, Map<String, Analysis>>(
        storePool,
        { ApplicationManager.getApplication().invokeLater(it) { project.isDisposed } },
        { store.readAll() },
    ) { _, result ->
        analyses = result.getOrElse { e -> throw IllegalStateException("session analyses could not be read", e) }
        rebuild()
    }

    private val reads = LatestRead<List<ClaudeSession>, Map<String, Result<SessionGit>>>(
        gitPool,
        { ApplicationManager.getApplication().invokeLater(it) { project.isDisposed } },
        { asked -> facts.read(asked) { partial -> landPartial(asked, partial) } },
    ) { asked, result ->
        if (inFlight == asked) inFlight = null
        val loaded = result.getOrElse { e -> throw IllegalStateException("dashboard git facts failed", e) }
        git = asked.filter { it.id in loaded }.associate { it.id to (it to loaded.getValue(it.id)) }
        rebuild()
    }

    private val inspectorReads = LatestRead<InspectorRequest, InspectorDetails>(
        inspectorPool,
        { ApplicationManager.getApplication().invokeLater(it, ModalityState.any()) { project.isDisposed } },
        { req ->
            val preview = req.transcript?.let { readTranscriptPreview(it) }
            val gitState = if (req.workDir.isDirectory()) runCatching { Git.state(req.workDir) } else null
            InspectorDetails(req, preview, gitState)
        },
    ) { req, result ->
        if (inspectorLoadingId == req.id) inspectorLoadingId = null
        result.onSuccess { details ->
            putInspectorCache(req, details)
            if (selectedKey == ItemKey.Session(req.id)) {
                currentInspector = details
                rebuildInspector(force = true)
            }
        }.onFailure {
            if (selectedKey == ItemKey.Session(req.id)) {
                rebuildInspector(force = true)
            }
        }
    }

    private val scheduledReads = LatestRead<Unit, ScheduledSnapshot>(
        scheduledPool,
        { ApplicationManager.getApplication().invokeLater(it, ModalityState.any()) { project.isDisposed } },
        {
            val tasks = ScheduledTaskStore.INSTANCE.read()
            val runs = tasks.getOrNull().orEmpty().associate { it.id to RunRecords.INSTANCE.of(it.id) }
            ScheduledSnapshot(tasks, runs, RunRecords.INSTANCE.broken())
        },
    ) { _, result ->
        scheduledLoaded = true
        result.onSuccess { scheduledSnapshot = it }
        rebuild()
    }

    private val worktreeReads = LatestRead<WorktreeScanRequest, WorktreeScan>(
        worktreePool,
        { ApplicationManager.getApplication().invokeLater(it, ModalityState.any()) { project.isDisposed } },
        { req ->
            val mainRoots = collectMainRoots(req.key.candidateDirs)
            scanWorktrees(mainRoots, req.sessions, req.key.settled, req.live, req.key.runningDirs)
        },
    ) { _, result ->
        result.onSuccess {
            worktreeScan = it
            rebuild()
        }.onFailure { err ->
            worktreeScan = WorktreeScan(emptyMap(), emptyList(), listOf(err.message ?: err.toString()))
            rebuild()
        }
    }

    private val scheduledTimer = Timer(30_000) { scheduledReads.request(Unit) }

    private val partials = HashMap<String, Result<SessionGit>>()
    private var partialsQueued = false

    init {
        val north = JPanel(BorderLayout()).apply {
            isOpaque = false
            headerTopRow.add(lensTabsPanel, BorderLayout.WEST)
            headerTopRow.add(headerActionsPanel, BorderLayout.EAST)
            headerActionsPanel.add(projectBox)
            headerActionsPanel.add(analyzeBtn)
            headerActionsPanel.add(headerStatusLabel)
            headerPanel.add(headerTopRow)
            headerPanel.add(flightStripPanel)
            add(headerPanel, BorderLayout.CENTER)
            add(thinDivider(), BorderLayout.SOUTH)
        }
        rootPanel.add(north, BorderLayout.NORTH)
        rootPanel.add(splitter, BorderLayout.CENTER)

        installKeyboardShortcuts()
        service.subscribe(this, ::update)
        reviews.subscribe(this, ::update)
        terminals.subscribe(this) { updateWorktrees(); rebuild() }
        subscribeAppearance(this) { rebuild(forceInspector = true) }
        scheduledTimer.start()
        update()
    }

    private fun landPartial(asked: List<ClaudeSession>, partial: Map<String, Result<SessionGit>>) {
        if (partial.isEmpty()) return
        synchronized(partials) {
            partials += partial
            if (partialsQueued) return
            partialsQueued = true
        }
        ApplicationManager.getApplication().invokeLater({
            val landed = synchronized(partials) { HashMap(partials).also { partials.clear(); partialsQueued = false } }
            git = git + asked.filter { it.id in landed }.associate { it.id to (it to landed.getValue(it.id)) }
            rebuild()
        }) { project.isDisposed }
    }

    private fun update() {
        nothingToAnalyze = false
        storeReads.request(Unit)
        scheduledReads.request(Unit)
        updateWorktrees()
        val deck = buildDeck()
        // Ask GitFacts for every non-Pulse, non-settled session independent of active filters so switching filters has instant facts.
        val allNonPulse = allNonPulseSessions()
        if (allNonPulse != inFlight) {
            inFlight = allNonPulse
            reads.request(allNonPulse)
        }
        rebuild(deck)
    }

    private fun collectRunningDirsOnEdt(): List<Path> {
        val live = service.live
        val openTabDirs = ProjectManager.getInstance().openProjects.flatMap { p ->
            FileEditorManager.getInstance(p).openFiles.mapNotNull { sessionFileOf(it)?.cwd }
        }
        val detachedDirs = terminals.detached().map { it.second.cwd }
        val serviceRunning = service.listed.filter { it.id in live }.flatMap { listOf(it.cwd, it.workDir) }
        val liveCwds = live.values.map { it.cwd }
        return (serviceRunning + liveCwds + openTabDirs + detachedDirs).map { it.toAbsolutePath().normalize() }.distinct()
    }

    private fun collectCandidateDirsOnEdt(): Set<Path> {
        val sessionDirs = service.listed.flatMap { listOf(it.project, it.workDir) }
        val folderDirs = service.folders.all().mapNotNull { it.startDir?.let(Path::of) }.toList()
        val projectDirs = ProjectManager.getInstance().openProjects.mapNotNull { it.basePath?.let(Path::of) }
        return (sessionDirs + folderDirs + projectDirs).mapTo(LinkedHashSet()) { it.toAbsolutePath().normalize() }
    }

    private fun updateWorktrees(force: Boolean = false) {
        if (force) worktreeGeneration++
        val sessions = service.listed
        val live = service.live
        val settled = service.pins.settled + sessions.filter(service.folders::inSettledPlan).map { it.id }
        val runningDirs = collectRunningDirsOnEdt()
        val candidates = collectCandidateDirsOnEdt()
        val key = WorktreeScanKey(
            candidateDirs = candidates,
            sessionDirs = sessions.map { Triple(it.id, it.cwd, it.workDir) },
            settled = settled,
            liveCwds = live.mapValues { it.value.cwd },
            runningDirs = runningDirs,
            generation = worktreeGeneration,
            serviceWorktreeGeneration = service.worktreeGeneration,
        )
        val req = WorktreeScanRequest(key, sessions, live)
        if (force || worktreeReads.asked != req) {
            worktreeReads.request(req)
        }
    }

    private fun allNonPulseSessions(): List<ClaudeSession> {
        val listed = service.listed
        val settled = service.pins.settled
        val live = service.live
        val unread = service.unread
        val detached = terminals.detachedTimes()
        return listed.filter { s ->
            if (s.id in settled || service.folders.inSettledPlan(s)) return@filter false
            val st = live[s.id]?.status
            val inPulse = st == SessionStatus.NEEDS_INPUT ||
                st == SessionStatus.WORKING ||
                (s.id in unread) ||
                (s.id in detached)
            !inPulse
        }
    }

    private fun buildDeck(now: Instant = Instant.now()): DispatchDeck {
        val listed = service.listed
        val current = listed.associateBy { it.id }
        val fresh = git.filterValues { (read, _) ->
            current[read.id]?.let { it.lastMessage == read.lastMessage && it.changedFiles == read.changedFiles } == true
        }
        val plansAttention = planAttentionsOf(service.folders)
        val reviewsAttention = reviewAttentionsOf(service.folders, reviews.reviews, reviews.liveJobs)
        val scheduledAlerts = scheduledSnapshot.tasks.getOrNull()?.let { tasks ->
            scheduledAlertsOf(tasks, scheduledSnapshot.runsByTask, service.unread)
        }.orEmpty()
        return dispatchDeckOf(
            sessions = listed,
            live = service.live,
            settled = service.pins.settled,
            unread = service.unread,
            folders = service.folders,
            git = fresh.mapValues { it.value.second },
            analyses = analyses,
            failures = failures,
            filters = filters,
            now = now,
            detachedTimes = terminals.detachedTimes(),
            plansAttention = plansAttention,
            reviewsAttention = reviewsAttention,
            scheduledAlerts = scheduledAlerts,
            orphanedWorktrees = worktreeScan?.orphaned.orEmpty(),
            worktreeStatuses = worktreeScan?.sessionWorktrees.orEmpty(),
        )
    }

    private fun rebuild(deck: DispatchDeck = buildDeck(), forceInspector: Boolean = false) {
        val now = Instant.now()
        latestDeck = deck

        if (!initialLensResolved && service.loaded && !userChoseLens) {
            if (scheduledLoaded) initialLensResolved = true
            currentLens = defaultLens(deck.pulse, readStoredLastLens())
        }

        rebuildHeader(deck)
        rebuildContextBar(deck)

        val savedScroll = listScroll.verticalScrollBar.value
        rebuildList(deck, now)
        reconcileSelection()
        updateRowSelectionVisuals()

        listContent.validate()
        val maxScroll = (listScroll.verticalScrollBar.maximum - listScroll.verticalScrollBar.visibleAmount).coerceAtLeast(0)
        listScroll.verticalScrollBar.value = savedScroll.coerceIn(0, maxScroll)
        ApplicationManager.getApplication().invokeLater({
            if (project.isDisposed) return@invokeLater
            val maxAfter = (listScroll.verticalScrollBar.maximum - listScroll.verticalScrollBar.visibleAmount).coerceAtLeast(0)
            listScroll.verticalScrollBar.value = savedScroll.coerceIn(0, maxAfter)
        }, ModalityState.any())

        requestInspectorForSelection()
        rebuildInspector(force = forceInspector)
    }

    private fun rebuildHeader(deck: DispatchDeck) {
        lensTabsPanel.removeAll()
        lensTabsPanel.add(LensTabButton("Pulse", deck.pulse.count, currentLens == Lens.PULSE) { selectLens(Lens.PULSE) })
        lensTabsPanel.add(LensTabButton("Open Work", deck.openWork.totalShown, currentLens == Lens.OPEN_WORK) { selectLens(Lens.OPEN_WORK) })
        lensTabsPanel.add(LensTabButton("Cleanup", deck.cleanup.totalCount, currentLens == Lens.CLEANUP) { selectLens(Lens.CLEANUP) })
        PaneFont.growAll(lensTabsPanel)
        lensTabsPanel.revalidate()
        lensTabsPanel.repaint()

        val projectItems = listOf(ALL_PROJECTS_LABEL) + deck.projects
        val targetProject = filters.project ?: ALL_PROJECTS_LABEL
        updatingControls = true
        try {
            val currentModel = (0 until projectBox.itemCount).map { projectBox.getItemAt(it) }
            if (currentModel != projectItems) {
                projectBox.model = DefaultComboBoxModel(projectItems.toTypedArray())
            }
            projectBox.selectedItem = if (targetProject in projectItems) targetProject else ALL_PROJECTS_LABEL
        } finally {
            updatingControls = false
        }

        val running = run
        analyzeBtn.text = if (running != null) "Cancel" else "Analyze visible"
        analyzeBtn.isEnabled = running != null || currentLens != Lens.PULSE || analysisCandidatesForCurrentLens(deck).isNotEmpty()
        headerStatusLabel.text = when {
            running != null -> "Analyzing ${running.done}/${running.total}"
            analyzingSingle.isNotEmpty() -> "Analyzing ${analyzingSingle.size} session…"
            nothingToAnalyze -> "Nothing to analyze"
            deck.flights.gitChecking > 0 -> "Checking git ${deck.gitTotal - deck.flights.gitChecking}/${deck.gitTotal}"
            else -> ""
        }

        flightStripPanel.removeAll()
        val f = deck.flights
        flightStripPanel.add(FlightCounterChip("Needs Me", f.needsInput, TONE_AMBER, "Live sessions waiting for input") {
            jumpToPulse { deck.pulse.needsYou.firstOrNull { it.status == SessionStatus.NEEDS_INPUT }?.let { ItemKey.Session(it.session.id) } }
        })
        flightStripPanel.add(FlightCounterChip("Unread", f.unread, TONE_BLUE, "Idle sessions with unread output") {
            jumpToPulse { deck.pulse.needsYou.firstOrNull { it.unread }?.let { ItemKey.Session(it.session.id) } }
        })
        flightStripPanel.add(FlightCounterChip("Working", f.working, TONE_ORANGE, "Live working sessions") {
            jumpToPulse { deck.pulse.working.firstOrNull { it.status == SessionStatus.WORKING }?.let { ItemKey.Session(it.session.id) } }
        })
        flightStripPanel.add(FlightCounterChip("Detached", f.detached, TONE_NEUTRAL, "Detached processes running without a tab") {
            jumpToPulse { (deck.pulse.needsYou + deck.pulse.working).firstOrNull { it.detached }?.let { ItemKey.Session(it.session.id) } }
        })
        flightStripPanel.add(FlightCounterChip("Review Blockers", f.reviewBlockers, TONE_AMBER, "Standing review blockers") {
            jumpToPulse { deck.pulse.reviewsAttention.firstOrNull()?.let { ItemKey.Review(it.folderId) } }
        })
        flightStripPanel.add(FlightCounterChip("Plan Waiting", f.waitingPlanTasks, TONE_AMBER, "Plan tasks waiting or blocked") {
            jumpToPulse { deck.pulse.plansAttention.firstOrNull()?.let { ItemKey.Plan(it.folderId) } }
        })
        flightStripPanel.add(FlightCounterChip("Failed Tasks", f.failedScheduled, TONE_RED, "Failed scheduled tasks") {
            jumpToPulse { deck.pulse.scheduledAlerts.firstOrNull { it.failed }?.let { ItemKey.Scheduled(it.taskId) } }
        })
        flightStripPanel.add(FlightCounterChip("Ready to Clean", f.readyToClean, TONE_GREEN, "Merged, Haiku-done, or stale sessions") {
            selectLens(Lens.CLEANUP)
        })
        PaneFont.growAll(flightStripPanel)
        flightStripPanel.revalidate()
        flightStripPanel.repaint()
    }

    private fun rebuildContextBar(deck: DispatchDeck) {
        contextBarHost.removeAll()
        when (currentLens) {
            Lens.PULSE -> {}
            Lens.OPEN_WORK -> {
                sortBtn.text = filters.sort.label
                signalPillsPanel.removeAll()
                for (sig in SignalFilter.entries) {
                    signalPillsPanel.add(FilterPill(sig.label, filters.signal == sig) {
                        if (filters.signal != sig) {
                            filters = filters.copy(signal = sig)
                            rebuild()
                        }
                    })
                }
                PaneFont.growAll(signalPillsPanel)
                contextBarHost.add(openFilterBar, BorderLayout.CENTER)
                contextBarHost.add(thinDivider(), BorderLayout.SOUTH)
            }
            Lens.CLEANUP -> {
                cleanupBatchBar.removeAll()
                cleanupBatchBar.layout = BorderLayout()
                val mergedIds = deck.cleanup.merged.map { it.row.session.id }
                val doneIds = deck.cleanup.haikuDone.map { it.row.session.id }
                val staleIds = deck.cleanup.stale.map { it.row.session.id }
                val removableTargets = batchRemovalTargets(
                    deck.cleanup.merged + deck.cleanup.haikuDone,
                    protectedSessionDirs(deck),
                )
                val buttons = listOf(
                    JButton("Settle merged (${mergedIds.size})").apply {
                        isFocusable = false
                        isEnabled = mergedIds.isNotEmpty()
                        addActionListener { service.updatePins { it.settle(mergedIds) } }
                    },
                    JButton("Settle & remove clean worktrees (${removableTargets.size})").apply {
                        isFocusable = false
                        isEnabled = removableTargets.isNotEmpty()
                        addActionListener { confirmAndRemoveWorktrees(removableTargets, settleSessions = true) }
                    },
                    JButton("Clean Up Worktrees...").apply {
                        isFocusable = false
                        toolTipText = "Preview merged, empty, stale, and blocked worktrees with optional branch deletion"
                        addActionListener {
                            showWorktreeCleanup(project, collectCandidateDirsOnEdt()) { report ->
                                val removedPaths = report.outcomes
                                    .filter { it.worktreeRemoved }
                                    .map { it.candidate.tree.path }
                                if (removedPaths.isNotEmpty()) {
                                    worktreeScan = worktreeScan?.withoutWorktrees(removedPaths)
                                } else {
                                    updateWorktrees(force = true)
                                }
                                rebuild(forceInspector = true)
                            }
                        }
                    },
                    JButton("Settle Haiku done (${doneIds.size})").apply {
                        isFocusable = false
                        isEnabled = doneIds.isNotEmpty()
                        addActionListener { service.updatePins { it.settle(doneIds) } }
                    },
                    JButton("Settle stale (${staleIds.size})").apply {
                        isFocusable = false
                        isEnabled = staleIds.isNotEmpty()
                        addActionListener {
                            if (Messages.showYesNoDialog(project, "Settle ${staleIds.size} stale sessions?", "Settle Stale Sessions", null) == Messages.YES) {
                                service.updatePins { it.settle(staleIds) }
                            }
                        }
                    },
                )
                cleanupBatchBar.add(WrapLine(buttons, hgap = JBUI.scale(8), vgap = JBUI.scale(4)), BorderLayout.CENTER)
                PaneFont.growAll(cleanupBatchBar)
                contextBarHost.add(cleanupBatchBar, BorderLayout.CENTER)
                contextBarHost.add(thinDivider(), BorderLayout.SOUTH)
            }
        }
        contextBarHost.revalidate()
        contextBarHost.repaint()
    }

    private fun rebuildList(deck: DispatchDeck, now: Instant) {
        listContent.removeAll()
        val keys = ArrayList<ItemKey>()
        val rows = HashMap<ItemKey, SelectableRowPanel>()

        fun addSessionRow(
            session: ClaudeSession,
            status: SessionStatus?,
            unread: Boolean,
            pills: PillCap,
            subtitle: String?,
            accent: java.awt.Color?,
            trailing: JComponent? = null,
        ) {
            val key = ItemKey.Session(session.id)
            keys += key
            val panel = sessionListRow(
                session = session,
                status = status,
                unread = unread,
                pills = pills,
                subtitle = subtitle,
                accent = accent,
                projColor = cachedProjectColor(session) { listContent.repaint() },
                now = now,
                onSelect = { selectItem(key) },
                onOpen = { openItem(key) },
                trailingAction = trailing,
            )
            rows[key] = panel
            listContent.add(panel)
        }

        when (currentLens) {
            Lens.PULSE -> {
                val pulse = deck.pulse
                val scheduledReadErr = scheduledSnapshot.tasks.exceptionOrNull()
                val brokenRecords = scheduledSnapshot.brokenRecords
                if (pulse.isEmpty && scheduledReadErr == null && brokenRecords.isEmpty()) {
                    listContent.add(buildPulseEmptyState())
                } else {
                    if (pulse.needsYou.isNotEmpty()) {
                        listContent.add(listSectionHeader("Needs You Now", pulse.needsYou.size, TONE_AMBER))
                        for (item in pulse.needsYou) {
                            val sub = listOfNotNull(
                                item.waitingFor?.let { "waiting: $it" },
                                if (item.unread) "unread output" else null,
                                item.detachedSince?.let { "detached ${shortAge(it, now)}" },
                            ).joinToString(" · ").ifEmpty { null }
                            addSessionRow(
                                session = item.session,
                                status = item.status,
                                unread = item.unread,
                                pills = PillCap(emptyList(), 0, false),
                                subtitle = sub,
                                accent = pulseAccentFor(item),
                            )
                        }
                    }
                    if (pulse.working.isNotEmpty()) {
                        listContent.add(listSectionHeader("Working & Detached", pulse.working.size, TONE_ORANGE))
                        for (item in pulse.working) {
                            val sub = listOfNotNull(
                                if (item.status == SessionStatus.WORKING) "working" else "idle",
                                item.detachedSince?.let { "detached ${shortAge(it, now)}" },
                            ).joinToString(" · ")
                            addSessionRow(
                                session = item.session,
                                status = item.status,
                                unread = item.unread,
                                pills = PillCap(emptyList(), 0, false),
                                subtitle = sub,
                                accent = pulseAccentFor(item),
                            )
                        }
                    }
                    val plansAndReviewsCount = pulse.plansAttention.size + pulse.reviewsAttention.size
                    if (plansAndReviewsCount > 0) {
                        listContent.add(listSectionHeader("Plans & Reviews Attention", plansAndReviewsCount, TONE_AMBER))
                        for (plan in pulse.plansAttention) {
                            val key = ItemKey.Plan(plan.folderId)
                            keys += key
                            val pills = buildList {
                                if (plan.blockedCount > 0) add(Triple("${plan.blockedCount} blocked", TONE_RED, null))
                                if (plan.waitingCount > 0) add(Triple("${plan.waitingCount} waiting", TONE_AMBER, null))
                            }
                            val taskSummary = plan.tasks.take(2).joinToString(", ") { "${it.id} ${it.title}" }
                            val panel = attentionListRow(
                                icon = AllIcons.Nodes.Folder,
                                title = plan.name,
                                pills = pills,
                                subtitle = "${plan.path} · $taskSummary",
                                trailingText = plan.project,
                                accent = if (plan.blockedCount > 0) TONE_RED.fg else TONE_AMBER.fg,
                                boldTitle = true,
                                onSelect = { selectItem(key) },
                                onOpen = { openItem(key) },
                            )
                            rows[key] = panel
                            listContent.add(panel)
                        }
                        for (rev in pulse.reviewsAttention) {
                            val key = ItemKey.Review(rev.folderId)
                            keys += key
                            val pills = buildList {
                                if (rev.error != null) add(Triple("unreadable", TONE_RED, rev.error))
                                if (rev.blockerCount > 0) add(Triple("${rev.blockerCount} blocker" + if (rev.blockerCount == 1) "" else "s", TONE_AMBER, null))
                                if (rev.activeRunCount > 0) add(Triple("${rev.activeRunCount} running", TONE_ORANGE, null))
                            }
                            val panel = attentionListRow(
                                icon = dev.myair.editor.REVIEW_ICON,
                                title = rev.name,
                                pills = pills,
                                subtitle = rev.error ?: "${rev.branch} → ${rev.base}",
                                trailingText = rev.project,
                                accent = when {
                                    rev.error != null -> TONE_RED.fg
                                    rev.blockerCount > 0 -> TONE_AMBER.fg
                                    else -> TONE_ORANGE.fg
                                },
                                boldTitle = rev.blockerCount > 0 || rev.error != null,
                                onSelect = { selectItem(key) },
                                onOpen = { openItem(key) },
                            )
                            rows[key] = panel
                            listContent.add(panel)
                        }
                    }
                    if (pulse.scheduledAlerts.isNotEmpty() || scheduledReadErr != null || brokenRecords.isNotEmpty()) {
                        listContent.add(listSectionHeader("Scheduled Tasks Alerts", pulse.scheduledAlerts.size, TONE_RED))
                        scheduledReadErr?.let { err ->
                            listContent.add(JBLabel("Cannot read scheduled tasks: ${err.message ?: err}").apply {
                                foreground = TONE_RED.fg
                                border = JBUI.Borders.empty(4, 16)
                                alignmentX = 0f
                            })
                        }
                        if (brokenRecords.isNotEmpty()) {
                            listContent.add(JBLabel("${brokenRecords.size} malformed scheduled run record(s): ${brokenRecords.values.first()}").apply {
                                foreground = TONE_RED.fg
                                border = JBUI.Borders.empty(4, 16)
                                alignmentX = 0f
                            })
                        }
                        for (alert in pulse.scheduledAlerts) {
                            val key = ItemKey.Scheduled(alert.taskId)
                            keys += key
                            val pills = buildList {
                                if (alert.failed) add(Triple("failed", TONE_RED, alert.error))
                                if (alert.unread) add(Triple("unread", TONE_BLUE, null))
                            }
                            val panel = attentionListRow(
                                icon = AllIcons.Actions.Execute,
                                title = alert.name,
                                pills = pills,
                                subtitle = alert.error ?: "${alert.schedule} · ${alert.directory ?: "(first open project)"}",
                                trailingText = shortAge(alert.timestamp, now),
                                accent = if (alert.failed) TONE_RED.fg else TONE_BLUE.fg,
                                boldTitle = alert.unread || alert.failed,
                                onSelect = { selectItem(key) },
                                onOpen = { openItem(key) },
                            )
                            rows[key] = panel
                            listContent.add(panel)
                        }
                    }
                }
            }
            Lens.OPEN_WORK -> {
                val areas = deck.openWork.areas
                if (areas.isEmpty()) {
                    listContent.add(buildOpenWorkEmptyState(deck.openWork.totalBeforeFilter))
                } else {
                    for (area in areas) {
                        listContent.add(areaGroupHeader(area.name, area.rows.size))
                        for (row in area.rows) {
                            val s = row.session
                            val subtitle = (row.analysis as? RowAnalysis.Current)?.takeIf { it.verdict != Verdict.DONE }?.let { "Left: ${it.left}" }
                                ?: s.lastBranch?.let { "branch: $it" }
                            addSessionRow(
                                session = s,
                                status = service.live[s.id]?.status,
                                unread = s.id in service.unread,
                                pills = cappedPills(row.chips),
                                subtitle = subtitle,
                                accent = semanticAccentFor(row),
                            )
                        }
                    }
                }
            }
            Lens.CLEANUP -> {
                val cleanup = deck.cleanup
                val scanErrors = worktreeScan?.errors.orEmpty()
                if (cleanup.totalCount == 0 && scanErrors.isEmpty()) {
                    listContent.add(buildCleanupEmptyState())
                } else {
                    fun cleanupSubtitle(item: CleanupRow): String? {
                        val branch = item.row.session.lastBranch
                        val wt = item.worktree?.let { status ->
                            val dir = status.path.fileName?.toString() ?: status.path.toString()
                            when (val el = status.eligibility) {
                                WorktreeEligibility.Eligible -> "clean worktree: $dir"
                                is WorktreeEligibility.Ineligible -> "worktree $dir (${el.reason})"
                            }
                        }
                        return listOfNotNull(branch, wt).joinToString(" · ").ifEmpty { null }
                    }
                    if (cleanup.merged.isNotEmpty()) {
                        listContent.add(listSectionHeader("Merged", cleanup.merged.size, TONE_GREEN))
                        for (item in cleanup.merged) {
                            val r = item.row
                            addSessionRow(
                                session = r.session,
                                status = service.live[r.session.id]?.status,
                                unread = r.session.id in service.unread,
                                pills = cappedPills(r.chips),
                                subtitle = cleanupSubtitle(item),
                                accent = semanticAccentFor(r),
                            )
                        }
                    }
                    if (cleanup.haikuDone.isNotEmpty()) {
                        listContent.add(listSectionHeader("Haiku Done", cleanup.haikuDone.size, TONE_GREEN))
                        for (item in cleanup.haikuDone) {
                            val r = item.row
                            addSessionRow(
                                session = r.session,
                                status = service.live[r.session.id]?.status,
                                unread = r.session.id in service.unread,
                                pills = cappedPills(r.chips),
                                subtitle = cleanupSubtitle(item),
                                accent = semanticAccentFor(r),
                            )
                        }
                    }
                    if (cleanup.stale.isNotEmpty()) {
                        val toggle = ActionLink(if (staleOpen) "Collapse" else "Show (${cleanup.stale.size})") {
                            staleOpen = !staleOpen
                            rebuild()
                        }
                        listContent.add(listSectionHeader("Stale", cleanup.stale.size, TONE_NEUTRAL, toggle))
                        if (staleOpen || (cleanup.merged.isEmpty() && cleanup.haikuDone.isEmpty() && cleanup.orphanedWorktrees.isEmpty())) {
                            for (item in cleanup.stale) {
                                val r = item.row
                                addSessionRow(
                                    session = r.session,
                                    status = service.live[r.session.id]?.status,
                                    unread = r.session.id in service.unread,
                                    pills = cappedPills(r.chips),
                                    subtitle = cleanupSubtitle(item),
                                    accent = semanticAccentFor(r),
                                )
                            }
                        }
                    }
                    if (cleanup.orphanedWorktrees.isNotEmpty() || scanErrors.isNotEmpty()) {
                        val removableOrphans = cleanup.orphanedWorktrees.filter { it.removable }
                        val dirtyOrphans = cleanup.orphanedWorktrees.filter { !it.locked && !it.clean }
                        val headerLinks = buildList<JComponent> {
                            if (removableOrphans.isNotEmpty()) {
                                add(ActionLink("Remove all clean (${removableOrphans.size})") {
                                    confirmAndRemoveOrphaned(removableOrphans)
                                })
                            }
                            if (dirtyOrphans.isNotEmpty()) {
                                add(ActionLink("Force remove uncommitted (${dirtyOrphans.size})") {
                                    confirmAndForceRemoveOrphaned(dirtyOrphans)
                                })
                            }
                        }
                        val headerTrailing: JComponent? = when (headerLinks.size) {
                            0 -> null
                            1 -> headerLinks.single()
                            else -> JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(10), 0)).apply {
                                isOpaque = false
                                headerLinks.forEach(::add)
                            }
                        }
                        listContent.add(listSectionHeader("Orphaned Worktrees", cleanup.orphanedWorktrees.size, TONE_NEUTRAL, headerTrailing))
                        for (err in scanErrors) {
                            listContent.add(JBLabel(err).apply {
                                foreground = TONE_RED.fg
                                border = JBUI.Borders.empty(2, 16)
                                alignmentX = 0f
                            })
                        }
                        for (wt in cleanup.orphanedWorktrees) {
                            val key = ItemKey.OrphanWorktree(wt.path)
                            keys += key
                            val pills = buildList {
                                if (wt.locked) add(Triple("locked", TONE_AMBER, "Worktree is locked"))
                                if (wt.clean) add(Triple("clean", TONE_GREEN, null))
                                else add(Triple("uncommitted", TONE_ORANGE, "Worktree has uncommitted changes"))
                            }
                            val removeLink = when {
                                wt.removable -> ActionLink("Remove") { confirmAndRemoveSingleOrphaned(wt) }
                                !wt.locked && !wt.clean -> ActionLink("Force Remove") { confirmAndForceRemoveOrphaned(listOf(wt)) }
                                else -> null
                            }
                            val panel = attentionListRow(
                                icon = AllIcons.Vcs.Branch,
                                title = wt.path.fileName?.toString() ?: wt.path.toString(),
                                pills = pills,
                                subtitle = "${wt.branch ?: "detached"} · ${wt.path}",
                                trailingText = projectName(wt.mainRoot),
                                accent = if (wt.removable) TONE_GREEN.fg else TONE_ORANGE.fg,
                                trailingAction = removeLink,
                                onSelect = { selectItem(key) },
                                onOpen = { openItem(key) },
                            )
                            rows[key] = panel
                            listContent.add(panel)
                        }
                    }
                }
            }
        }

        orderedKeys = keys
        rowComponents = rows
        listContent.add(Box.createVerticalGlue())
        PaneFont.growAll(listContent)
        listContent.revalidate()
        listContent.repaint()
    }

    private fun buildPulseEmptyState(): JComponent = emptyCard(
        "All clear — nothing waiting on you.",
        ActionLink("Open Work") { selectLens(Lens.OPEN_WORK) },
        ActionLink("New Session with Prompt") {
            if (project.basePath != null) showPromptPopup(project)
            else Messages.showInfoMessage(project, "Open a project folder first.", "New Session")
        },
    )

    private fun buildOpenWorkEmptyState(totalBeforeFilter: Int): JComponent = if (totalBeforeFilter == 0) {
        emptyCard("No open work — everything is settled or ready to clean.")
    } else {
        emptyCard(
            "No sessions match the current filters.",
            ActionLink("Reset filters") {
                updatingControls = true
                try {
                    searchField.text = ""
                    filters = DashboardFilters(days = null, project = null, signal = SignalFilter.ALL, query = "", sort = filters.sort)
                    daysBox.selectedIndex = DAYS.indexOfFirst { it.second == null }.coerceAtLeast(0)
                } finally {
                    updatingControls = false
                }
                persistDays(null)
                rebuild()
            },
        )
    }

    private fun buildCleanupEmptyState(): JComponent =
        emptyCard("Everything is tidy — no merged branches or completed sessions waiting.")

    private fun emptyCard(message: String, vararg links: JComponent): JComponent {
        return JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            alignmentX = 0f
            border = JBUI.Borders.empty(36, 24)
            add(JBLabel(message).apply {
                alignmentX = 0f
                foreground = UIUtil.getContextHelpForeground()
                font = JBUI.Fonts.label(14f)
            })
            if (links.isNotEmpty()) {
                val bar = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(12), JBUI.scale(8))).apply {
                    isOpaque = false
                    alignmentX = 0f
                    links.forEach(::add)
                }
                add(bar)
            }
        }
    }

    private fun reconcileSelection() {
        val pending = pendingAdvanceKey
        pendingAdvanceKey = null
        selectedKey = when {
            pending != null && pending in orderedKeys -> pending
            selectedKey != null && selectedKey in orderedKeys -> selectedKey
            else -> orderedKeys.firstOrNull()
        }
    }

    private fun updateRowSelectionVisuals() {
        for ((key, comp) in rowComponents) {
            comp.selected = key == selectedKey
        }
    }

    private fun selectItem(key: ItemKey, scrollIntoView: Boolean = false) {
        if (selectedKey != key) {
            selectedKey = key
            updateRowSelectionVisuals()
            requestInspectorForSelection()
            rebuildInspector(force = true)
        }
        if (scrollIntoView) {
            rowComponents[key]?.let { comp ->
                comp.scrollRectToVisible(java.awt.Rectangle(0, 0, comp.width, comp.height))
            }
        }
        IdeFocusManager.getInstance(project).requestFocus(listContent, true)
    }

    private fun requestInspectorForSelection() {
        val sessionId = (selectedKey as? ItemKey.Session)?.id ?: run {
            currentInspector = null
            inspectorLoadingId = null
            return
        }
        val session = service.listed.firstOrNull { it.id == sessionId } ?: run {
            currentInspector = null
            inspectorLoadingId = null
            return
        }
        val req = InspectorRequest(session.id, session.lastMessage, session.workDir, session.transcript, session.changedFiles)
        val cached = inspectorCache[req]
        if (cached != null) {
            currentInspector = cached
            inspectorLoadingId = null
            return
        }
        currentInspector = null
        inspectorLoadingId = session.id
        if (inspectorReads.asked != req) {
            inspectorReads.request(req)
        }
    }

    private fun putInspectorCache(req: InspectorRequest, details: InspectorDetails) {
        inspectorCache.remove(req)
        inspectorCache[req] = details
        while (inspectorCache.size > INSPECTOR_CACHE_MAX) {
            val oldest = inspectorCache.entries.first().key
            inspectorCache.remove(oldest)
        }
    }

    private fun rebuildInspector(force: Boolean = false) {
        val key = selectedKey
        val now = Instant.now()
        if (key == null) {
            val snap = listOf("empty", currentLens)
            if (!force && snap == renderedInspectorKey) return
            renderedInspectorKey = snap
            inspectorBody.removeAll()
            inspectorBody.add(wrappedText("Select a row to inspect details, transcript tail, and git changes without waking claude.", muted = true))
            inspectorBody.add(Box.createVerticalGlue())
            inspectorActionBar.removeAll()
            refreshInspectorPanels()
            return
        }

        when (key) {
            is ItemKey.Session -> renderSessionInspector(key.id, now, force)
            is ItemKey.Plan -> renderPlanInspector(key.folderId, force)
            is ItemKey.Review -> renderReviewInspector(key.folderId, force)
            is ItemKey.Scheduled -> renderScheduledInspector(key.taskId, now, force)
            is ItemKey.OrphanWorktree -> renderWorktreeInspector(key.path, force)
        }
    }

    private fun renderSessionInspector(sessionId: String, now: Instant, force: Boolean) {
        val session = service.listed.firstOrNull { it.id == sessionId } ?: run {
            selectedKey = null
            rebuildInspector(force = true)
            return
        }
        val liveEntry = service.live[session.id]
        val unread = session.id in service.unread
        val row = findRowFor(session.id)
        val gitResult = git[session.id]?.takeIf { (read, _) ->
            read.lastMessage == session.lastMessage && read.changedFiles == session.changedFiles
        }?.second
        val analysis = row?.analysis ?: when {
            session.id in failures -> RowAnalysis.Failed(failures.getValue(session.id))
            else -> analyses[session.id]?.takeIf { it.lastMessage == session.lastMessage }
                ?.let { RowAnalysis.Current(it.verdict, it.left) } ?: RowAnalysis.None
        }
        val details = currentInspector?.takeIf { it.request.id == session.id && it.request.lastMessage == session.lastMessage }
        val loading = inspectorLoadingId == session.id
        val isAnalyzing = session.id in analyzingSingle || (run != null && session.id in runCandidateIds && analysis is RowAnalysis.None)
        val expanded = session.id in expandedExchanges
        val detached = session.id in terminals.detachedTimes()
        val worktreeStatus = worktreeScan?.sessionWorktrees?.get(session.id)
        val snap = listOf(
            session, liveEntry, unread, row?.chips, analysis, details, loading, isAnalyzing, expanded, detached,
            worktreeStatus, shortAge(session.lastMessage, now),
        )
        if (!force && snap == renderedInspectorKey) return
        renderedInspectorKey = snap

        inspectorBody.removeAll()
        addSessionHeaderCard(session, liveEntry, unread, row, detached, now)
        addWorkspaceCard(session, details)
        addContextUsageCard(session)
        addHaikuAnalysisCard(session, analysis, isAnalyzing)
        session.brief?.let { addBriefCard(it) }
        addLastExchangeCard(session, details, loading, expanded)
        addGitChangesCard(session, row, gitResult, details)
        inspectorBody.add(Box.createVerticalGlue())

        addSessionActionBar(session, details, detached, isAnalyzing, worktreeStatus)
        refreshInspectorPanels()
    }

    private fun renderPlanInspector(folderId: String, force: Boolean) {
        val plan = latestDeck?.pulse?.plansAttention?.firstOrNull { it.folderId == folderId } ?: run {
            selectedKey = null
            rebuildInspector(force = true)
            return
        }
        val snap = listOf("plan", plan)
        if (!force && snap == renderedInspectorKey) return
        renderedInspectorKey = snap

        inspectorBody.removeAll()
        inspectorBody.add(inspectorCard { card ->
            val pills = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                isOpaque = false
                alignmentX = 0f
                plan.project?.let { add(StatusPill(it, TONE_NEUTRAL)) }
                if (plan.blockedCount > 0) add(StatusPill("${plan.blockedCount} blocked", TONE_RED))
                if (plan.waitingCount > 0) add(StatusPill("${plan.waitingCount} waiting", TONE_AMBER))
            }
            card.add(pills)
            card.add(Box.createVerticalStrut(JBUI.scale(6)))
            card.add(wrappedText(plan.name, bold = true))
            card.add(Box.createVerticalStrut(JBUI.scale(3)))
            card.add(wrappedText(plan.path, muted = true))
        })
        plan.description?.takeIf { it.isNotBlank() }?.let { desc ->
            inspectorBody.add(inspectorCard("Description") { card ->
                card.add(wrappedText(truncatePreview(desc, REPLY_PREVIEW_LIMIT)))
            })
        }
        inspectorBody.add(inspectorCard("Tasks Waiting or Blocked") { card ->
            for (task in plan.tasks) {
                val tone = if (task.status == PlanStatus.BLOCKED) TONE_RED else TONE_AMBER
                val line = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                    isOpaque = false
                    alignmentX = 0f
                    add(StatusPill(task.status.label, tone))
                    add(JBLabel("${task.id} ${task.title}").apply { font = JBUI.Fonts.label().asBold() })
                }
                card.add(line)
                task.next?.let { next ->
                    card.add(wrappedText("Next: $next", muted = true))
                }
                card.add(Box.createVerticalStrut(JBUI.scale(6)))
            }
        })
        inspectorBody.add(Box.createVerticalGlue())
        setActionBarButtons(listOf(
            JButton("Open Plan (↵)").apply {
                isFocusable = false
                addActionListener { PlanOpener.open(project, plan.folderId) }
            },
            JButton("Settle").apply {
                isFocusable = false
                addActionListener {
                    service.updateFolders(ChangeSource.UI) { it.setPlanSettled(plan.folderId, true) }
                }
            },
        ))
        refreshInspectorPanels()
    }

    private fun renderReviewInspector(folderId: String, force: Boolean) {
        val rev = latestDeck?.pulse?.reviewsAttention?.firstOrNull { it.folderId == folderId } ?: run {
            selectedKey = null
            rebuildInspector(force = true)
            return
        }
        val snap = listOf("review", rev)
        if (!force && snap == renderedInspectorKey) return
        renderedInspectorKey = snap

        inspectorBody.removeAll()
        inspectorBody.add(inspectorCard { card ->
            val pills = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                isOpaque = false
                alignmentX = 0f
                rev.project?.let { add(StatusPill(it, TONE_NEUTRAL)) }
                if (rev.error != null) add(StatusPill("unreadable", TONE_RED, rev.error))
                if (rev.blockerCount > 0) add(StatusPill("${rev.blockerCount} blocker" + if (rev.blockerCount == 1) "" else "s", TONE_AMBER))
                if (rev.activeRunCount > 0) add(StatusPill("${rev.activeRunCount} running", TONE_ORANGE))
            }
            card.add(pills)
            card.add(Box.createVerticalStrut(JBUI.scale(6)))
            card.add(wrappedText(rev.name, bold = true))
            if (rev.base.isNotEmpty()) {
                card.add(Box.createVerticalStrut(JBUI.scale(3)))
                card.add(wrappedText("Branch: ${rev.branch} → ${rev.base}", muted = true))
            }
        })
        rev.error?.let { err ->
            inspectorBody.add(inspectorCard("Error") { card ->
                card.add(wrappedText(err))
            })
        }
        if (rev.blockerSummaries.isNotEmpty()) {
            inspectorBody.add(inspectorCard("Standing Blockers") { card ->
                for (summary in rev.blockerSummaries) {
                    card.add(wrappedText(summary))
                    card.add(Box.createVerticalStrut(JBUI.scale(4)))
                }
            })
        }
        if (rev.runStatuses.isNotEmpty()) {
            inspectorBody.add(inspectorCard("Reviewer Runs") { card ->
                for (statusLine in rev.runStatuses) {
                    card.add(wrappedText(statusLine, muted = true))
                    card.add(Box.createVerticalStrut(JBUI.scale(2)))
                }
            })
        }
        inspectorBody.add(Box.createVerticalGlue())
        setActionBarButtons(listOf(
            JButton("Open Review (↵)").apply {
                isFocusable = false
                addActionListener { ReviewOpener.open(project, rev.folderId) }
            },
        ))
        refreshInspectorPanels()
    }

    private fun renderScheduledInspector(taskId: String, now: Instant, force: Boolean) {
        val alert = latestDeck?.pulse?.scheduledAlerts?.firstOrNull { it.taskId == taskId } ?: run {
            selectedKey = null
            rebuildInspector(force = true)
            return
        }
        val runSession = alert.sessionId?.let { sid -> service.listed.firstOrNull { it.id == sid } }
        val snap = listOf("scheduled", alert, runSession?.id, shortAge(alert.timestamp, now))
        if (!force && snap == renderedInspectorKey) return
        renderedInspectorKey = snap

        inspectorBody.removeAll()
        inspectorBody.add(inspectorCard { card ->
            val pills = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                isOpaque = false
                alignmentX = 0f
                alert.project?.let { add(StatusPill(it, TONE_NEUTRAL)) }
                if (alert.failed) add(StatusPill("failed", TONE_RED, alert.error))
                if (alert.unread) add(StatusPill("unread", TONE_BLUE))
                add(JBLabel(shortAge(alert.timestamp, now)).apply {
                    foreground = UIUtil.getContextHelpForeground()
                    font = JBUI.Fonts.smallFont()
                })
            }
            card.add(pills)
            card.add(Box.createVerticalStrut(JBUI.scale(6)))
            card.add(wrappedText(alert.name, bold = true))
            card.add(Box.createVerticalStrut(JBUI.scale(3)))
            card.add(wrappedText("Schedule: ${alert.schedule}", muted = true))
            card.add(wrappedText("Directory: ${alert.directory ?: "(first open project)"}", muted = true))
        })
        alert.error?.let { err ->
            inspectorBody.add(inspectorCard("Last Run Error") { card ->
                card.add(wrappedText(err))
            })
        }
        if (alert.unread && runSession != null) {
            inspectorBody.add(inspectorCard("Unread Output") { card ->
                card.add(ActionLink("Open session: ${runSession.title}") {
                    ClaudeSessionOpener.open(project, runSession)
                }.apply { alignmentX = 0f })
            })
        }
        inspectorBody.add(Box.createVerticalGlue())
        val buttons = buildList {
            add(JButton("Open Scheduled Tasks (↵)").apply {
                isFocusable = false
                addActionListener { openScheduledTasks(project) }
            })
            add(JButton("Run Now").apply {
                isFocusable = false
                addActionListener {
                    ScheduledRuns.getInstance().runNow(alert.taskId)?.let { err ->
                        Messages.showWarningDialog(project, err, "\"${alert.name}\" did not start")
                    }
                    scheduledReads.request(Unit)
                }
            })
            if (runSession != null) {
                add(JButton("Open Run Session").apply {
                    isFocusable = false
                    addActionListener { ClaudeSessionOpener.open(project, runSession) }
                })
            }
        }
        setActionBarButtons(buttons)
        refreshInspectorPanels()
    }

    private fun renderWorktreeInspector(path: Path, force: Boolean) {
        val norm = path.toAbsolutePath().normalize()
        val wt = latestDeck?.cleanup?.orphanedWorktrees?.firstOrNull { it.path.toAbsolutePath().normalize() == norm } ?: run {
            selectedKey = null
            rebuildInspector(force = true)
            return
        }
        val snap = listOf("orphan", wt)
        if (!force && snap == renderedInspectorKey) return
        renderedInspectorKey = snap

        inspectorBody.removeAll()
        inspectorBody.add(inspectorCard { card ->
            val pills = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                isOpaque = false
                alignmentX = 0f
                add(StatusPill(projectName(wt.mainRoot), TONE_NEUTRAL))
                if (wt.locked) add(StatusPill("locked", TONE_AMBER))
                if (wt.clean) add(StatusPill("clean", TONE_GREEN))
                else add(StatusPill("uncommitted", TONE_ORANGE))
            }
            card.add(pills)
            card.add(Box.createVerticalStrut(JBUI.scale(6)))
            card.add(wrappedText(wt.path.fileName?.toString() ?: wt.path.toString(), bold = true))
            card.add(Box.createVerticalStrut(JBUI.scale(3)))
            card.add(wrappedText("Branch: ${wt.branch ?: "detached"}", muted = false))
            card.add(wrappedText("Path: ${wt.path}", muted = true))
            card.add(wrappedText("Main checkout: ${wt.mainRoot}", muted = true))
        })
        inspectorBody.add(inspectorCard("Orphaned Linked Worktree") { card ->
            val msg = when {
                wt.locked -> "This worktree is locked and cannot be removed automatically."
                !wt.clean -> "This worktree has uncommitted changes. Inspect the diff or open a terminal before removing it."
                else -> "No unsettled session, open tab, or running process references this directory. It is clean and safe to remove."
            }
            card.add(wrappedText(msg, muted = true))
        })
        inspectorBody.add(Box.createVerticalGlue())
        val buttons = buildList {
            if (wt.removable) {
                add(JButton("Remove Worktree").apply {
                    isFocusable = false
                    addActionListener { confirmAndRemoveSingleOrphaned(wt) }
                })
            } else if (!wt.locked && !wt.clean) {
                add(JButton("Force Remove Worktree").apply {
                    isFocusable = false
                    addActionListener { confirmAndForceRemoveOrphaned(listOf(wt)) }
                })
            }
            if (wt.path.isDirectory()) {
                add(JButton("Open in Terminal").apply {
                    isFocusable = false
                    addActionListener { openInTerminal(project, wt.path) }
                })
                if (!wt.clean) {
                    add(JButton("Show Diff").apply {
                        isFocusable = false
                        addActionListener {
                            background(project, "Reading changes", { Git.state(wt.path) }) { state ->
                                if (state == null) Messages.showInfoMessage(project, "${wt.path} is not in a git repository.", "Show Diff")
                                else showStateDiff(state)
                            }
                        }
                    })
                }
                add(JButton("New Session Here").apply {
                    isFocusable = false
                    addActionListener {
                        showNewSessionHereMenu(this) { effort ->
                            ClaudeSessionOpener.startNew(project, wt.mainRoot, wt.path, args = newSessionHereArgs(effort))
                        }
                    }
                })
            }
        }
        setActionBarButtons(buttons)
        refreshInspectorPanels()
    }

    private fun addSessionHeaderCard(
        session: ClaudeSession,
        liveEntry: dev.myair.claude.LiveSession?,
        unread: Boolean,
        row: Row?,
        detached: Boolean,
        now: Instant,
    ) {
        val projName = projectName(session.project)
        inspectorBody.add(inspectorCard { card ->
            val topMeta = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                isOpaque = false
                alignmentX = 0f
                add(JBLabel(sessionIcon(liveEntry?.status, unread)))
                cachedProjectColor(session) { inspectorBody.repaint() }?.let { add(ProjectDot(it)) }
                add(StatusPill(projName, TONE_NEUTRAL))
                if (session.profile != DEFAULT_PROFILE) add(StatusPill(session.profile, TONE_BLUE))
                add(JBLabel(shortAge(session.lastMessage, now)).apply {
                    foreground = UIUtil.getContextHelpForeground()
                    font = JBUI.Fonts.smallFont()
                })
            }
            card.add(topMeta)
            card.add(Box.createVerticalStrut(JBUI.scale(6)))
            card.add(wrappedText(session.title, bold = true))
            if (liveEntry?.status == SessionStatus.NEEDS_INPUT && !liveEntry.waitingFor.isNullOrBlank()) {
                card.add(Box.createVerticalStrut(JBUI.scale(4)))
                card.add(StatusPill("Waiting: ${liveEntry.waitingFor}", TONE_AMBER))
            } else if (detached) {
                card.add(Box.createVerticalStrut(JBUI.scale(4)))
                card.add(StatusPill("Detached process running", TONE_NEUTRAL))
            }
            if (row != null && row.chips.isNotEmpty()) {
                card.add(Box.createVerticalStrut(JBUI.scale(6)))
                val allPills = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2))).apply {
                    isOpaque = false
                    alignmentX = 0f
                    row.chips.filter { it !is Chip.Pending }.forEach { c ->
                        val tip = (c as? Chip.GitError)?.message ?: (c as? Chip.AnalysisFailed)?.message
                        add(StatusPill(chipText(c), chipTone(c), tip))
                    }
                }
                card.add(allPills)
            }
        })
    }

    private fun addWorkspaceCard(session: ClaudeSession, details: InspectorDetails?) {
        inspectorBody.add(inspectorCard("Workspace") { card ->
            val gitState = details?.gitState?.getOrNull()
            val branchText = when {
                gitState != null && gitState.base != null -> "${gitState.branch} → ${gitState.base}"
                gitState != null -> gitState.branch
                session.lastBranch != null -> session.lastBranch
                else -> "(no branch)"
            }
            card.add(wrappedText("Branch: $branchText", muted = false))
            card.add(Box.createVerticalStrut(JBUI.scale(3)))
            val dirExists = session.workDir.isDirectory()
            val dirLabel = if (dirExists) session.workDir.toString() else "${session.workDir} (missing on disk)"
            card.add(wrappedText(dirLabel, muted = dirExists))
            service.folders.taskOf(session)?.let { (planFolder, task) ->
                card.add(Box.createVerticalStrut(JBUI.scale(4)))
                card.add(ActionLink("Plan: ${planFolder.name} · ${task.id} ${task.title}") {
                    PlanOpener.open(project, planFolder.id)
                }.apply { alignmentX = 0f })
            }
            val reviewFolder = ReviewService.getInstance().reviews.entries.firstOrNull { (_, res) ->
                res.getOrNull()?.manager?.session == session.id ||
                    (session.lastBranch != null && res.getOrNull()?.branch == session.lastBranch)
            }
            reviewFolder?.let { (folderId, res) ->
                val br = res.getOrNull()?.branch ?: folderId
                card.add(Box.createVerticalStrut(JBUI.scale(3)))
                card.add(ActionLink("Review: $br") {
                    ReviewOpener.open(project, folderId)
                }.apply { alignmentX = 0f })
            }
        })
    }

    private fun addContextUsageCard(session: ClaudeSession) {
        val meter = contextMeter(session) ?: return
        val usage = session.usage ?: return
        val cap = formatTokens(meter.window.capacity)
        inspectorBody.add(inspectorCard("Context & Usage") { card ->
            val pills = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(2))).apply {
                isOpaque = false
                alignmentX = 0f
                val tone = when (meter.level) {
                    ContextLevel.CRITICAL -> TONE_RED
                    ContextLevel.HIGH -> TONE_AMBER
                    ContextLevel.NORMAL -> TONE_NEUTRAL
                }
                val ctxText = if (meter.compactedSinceLastReply) "Compacted · $cap"
                else "${formatTokens(meter.contextTokens)}/$cap (${meter.percent}%)"
                add(StatusPill(ctxText, tone))
                meter.cacheHitPercent?.let { add(StatusPill("$it% cache", TONE_NEUTRAL)) }
                meter.estimatedCostUsd?.let { add(StatusPill(formatUsd(it), TONE_NEUTRAL, "Notional API-equivalent cost estimate")) }
                if (meter.compactions > 0) add(StatusPill("${meter.compactions} compact${if (meter.compactions == 1) "" else "s"}", TONE_NEUTRAL))
            }
            card.add(pills)
            card.add(Box.createVerticalStrut(JBUI.scale(4)))
            val sub = subagentTokens(session)
            val details = buildList {
                add("${usage.apiCalls} calls")
                add("In ${formatTokens(usage.inputTokens)}")
                add("Out ${formatTokens(usage.outputTokens)}")
                add("Cache read ${formatTokens(usage.cacheReadTokens)}")
                add("Cache write ${formatTokens(usage.cacheCreationTokens)}")
                if (sub > 0L) add("Subagents ${formatTokens(sub)}")
            }.joinToString(" · ")
            card.add(wrappedText(details, muted = true))
        })
    }

    private fun addHaikuAnalysisCard(session: ClaudeSession, analysis: RowAnalysis, isAnalyzing: Boolean) {
        inspectorBody.add(inspectorCard(
            title = "Haiku Analysis",
            trailing = if (canAnalyzeSingle(session) && !isAnalyzing) {
                val linkText = when (analysis) {
                    is RowAnalysis.Current -> "Re-analyze (A)"
                    is RowAnalysis.Failed -> "Retry (A)"
                    RowAnalysis.None -> "Analyze (A)"
                }
                ActionLink(linkText) { analyzeSessionSingle(session) }
            } else null,
        ) { card ->
            when {
                isAnalyzing -> card.add(wrappedText("Analyzing session with Haiku…", muted = true))
                analysis is RowAnalysis.Current -> {
                    val tone = when (analysis.verdict) {
                        Verdict.DONE -> TONE_GREEN
                        Verdict.OPEN -> TONE_AMBER
                        Verdict.UNCLEAR -> TONE_NEUTRAL
                    }
                    card.add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
                        isOpaque = false
                        alignmentX = 0f
                        add(StatusPill("Verdict: ${analysis.verdict.label}", tone))
                    })
                    if (analysis.left.isNotBlank()) {
                        card.add(Box.createVerticalStrut(JBUI.scale(5)))
                        card.add(wrappedText("Left: ${analysis.left}"))
                    }
                }
                analysis is RowAnalysis.Failed -> {
                    card.add(StatusPill("Analysis failed", TONE_RED, analysis.message))
                    card.add(Box.createVerticalStrut(JBUI.scale(4)))
                    card.add(wrappedText(analysis.message, muted = true))
                }
                !canAnalyzeSingle(session) -> card.add(wrappedText("No transcript on disk yet.", muted = true))
                else -> card.add(wrappedText("No analysis yet. Press A to analyze this session.", muted = true))
            }
        })
    }

    private fun addBriefCard(brief: dev.myair.claude.Brief) {
        inspectorBody.add(inspectorCard("Brief") { card ->
            brief.goal?.let {
                card.add(wrappedText(it))
                card.add(Box.createVerticalStrut(JBUI.scale(6)))
            }
            for (task in brief.tasks) {
                val mark = when (task.status) {
                    TaskStatus.COMPLETED -> "✓"
                    TaskStatus.IN_PROGRESS -> "▶"
                    TaskStatus.PENDING -> "○"
                }
                card.add(wrappedText("$mark ${task.content}", muted = task.status == TaskStatus.COMPLETED))
                card.add(Box.createVerticalStrut(JBUI.scale(2)))
            }
        })
    }

    private fun addLastExchangeCard(session: ClaudeSession, details: InspectorDetails?, loading: Boolean, expanded: Boolean) {
        inspectorBody.add(inspectorCard(
            title = "Last Exchange",
            trailing = details?.preview?.let { p ->
                val needsToggle = (p.lastPrompt?.length ?: 0) > PROMPT_PREVIEW_LIMIT || (p.lastReply?.length ?: 0) > REPLY_PREVIEW_LIMIT
                if (needsToggle) ActionLink(if (expanded) "Show less" else "Show full") {
                    if (expanded) expandedExchanges -= session.id else expandedExchanges += session.id
                    rebuildInspector(force = true)
                } else null
            },
        ) { card ->
            when {
                session.transcript == null -> card.add(wrappedText("Session has not written a transcript yet.", muted = true))
                loading && details == null -> card.add(wrappedText("Loading transcript preview…", muted = true))
                details?.preview == null -> card.add(wrappedText("Could not read transcript preview.", muted = true))
                details.preview.lastPrompt == null && details.preview.lastReply == null ->
                    card.add(wrappedText("(No human or assistant text turns found.)", muted = true))
                else -> {
                    val preview = details.preview
                    preview.lastPrompt?.let { prompt ->
                        val text = if (expanded) prompt else truncatePreview(prompt, PROMPT_PREVIEW_LIMIT)
                        card.add(wrappedText("You:", muted = true, bold = true))
                        card.add(wrappedText(text))
                    }
                    if (preview.lastPrompt != null && preview.lastReply != null) {
                        card.add(Box.createVerticalStrut(JBUI.scale(6)))
                    }
                    preview.lastReply?.let { reply ->
                        val text = if (expanded) reply else truncatePreview(reply, REPLY_PREVIEW_LIMIT)
                        card.add(wrappedText("Claude:", muted = true, bold = true))
                        card.add(wrappedText(text))
                    }
                }
            }
        })
    }

    private fun addGitChangesCard(
        session: ClaudeSession,
        row: Row?,
        gitResult: Result<SessionGit>?,
        details: InspectorDetails?,
    ) {
        val factsValue = gitResult?.getOrNull()
        val gitStateRes = details?.gitState
        val gitState = gitStateRes?.getOrNull()
        val uncommittedFiles = gitState?.uncommitted.orEmpty()
        val hasGitSection = gitResult?.isFailure == true ||
            gitStateRes?.isFailure == true ||
            gitState?.problem != null ||
            factsValue?.fate?.merged != null ||
            (factsValue?.fate?.unpushed ?: 0) > 0 ||
            factsValue?.uncommitted == true ||
            uncommittedFiles.isNotEmpty() ||
            !gitState?.changes.isNullOrEmpty() ||
            row?.chips?.any { it is Chip.GitError } == true

        if (!hasGitSection) return

        inspectorBody.add(inspectorCard(
            title = "Git Changes",
            trailing = if (gitState != null && (!gitState.uncommitted.isNullOrEmpty() || !gitState.changes.isNullOrEmpty())) {
                ActionLink("Show Diff (D)") { openDiffForSession(session) }
            } else null,
        ) { card ->
            val badges = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2))).apply {
                isOpaque = false
                alignmentX = 0f
            }
            factsValue?.fate?.merged?.let { merged ->
                badges.add(StatusPill(merged.pr?.let { "PR #$it merged" } ?: "Merged", TONE_GREEN))
            }
            val unpushed = factsValue?.fate?.unpushed ?: 0
            if (unpushed > 0) {
                val sessionBranch = session.lastBranch
                val suffix = if (sessionBranch != null && sessionBranch != gitState?.branch) " on $sessionBranch" else ""
                badges.add(StatusPill("$unpushed unpushed commit" + (if (unpushed == 1) "" else "s") + suffix, TONE_BLUE))
            }
            if (badges.componentCount > 0) {
                card.add(badges)
                card.add(Box.createVerticalStrut(JBUI.scale(4)))
            }
            gitResult?.exceptionOrNull()?.let { err ->
                card.add(StatusPill("Git facts error", TONE_RED, err.message))
                card.add(wrappedText(err.message ?: err.toString(), muted = true))
            }
            gitStateRes?.exceptionOrNull()?.let { err ->
                card.add(wrappedText(err.message ?: err.toString(), muted = true))
            }
            gitState?.problem?.let { prob ->
                card.add(wrappedText(prob, muted = true))
            }
            if (uncommittedFiles.isNotEmpty() && gitState != null) {
                val shownFiles = uncommittedFiles.take(UNCOMMITTED_FILES_CAP)
                for ((idx, fc) in shownFiles.withIndex()) {
                    val kindTag = when (fc.kind) {
                        FileChange.Kind.ADDED -> "A"
                        FileChange.Kind.MODIFIED -> "M"
                        FileChange.Kind.DELETED -> "D"
                        FileChange.Kind.UNTRACKED -> "U"
                    }
                    val line = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                        isOpaque = false
                        alignmentX = 0f
                        add(JBLabel(kindTag).apply {
                            font = JBUI.Fonts.smallFont().asBold()
                            foreground = TONE_ORANGE.fg
                        })
                        add(ActionLink(fc.path) {
                            showUncommittedDiff(project, gitState, idx)
                        })
                    }
                    card.add(line)
                }
                if (uncommittedFiles.size > UNCOMMITTED_FILES_CAP) {
                    card.add(wrappedText("+${uncommittedFiles.size - UNCOMMITTED_FILES_CAP} more uncommitted files", muted = true))
                }
            } else if (factsValue?.uncommitted == true) {
                val files = session.changedFiles.take(UNCOMMITTED_FILES_CAP)
                for (f in files) {
                    card.add(ActionLink(f.fileName?.toString() ?: f.toString()) {
                        openFile(project, f)
                    }.apply { alignmentX = 0f })
                }
            }
        })
    }

    private fun addSessionActionBar(
        session: ClaudeSession,
        details: InspectorDetails?,
        detached: Boolean,
        isAnalyzing: Boolean,
        worktreeStatus: WorktreeStatus?,
    ) {
        val reviewBranch = localBranchForReview(session, details)
        val buttons = buildList {
            add(JButton(if (detached) "Attach (↵)" else "Open Session (↵)").apply {
                isFocusable = false
                addActionListener { ClaudeSessionOpener.open(project, session) }
            })
            if (session.transcript != null && session.workDir.isDirectory()) {
                add(JButton("Distill & Continue ▾").apply {
                    isFocusable = false
                    addActionListener { e ->
                        val anchor = e.source as? JComponent
                        if (anchor != null) showContinueMenu(project, session, session.workDir, anchor)
                        else distillAndContinue(project, session, session.workDir, openInComposer = true)
                    }
                })
            }
            if (reviewBranch != null && service.foldersError == null) {
                add(JButton("Start Review").apply {
                    isFocusable = false
                    addActionListener { startReviewForSession(session, reviewBranch) }
                })
            }
            if (canAnalyzeSingle(session)) {
                add(JButton("Analyze (A)").apply {
                    isFocusable = false
                    isEnabled = !isAnalyzing
                    addActionListener { analyzeSessionSingle(session) }
                })
            }
            if (session.id !in service.pins.settled) {
                add(JButton("Settle (S)").apply {
                    isFocusable = false
                    addActionListener { settleSessionAndAdvance(session.id) }
                })
            }
            if (worktreeStatus != null && worktreeStatus.eligibility is WorktreeEligibility.Eligible) {
                add(JButton("Remove Worktree").apply {
                    isFocusable = false
                    addActionListener {
                        val target = RemovalTarget(
                            mainRoot = worktreeStatus.mainRoot,
                            tree = dev.myair.actions.Worktree(worktreeStatus.path, worktreeStatus.branch, locked = false),
                            sessionIds = listOf(session.id),
                        )
                        confirmAndRemoveWorktrees(listOf(target), settleSessions = false)
                    }
                })
            }
        }
        setActionBarButtons(buttons)
    }

    private fun setActionBarButtons(buttons: List<JComponent>) {
        inspectorActionBar.removeAll()
        if (buttons.isNotEmpty()) {
            inspectorActionBar.add(WrapLine(buttons, hgap = JBUI.scale(8), vgap = JBUI.scale(4)), BorderLayout.CENTER)
        }
    }

    private fun refreshInspectorPanels() {
        val resetScroll = lastInspectedItem != selectedKey
        lastInspectedItem = selectedKey
        PaneFont.growAll(inspectorBody)
        PaneFont.growAll(inspectorActionBar)
        inspectorBody.revalidate()
        inspectorBody.repaint()
        inspectorActionBar.revalidate()
        inspectorActionBar.repaint()
        if (resetScroll) inspectorScroll.verticalScrollBar.value = 0
    }

    private fun findRowFor(sessionId: String): Row? {
        val deck = latestDeck ?: return null
        return deck.openWork.areas.asSequence().flatMap { it.rows.asSequence() }.firstOrNull { it.session.id == sessionId }
            ?: deck.cleanup.merged.firstOrNull { it.row.session.id == sessionId }?.row
            ?: deck.cleanup.haikuDone.firstOrNull { it.row.session.id == sessionId }?.row
            ?: deck.cleanup.stale.firstOrNull { it.row.session.id == sessionId }?.row
            ?: deck.checking.firstOrNull { it.session.id == sessionId }
    }

    private fun selectLens(lens: Lens) {
        userChoseLens = true
        if (currentLens != lens) {
            currentLens = lens
            PropertiesComponent.getInstance().setValue(LAST_LENS_KEY, lens.name)
            rebuild()
        }
    }

    private fun jumpToPulse(pick: () -> ItemKey?) {
        userChoseLens = true
        val deck = latestDeck ?: return
        var target = pick()
        if (target == null && filters.project != null) {
            filters = filters.copy(project = null)
        }
        currentLens = Lens.PULSE
        PropertiesComponent.getInstance().setValue(LAST_LENS_KEY, Lens.PULSE.name)
        val refreshed = buildDeck()
        if (target == null) {
            target = refreshed.pulse.needsYou.firstOrNull()?.let { ItemKey.Session(it.session.id) }
                ?: refreshed.pulse.working.firstOrNull()?.let { ItemKey.Session(it.session.id) }
                ?: refreshed.pulse.plansAttention.firstOrNull()?.let { ItemKey.Plan(it.folderId) }
                ?: refreshed.pulse.reviewsAttention.firstOrNull()?.let { ItemKey.Review(it.folderId) }
                ?: refreshed.pulse.scheduledAlerts.firstOrNull()?.let { ItemKey.Scheduled(it.taskId) }
        }
        pendingAdvanceKey = target
        rebuild(refreshed)
        target?.let { selectItem(it, scrollIntoView = true) }
    }

    private fun onQueryChanged() {
        if (updatingControls) return
        val text = searchField.text
        if (filters.query != text) {
            filters = filters.copy(query = text)
            rebuild()
        }
    }

    private fun analysisCandidatesForCurrentLens(deck: DispatchDeck): List<ClaudeSession> = when (currentLens) {
        Lens.OPEN_WORK -> analysisCandidates(deck.openWork.areas.flatMap { it.rows })
        Lens.CLEANUP -> analysisCandidates((deck.cleanup.merged + deck.cleanup.haikuDone + deck.cleanup.stale).map { it.row })
        Lens.PULSE -> emptyList()
    }

    private fun toggleBatchRun(deck: DispatchDeck) {
        run?.let { it.cancel(); return }
        val candidates = analysisCandidatesForCurrentLens(deck)
        if (candidates.isEmpty()) {
            nothingToAnalyze = true
            rebuild(deck)
            return
        }
        val rows = (deck.openWork.areas.flatMap { it.rows } +
            (deck.cleanup.merged + deck.cleanup.haikuDone + deck.cleanup.stale).map { it.row } +
            deck.checking)
            .associateBy { it.session.id }
        val folders = service.folders
        fun later(action: () -> Unit) = ApplicationManager.getApplication().invokeLater(action) { project.isDisposed }
        lateinit var started: AnalysisRun
        started = AnalysisRun(
            candidates,
            { session ->
                val chips = rows[session.id]?.chips.orEmpty().filter { it !is Chip.AnalysisFailed && it !is Chip.Pending }
                analyzeSession(session, chips, folders.taskOf(session)?.second?.let { "${it.id} ${it.status.label}" })
            },
            analysisPool,
            { session, result ->
                val stored = result.mapCatching { store.write(session.id, it); it }
                later {
                    if (run !== started) return@later
                    stored.fold(
                        { analyses = analyses + (session.id to it); failures -= session.id },
                        { failures[session.id] = it.message ?: it.toString() },
                    )
                    rebuild()
                }
            },
        ) {
            later {
                if (run === started) {
                    run = null
                    runCandidateIds = emptySet()
                }
                rebuild()
            }
        }
        run = started
        runCandidateIds = candidates.mapTo(HashSet()) { it.id }
        started.start()
        rebuild(deck)
    }

    private fun analyzeSessionSingle(session: ClaudeSession) {
        if (!canAnalyzeSingle(session) || session.id in analyzingSingle) return
        analyzingSingle += session.id
        val chips = findRowFor(session.id)?.chips.orEmpty().filter { it !is Chip.AnalysisFailed && it !is Chip.Pending }
        val planLabel = service.folders.taskOf(session)?.second?.let { "${it.id} ${it.status.label}" }
        rebuild(forceInspector = true)
        analysisPool.execute {
            val result = runCatching {
                val a = analyzeSession(session, chips, planLabel)
                store.write(session.id, a)
                a
            }
            ApplicationManager.getApplication().invokeLater({
                analyzingSingle -= session.id
                result.fold(
                    { analyses = analyses + (session.id to it); failures -= session.id },
                    { failures[session.id] = it.message ?: it.toString() },
                )
                rebuild(forceInspector = true)
            }, ModalityState.any()) { project.isDisposed }
        }
    }

    private fun settleSessionAndAdvance(sessionId: String) {
        val key = ItemKey.Session(sessionId)
        val idx = orderedKeys.indexOf(key)
        pendingAdvanceKey = if (idx >= 0) orderedKeys.getOrNull(idx + 1) ?: orderedKeys.getOrNull(idx - 1) else null
        service.updatePins { it.settle(listOf(sessionId)) }
    }

    private fun openDiffForSession(session: ClaudeSession) {
        val details = currentInspector?.takeIf { it.request.id == session.id }
        val cachedState = details?.gitState?.getOrNull()
        if (cachedState != null) {
            showStateDiff(cachedState)
            return
        }
        if (!session.workDir.isDirectory()) {
            Messages.showErrorDialog(project, "Directory no longer exists:\n${session.workDir}", "Cannot Show Diff")
            return
        }
        background(project, "Reading changes", { Git.state(session.workDir) }) { state ->
            if (state == null) Messages.showInfoMessage(project, "${session.workDir} is not in a git repository.", "Show Diff")
            else showStateDiff(state)
        }
    }

    private fun showStateDiff(state: GitState) {
        when {
            !state.uncommitted.isNullOrEmpty() -> showUncommittedDiff(project, state, 0)
            !state.changes.isNullOrEmpty() -> showBaseDiff(project, state, 0)
            state.problem != null -> Messages.showWarningDialog(project, state.problem, "Cannot Show Diff")
            else -> Messages.showInfoMessage(project, "No uncommitted or branch changes in ${state.root}.", "Show Diff")
        }
    }

    private fun openItem(key: ItemKey?) {
        when (key) {
            is ItemKey.Session -> service.listed.firstOrNull { it.id == key.id }?.let { ClaudeSessionOpener.open(project, it) }
            is ItemKey.Plan -> PlanOpener.open(project, key.folderId)
            is ItemKey.Review -> ReviewOpener.open(project, key.folderId)
            is ItemKey.Scheduled -> openScheduledTasks(project)
            is ItemKey.OrphanWorktree -> if (key.path.isDirectory()) openInTerminal(project, key.path)
            null -> {}
        }
    }

    private fun localBranchForReview(session: ClaudeSession, details: InspectorDetails?): String? {
        if (!session.workDir.isDirectory()) return null
        val state = details?.gitState?.getOrNull()
        return if (state != null) state.branch.takeUnless { state.detached }
        else service.heads[session.workDir]?.branch
    }

    private fun startReviewForSession(session: ClaudeSession, branch: String) {
        val validator = object : InputValidator {
            override fun checkInput(inputString: String) = runCatching { prNumber(inputString) }.isSuccess
            override fun canClose(inputString: String) = checkInput(inputString)
        }
        val prInput = Messages.showInputDialog(
            project,
            "Pull request number of $branch, empty for none:",
            "Start Review",
            null,
            "",
            validator,
        ) ?: return
        val profile = chooseProfile(project, "Start Review", "Profile the review's manager runs in:") ?: return
        startReview(project, branch, session.workDir, service.folders.placeOf(session), prNumber(prInput), profile)
    }

    private fun protectedSessionDirs(deck: DispatchDeck): List<Path> {
        val cleanableIds = (deck.cleanup.merged + deck.cleanup.haikuDone).mapTo(HashSet()) { it.row.session.id }
        return service.listed
            .filter { it.id !in service.pins.settled && it.id !in cleanableIds }
            .flatMap { listOf(it.cwd, it.workDir) }
    }

    private fun confirmAndRemoveSingleOrphaned(wt: OrphanedWorktree) =
        confirmAndRemoveOrphaned(listOf(wt))

    private fun confirmAndRemoveOrphaned(orphans: List<OrphanedWorktree>) {
        val targets = orphans.filter { it.removable }.map { wt ->
            RemovalTarget(
                mainRoot = wt.mainRoot,
                tree = dev.myair.actions.Worktree(wt.path, wt.branch, wt.locked),
                sessionIds = emptyList(),
            )
        }
        confirmAndRemoveWorktrees(targets, settleSessions = false)
    }

    private fun confirmAndForceRemoveOrphaned(orphans: List<OrphanedWorktree>) {
        val targets = orphans.filter { !it.locked && !it.clean }.map { wt ->
            RemovalTarget(
                mainRoot = wt.mainRoot,
                tree = dev.myair.actions.Worktree(wt.path, wt.branch, wt.locked),
                sessionIds = emptyList(),
            )
        }
        confirmAndRemoveWorktrees(targets, settleSessions = false, force = true)
    }

    private fun confirmAndRemoveWorktrees(targets: List<RemovalTarget>, settleSessions: Boolean, force: Boolean = false) {
        if (targets.isEmpty()) return
        val maxPreview = 15
        val previewLines = targets.take(maxPreview).map { t ->
            val name = t.tree.path.fileName?.toString() ?: t.tree.path.toString()
            val branch = t.tree.branch ?: "detached"
            "• $name ($branch) — ${t.tree.path}"
        }
        val listedTrees = buildString {
            append(previewLines.joinToString("\n"))
            if (targets.size > maxPreview) {
                append("\n… and ${targets.size - maxPreview} more")
            }
        }
        val sessionCount = targets.flatMap { it.sessionIds }.distinct().size
        val header = when {
            force -> "Force remove ${targets.size} worktree(s) with uncommitted changes?\nAll modified, staged, and untracked files inside them will be permanently lost."
            settleSessions && sessionCount > 0 -> "Remove ${targets.size} clean linked worktree(s) and settle $sessionCount session(s)?"
            else -> "Remove ${targets.size} clean linked worktree(s)?"
        }
        val title = when {
            force -> "Force Remove Uncommitted Worktrees"
            settleSessions -> "Settle & Remove Clean Worktrees"
            else -> "Remove Clean Worktrees"
        }
        val icon = if (force) Messages.getWarningIcon() else null
        if (Messages.showYesNoDialog(project, "$header\n\n$listedTrees", title, icon) != Messages.YES) return

        val runningDirs = collectRunningDirsOnEdt()
        background(project, "Removing worktrees", {
            removeWorktreesBatch(targets, force = force) { treePath -> runningDirs.any { isPathUnder(it, treePath) } }
        }) { outcomes ->
            val removedPaths = outcomes
                .filter { it.error == null }
                .map { it.target.tree.path }
            if (removedPaths.isNotEmpty()) {
                worktreeScan = worktreeScan?.withoutWorktrees(removedPaths)
            }
            if (settleSessions) {
                val succeededSessions = outcomes.filter { it.error == null }.flatMap { it.target.sessionIds }.distinct()
                if (succeededSessions.isNotEmpty()) {
                    service.updatePins { it.settle(succeededSessions) }
                }
            }
            val failed = outcomes.filter { it.error != null }
            if (failed.isNotEmpty()) {
                val msg = failed.joinToString("\n") { "• ${it.target.tree.path}: ${it.error}" }
                Messages.showWarningDialog(project, "Could not remove ${failed.size} worktree(s):\n\n$msg", "Worktree Removal Incomplete")
            }
            if (removedPaths.isNotEmpty()) {
                service.notifyWorktreesChanged()
            } else {
                updateWorktrees(force = true)
            }
            rebuild(forceInspector = true)
        }
    }

    private fun moveSelection(delta: Int) {
        if (orderedKeys.isEmpty()) return
        val idx = orderedKeys.indexOf(selectedKey)
        val next = when {
            idx < 0 -> 0
            else -> (idx + delta).coerceIn(0, orderedKeys.lastIndex)
        }
        selectItem(orderedKeys[next], scrollIntoView = true)
    }

    private fun focusSearch() {
        if (currentLens != Lens.OPEN_WORK) selectLens(Lens.OPEN_WORK)
        SwingUtilities.invokeLater {
            if (!project.isDisposed) {
                IdeFocusManager.getInstance(project).requestFocus(searchField.textEditor, true)
            }
        }
    }

    private fun installKeyboardShortcuts() {
        // Navigation and single-key actions apply only when search input is NOT focused so typing works normally.
        val shortcutTargets = listOf(listScroll, inspectorPane, headerPanel)
        fun bindAll(key: KeyStroke, name: String, action: () -> Unit) {
            val swingAction = object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent) = action()
            }
            for (target in shortcutTargets) {
                target.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(key, name)
                target.actionMap.put(name, swingAction)
            }
        }

        bindAll(KeyStroke.getKeyStroke(KeyEvent.VK_UP, 0), "navUp") { moveSelection(-1) }
        bindAll(KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0), "navDown") { moveSelection(1) }
        bindAll(KeyStroke.getKeyStroke(KeyEvent.VK_K, 0), "navK") { moveSelection(-1) }
        bindAll(KeyStroke.getKeyStroke(KeyEvent.VK_J, 0), "navJ") { moveSelection(1) }
        bindAll(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "openItem") { openItem(selectedKey) }
        bindAll(KeyStroke.getKeyStroke(KeyEvent.VK_S, 0), "settleSelected") {
            (selectedKey as? ItemKey.Session)?.let { settleSessionAndAdvance(it.id) }
        }
        bindAll(KeyStroke.getKeyStroke(KeyEvent.VK_A, 0), "analyzeSelected") {
            (selectedKey as? ItemKey.Session)?.let { key ->
                service.listed.firstOrNull { it.id == key.id }?.let(::analyzeSessionSingle)
            }
        }
        bindAll(KeyStroke.getKeyStroke(KeyEvent.VK_D, 0), "diffSelected") {
            (selectedKey as? ItemKey.Session)?.let { key ->
                service.listed.firstOrNull { it.id == key.id }?.let(::openDiffForSession)
            }
        }
        bindAll(KeyStroke.getKeyStroke(KeyEvent.VK_1, 0), "lens1") { selectLens(Lens.PULSE) }
        bindAll(KeyStroke.getKeyStroke(KeyEvent.VK_2, 0), "lens2") { selectLens(Lens.OPEN_WORK) }
        bindAll(KeyStroke.getKeyStroke(KeyEvent.VK_3, 0), "lens3") { selectLens(Lens.CLEANUP) }
        bindAll(KeyStroke.getKeyStroke(KeyEvent.VK_SLASH, 0), "focusSearchSlash") { focusSearch() }
        bindAll(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "clearSearchEsc") {
            if (searchField.text.isNotEmpty()) searchField.text = ""
            IdeFocusManager.getInstance(project).requestFocus(listContent, true)
        }

        // Search box shortcuts: ↑/↓ navigate list; Esc clears query and returns focus to list; Enter moves focus to list.
        val editor = searchField.textEditor
        editor.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_UP, 0), "searchUp")
        editor.actionMap.put("searchUp", object : AbstractAction() { override fun actionPerformed(e: ActionEvent) = moveSelection(-1) })
        editor.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0), "searchDown")
        editor.actionMap.put("searchDown", object : AbstractAction() { override fun actionPerformed(e: ActionEvent) = moveSelection(1) })
        editor.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "searchToList")
        editor.actionMap.put("searchToList", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) {
                IdeFocusManager.getInstance(project).requestFocus(listContent, true)
            }
        })
        editor.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "searchEscape")
        editor.actionMap.put("searchEscape", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) {
                if (searchField.text.isNotEmpty()) searchField.text = ""
                IdeFocusManager.getInstance(project).requestFocus(listContent, true)
            }
        })

        // Ctrl+F works anywhere inside the dashboard editor.
        object : DumbAwareAction() {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun actionPerformed(e: AnActionEvent) = focusSearch()
        }.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_F, InputEvent.CTRL_DOWN_MASK)), rootPanel, this)
    }

    override fun getComponent(): JComponent = rootPanel
    override fun getPreferredFocusedComponent(): JComponent = listContent
    override fun getName() = "Sessions"
    override fun getFile(): VirtualFile = file
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = true
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}

    override fun dispose() {
        scheduledTimer.stop()
        reads.forget()
        storeReads.forget()
        inspectorReads.forget()
        scheduledReads.forget()
        worktreeReads.forget()
        run?.cancel()
    }
}

private const val ALL_PROJECTS_LABEL = "All projects"
private const val SPLIT_KEY = "dev.myair.dashboard.split"
private const val LAST_LENS_KEY = "dev.myair.dashboard.lastLens"
private const val OPEN_DAYS_KEY = "dev.myair.dashboard.openDays"
private const val LEGACY_DAYS_KEY = "dev.myair.dashboard.analysisDays"
private const val OPEN_SORT_KEY = "dev.myair.dashboard.openSort"
private const val PROMPT_PREVIEW_LIMIT = 600
private const val REPLY_PREVIEW_LIMIT = 1200
private const val UNCOMMITTED_FILES_CAP = 8
private const val INSPECTOR_CACHE_MAX = 64

private val DAYS = listOf("2 days" to 2, "7 days" to 7, "14 days" to 14, "30 days" to 30, "All" to null)

private fun readStoredLastLens(): Lens? =
    PropertiesComponent.getInstance().getValue(LAST_LENS_KEY)?.let { raw -> Lens.entries.firstOrNull { it.name == raw } }

private fun readStoredDays(): Int? {
    val props = PropertiesComponent.getInstance()
    val stored = props.getValue(OPEN_DAYS_KEY) ?: props.getValue(LEGACY_DAYS_KEY) ?: "14"
    return DAYS.firstOrNull { (it.second?.toString() ?: "all") == stored }?.second ?: 14
}

private fun persistDays(days: Int?) {
    val props = PropertiesComponent.getInstance()
    val str = days?.toString() ?: "all"
    props.setValue(OPEN_DAYS_KEY, str)
    if (days == null || days in setOf(7, 14, 30)) {
        props.setValue(LEGACY_DAYS_KEY, str)
    }
}

private fun readStoredSort(): OpenSort {
    val raw = PropertiesComponent.getInstance().getValue(OPEN_SORT_KEY)
    return OpenSort.entries.firstOrNull { it.name == raw } ?: OpenSort.URGENT_FIRST
}
