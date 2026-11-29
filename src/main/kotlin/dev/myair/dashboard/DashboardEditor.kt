package dev.myair.dashboard

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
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
import dev.myair.actions.continueSession
import dev.myair.actions.showBaseDiff
import dev.myair.actions.showUncommittedDiff
import dev.myair.claude.ClaudeSession
import dev.myair.claude.SessionStatus
import dev.myair.claude.TaskStatus
import dev.myair.editor.ClaudeSessionOpener
import dev.myair.editor.SessionTerminals
import dev.myair.editor.sessionIcon
import dev.myair.folders.PlanStatus
import dev.myair.planview.PlanOpener
import dev.myair.prompt.showPromptPopup
import dev.myair.review.ReviewService
import dev.myair.reviewview.ReviewOpener
import dev.myair.service.ClaudeSessionsService
import dev.myair.service.LatestRead
import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.Homes
import dev.myair.toolwindow.PaneFont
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

    private var currentLens: Lens = readStoredLastLens() ?: Lens.PULSE
    private var initialLensResolved = false
    private var filters = DashboardFilters(
        days = readStoredDays(),
        sort = readStoredSort(),
    )
    private var updatingControls = false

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
    private val inspectorActionBar = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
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
        terminals.subscribe(this, ::rebuild)
        subscribeAppearance(this) { rebuild(forceInspector = true) }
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
        val deck = buildDeck()
        // Ask GitFacts for every non-Pulse, non-settled session independent of active filters so switching filters has instant facts.
        val allNonPulse = allNonPulseSessions()
        if (allNonPulse != inFlight) {
            inFlight = allNonPulse
            reads.request(allNonPulse)
        }
        rebuild(deck)
    }

    private fun allNonPulseSessions(): List<ClaudeSession> {
        val listed = service.listed
        val settled = service.pins.settled
        val live = service.live
        val unread = service.unread
        val detached = terminals.detachedTimes()
        return listed.filter { s ->
            if (s.id in settled) return@filter false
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
        )
    }

    private fun rebuild(deck: DispatchDeck = buildDeck(), forceInspector: Boolean = false) {
        val now = Instant.now()
        latestDeck = deck

        if (!initialLensResolved && service.loaded) {
            initialLensResolved = true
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
                val mergedIds = deck.cleanup.merged.map { it.row.session.id }
                val doneIds = deck.cleanup.haikuDone.map { it.row.session.id }
                val staleIds = deck.cleanup.stale.map { it.row.session.id }
                cleanupBatchBar.add(JButton("Settle merged (${mergedIds.size})").apply {
                    isFocusable = false
                    isEnabled = mergedIds.isNotEmpty()
                    addActionListener { service.updatePins { it.settle(mergedIds) } }
                })
                cleanupBatchBar.add(JButton("Settle Haiku done (${doneIds.size})").apply {
                    isFocusable = false
                    isEnabled = doneIds.isNotEmpty()
                    addActionListener { service.updatePins { it.settle(doneIds) } }
                })
                cleanupBatchBar.add(JButton("Settle stale (${staleIds.size})").apply {
                    isFocusable = false
                    isEnabled = staleIds.isNotEmpty()
                    addActionListener {
                        if (Messages.showYesNoDialog(project, "Settle ${staleIds.size} stale sessions?", "Settle Stale Sessions", null) == Messages.YES) {
                            service.updatePins { it.settle(staleIds) }
                        }
                    }
                })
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
                if (pulse.isEmpty) {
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
                if (cleanup.totalCount == 0) {
                    listContent.add(buildCleanupEmptyState())
                } else {
                    if (cleanup.merged.isNotEmpty()) {
                        listContent.add(listSectionHeader("Merged", cleanup.merged.size, TONE_GREEN))
                        for (item in cleanup.merged) {
                            val r = item.row
                            addSessionRow(
                                session = r.session,
                                status = service.live[r.session.id]?.status,
                                unread = r.session.id in service.unread,
                                pills = cappedPills(r.chips),
                                subtitle = r.session.lastBranch,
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
                                subtitle = r.session.lastBranch,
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
                        if (staleOpen || (cleanup.merged.isEmpty() && cleanup.haikuDone.isEmpty())) {
                            for (item in cleanup.stale) {
                                val r = item.row
                                addSessionRow(
                                    session = r.session,
                                    status = service.live[r.session.id]?.status,
                                    unread = r.session.id in service.unread,
                                    pills = cappedPills(r.chips),
                                    subtitle = r.session.lastBranch,
                                    accent = semanticAccentFor(r),
                                )
                            }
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
            is ItemKey.Plan, is ItemKey.Review, is ItemKey.Scheduled, is ItemKey.OrphanWorktree -> {
                // Handled in M2 cross-surface integration.
            }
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
        val snap = listOf(
            session, liveEntry, unread, row?.chips, analysis, details, loading, isAnalyzing, expanded, detached,
            shortAge(session.lastMessage, now),
        )
        if (!force && snap == renderedInspectorKey) return
        renderedInspectorKey = snap

        inspectorBody.removeAll()
        addSessionHeaderCard(session, liveEntry, unread, row, detached, now)
        addWorkspaceCard(session, details)
        addHaikuAnalysisCard(session, analysis, isAnalyzing)
        session.brief?.let { addBriefCard(it) }
        addLastExchangeCard(session, details, loading, expanded)
        addGitChangesCard(session, row, gitResult, details)
        inspectorBody.add(Box.createVerticalGlue())

        addSessionActionBar(session, detached, isAnalyzing)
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
                badges.add(StatusPill("$unpushed unpushed commit" + if (unpushed == 1) "" else "s", TONE_BLUE))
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

    private fun addSessionActionBar(session: ClaudeSession, detached: Boolean, isAnalyzing: Boolean) {
        inspectorActionBar.removeAll()
        inspectorActionBar.add(JButton(if (detached) "Attach (↵)" else "Open Session (↵)").apply {
            isFocusable = false
            addActionListener { ClaudeSessionOpener.open(project, session) }
        })
        if (session.transcript != null && session.workDir.isDirectory()) {
            inspectorActionBar.add(JButton("Continue").apply {
                isFocusable = false
                addActionListener {
                    runCatching { continueSession(project, session, session.workDir) }
                        .onFailure { e -> Messages.showErrorDialog(project, e.message ?: e.toString(), "Cannot Continue Session") }
                }
            })
        }
        if (canAnalyzeSingle(session)) {
            inspectorActionBar.add(JButton("Analyze (A)").apply {
                isFocusable = false
                isEnabled = !isAnalyzing
                addActionListener { analyzeSessionSingle(session) }
            })
        }
        if (session.id !in service.pins.settled) {
            inspectorActionBar.add(JButton("Settle (S)").apply {
                isFocusable = false
                addActionListener { settleSessionAndAdvance(session.id) }
            })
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
        if (currentLens != lens) {
            currentLens = lens
            PropertiesComponent.getInstance().setValue(LAST_LENS_KEY, lens.name)
            rebuild()
        }
    }

    private fun jumpToPulse(pick: () -> ItemKey?) {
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
            is ItemKey.Scheduled, is ItemKey.OrphanWorktree, null -> {}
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
        reads.forget()
        storeReads.forget()
        inspectorReads.forget()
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
