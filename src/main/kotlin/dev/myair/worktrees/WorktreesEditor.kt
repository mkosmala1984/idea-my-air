package dev.myair.worktrees

import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.myair.actions.FileChange
import dev.myair.actions.Git
import dev.myair.actions.background
import dev.myair.actions.collectActiveWorktreeRefsOnEdt
import dev.myair.actions.collectAllCandidateDirsOnEdt
import dev.myair.actions.collectOpenProjectDirsOnEdt
import dev.myair.actions.describeBlockReason
import dev.myair.actions.discoverMainRoots
import dev.myair.actions.isPathAtOrUnder
import dev.myair.actions.openInIdea
import dev.myair.actions.openInTerminal
import dev.myair.actions.showBaseDiff
import dev.myair.actions.showUncommittedDiff
import dev.myair.claude.LiveSessionRegistry
import dev.myair.claude.SessionStatus
import dev.myair.editor.ClaudeSessionOpener
import dev.myair.editor.SessionTerminals
import dev.myair.planview.sessionFileOf
import dev.myair.service.ClaudeSessionsService
import dev.myair.store.ProfileStore
import dev.myair.toolwindow.shortAge
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.beans.PropertyChangeListener
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.AbstractAction
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.KeyStroke
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import kotlin.io.path.isDirectory

class WorktreesEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is WorktreesVirtualFile
    override fun createEditor(project: Project, file: VirtualFile): FileEditor =
        WorktreesEditor(project, file as WorktreesVirtualFile)

    override fun getEditorTypeId() = "myair-worktrees"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/**
 * Worktrees Manager ("Worktree Triage Deck"): top controls & filter pills, batch action bar,
 * Master–Detail [OnePixelSplitter] with grouped worktree list and live Inspector pane.
 */
class WorktreesEditor(
    private val project: Project,
    private val file: WorktreesVirtualFile,
) : UserDataHolderBase(), FileEditor {

    private val service = ClaudeSessionsService.getInstance()
    private val terminals = SessionTerminals.getInstance()
    private val filesService = WorktreesFiles.getInstance()
    private val bgExecutor = AppExecutorUtil.getAppExecutorService()

    private var disposed = false
    private var scanCancel = AtomicBoolean(false)
    private var scanInProgress = false
    private var scanPhase2Remaining = 0
    private var lastWorktreeGeneration = service.worktreeGeneration
    private val extraCandidateDirs = LinkedHashSet<Path>()

    // Inventory state
    private var mainRoots: List<Path> = emptyList()
    private val itemsByPath = LinkedHashMap<Path, WorktreeItem>()
    private var scanErrors: List<String> = emptyList()
    private var visibleOrderedPaths: List<Path> = emptyList()

    // UI selection & filter state
    private var selectedProjectRoot: Path? = null
    private var activeFilter: WorktreeFilter = WorktreeFilter.ALL
    private var grouping: WorktreeGrouping = WorktreeGrouping.PROJECT
    private var sortMode: WorktreeSort = WorktreeSort.SAFETY
    private var searchQuery: String = ""
    private var focusedPath: Path? = null
    private val checkedPaths = LinkedHashSet<Path>()

    // Haiku diff assessment cache & running set (keyed by worktree path)
    private val assessments = ConcurrentHashMap<Path, DiffAssessment>()
    private val assessmentErrors = ConcurrentHashMap<Path, String>()
    private val assessingPaths = ConcurrentHashMap.newKeySet<Path>()
    private var batchAssessCancel = AtomicBoolean(false)

    // UI widgets
    private val rootPanel = JPanel(BorderLayout())
    private val statsLabel = JBLabel()
    private val projectCombo = ComboBox<ProjectOption>()
    private val groupCombo = ComboBox(WorktreeGrouping.entries.toTypedArray())
    private val sortCombo = ComboBox(WorktreeSort.entries.toTypedArray())
    private val searchField = SearchTextField(false)
    private val assessDirtyButton = JButton("Assess Dirty")
    private val refreshButton = JButton("Refresh", AllIcons.Actions.Refresh)

    private val filterBar = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(4)))
    private val cleanAllSafeButton = JButton("Clean All Safe")
    private val removeSelectedButton = JButton("Remove Selected")
    private val deleteBranchesCheck = JBCheckBox("Delete merged branches", true)
    private val settleSessionsCheck = JBCheckBox("Settle sessions", true)
    private val batchSummaryLabel = JBLabel()

    private val listContainer = VerticalTrackPanel()
    private val inspectorContainer = VerticalTrackPanel(fillHeight = true)

    private var suppressComboEvents = false

    private val serviceListener: () -> Unit = {
        SwingUtilities.invokeLater {
            if (disposed) return@invokeLater
            if (service.worktreeGeneration != lastWorktreeGeneration) {
                lastWorktreeGeneration = service.worktreeGeneration
                startScan()
            } else {
                refreshSessionSummariesInPlace()
            }
        }
    }

    private val focusListener: (WorktreeFocusRequest) -> Unit = { req ->
        SwingUtilities.invokeLater {
            if (!disposed) applyFocusRequest(req)
        }
    }

    init {
        buildLayout()
        installShortcuts()
        service.subscribe(this, serviceListener)
        filesService.addFocusListener(focusListener)
        filesService.consumePendingFocus()?.let { applyFocusRequest(it, triggerScan = false) }
        startScan()
    }

    override fun getComponent(): JComponent = rootPanel
    override fun getPreferredFocusedComponent(): JComponent = searchField
    override fun getName(): String = "Worktrees"
    override fun getFile(): VirtualFile = file
    override fun setState(state: FileEditorState) {}
    override fun isModified(): Boolean = false
    override fun isValid(): Boolean = true
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}

    override fun dispose() {
        disposed = true
        scanCancel.set(true)
        batchAssessCancel.set(true)
        filesService.removeFocusListener(focusListener)
    }

    private fun buildLayout() {
        rootPanel.background = WT_BG

        // --- Row 1: Header & Controls ---
        val titleBlock = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
            isOpaque = false
            add(JBLabel(AllIcons.Vcs.Branch))
            add(JBLabel("Worktrees Manager").apply { font = JBFont.h4().asBold() })
            add(statsLabel.apply {
                font = JBUI.Fonts.smallFont()
                foreground = UIUtil.getContextHelpForeground()
            })
        }

        projectCombo.renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?,
                value: Any?,
                index: Int,
                isSelected: Boolean,
                cellHasFocus: Boolean,
            ): Component {
                val c = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
                text = (value as? ProjectOption)?.label ?: "All Projects"
                return c
            }
        }
        projectCombo.addActionListener {
            if (suppressComboEvents) return@addActionListener
            selectedProjectRoot = (projectCombo.selectedItem as? ProjectOption)?.root
            rebuildAll()
        }

        groupCombo.renderer = enumRenderer<WorktreeGrouping> { "Group: ${it.label}" }
        groupCombo.selectedItem = grouping
        groupCombo.addActionListener {
            if (suppressComboEvents) return@addActionListener
            grouping = groupCombo.selectedItem as? WorktreeGrouping ?: WorktreeGrouping.PROJECT
            rebuildAll()
        }

        sortCombo.renderer = enumRenderer<WorktreeSort> { "Sort: ${it.label}" }
        sortCombo.selectedItem = sortMode
        sortCombo.addActionListener {
            if (suppressComboEvents) return@addActionListener
            sortMode = sortCombo.selectedItem as? WorktreeSort ?: WorktreeSort.SAFETY
            rebuildAll()
        }

        searchField.textEditor.emptyText.text = "Filter worktrees, branches, sessions..."
        searchField.preferredSize = Dimension(JBUI.scale(220), searchField.preferredSize.height)
        searchField.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = onSearch()
            override fun removeUpdate(e: DocumentEvent) = onSearch()
            override fun changedUpdate(e: DocumentEvent) = onSearch()
            private fun onSearch() {
                searchQuery = searchField.text
                rebuildAll()
            }
        })

        assessDirtyButton.isFocusable = false
        assessDirtyButton.toolTipText = "Ask Haiku to assess whether uncommitted changes in dirty worktrees are disposable or important"
        assessDirtyButton.addActionListener { runBatchAssessDirty() }

        refreshButton.isFocusable = false
        refreshButton.addActionListener { startScan() }

        val rightControls = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(projectCombo)
            add(groupCombo)
            add(sortCombo)
            add(searchField)
            add(assessDirtyButton)
            add(refreshButton)
        }

        val headerRow = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(10, 12, 6, 12)
            add(titleBlock, BorderLayout.WEST)
            add(rightControls, BorderLayout.EAST)
        }

        // --- Row 2: Filter Pills ---
        filterBar.isOpaque = false
        filterBar.border = JBUI.Borders.empty(0, 8, 6, 12)

        // --- Row 3: Batch Action Bar ---
        val selectLinks = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
            isOpaque = false
            add(ActionLink("Select Safe") { selectByPredicate { it.verdict == SafetyVerdict.SAFE && it.canRemoveCleanly } })
            add(ActionLink("Select Merged") { selectByPredicate { it.isMerged && it.canRemoveCleanly } })
            add(ActionLink("None") {
                checkedPaths.clear()
                rebuildAll()
            })
        }

        cleanAllSafeButton.isFocusable = false
        cleanAllSafeButton.addActionListener { confirmAndCleanAllSafe() }

        removeSelectedButton.isFocusable = false
        removeSelectedButton.addActionListener { confirmAndRemoveChecked() }

        deleteBranchesCheck.isOpaque = false
        settleSessionsCheck.isOpaque = false
        deleteBranchesCheck.addActionListener { updateBatchControls() }
        settleSessionsCheck.addActionListener { updateBatchControls() }

        val batchLeft = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
            isOpaque = false
            add(selectLinks)
            add(cleanAllSafeButton)
            add(removeSelectedButton)
            add(deleteBranchesCheck)
            add(settleSessionsCheck)
        }

        val batchBar = JPanel(BorderLayout()).apply {
            background = WT_BAR
            border = JBUI.Borders.compound(
                JBUI.Borders.customLine(JBColor.border(), 1, 0, 1, 0),
                JBUI.Borders.empty(6, 10),
            )
            add(batchLeft, BorderLayout.WEST)
            add(batchSummaryLabel.apply {
                font = JBUI.Fonts.smallFont()
                foreground = UIUtil.getContextHelpForeground()
                border = JBUI.Borders.emptyRight(6)
            }, BorderLayout.EAST)
        }

        val north = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(headerRow)
            add(filterBar)
            add(batchBar)
        }

        // --- Center: Master–Detail Splitter ---
        listContainer.border = JBUI.Borders.empty(8, 10)
        val masterScroll = ScrollPaneFactory.createScrollPane(
            listContainer,
            ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
            ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
        ).apply {
            border = JBUI.Borders.empty()
            viewport.background = WT_BG
        }

        inspectorContainer.border = JBUI.Borders.empty(12, 14)
        val detailScroll = ScrollPaneFactory.createScrollPane(
            inspectorContainer,
            ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
            ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
        ).apply {
            border = JBUI.Borders.empty()
            viewport.background = WT_BG
        }

        val splitter = OnePixelSplitter(false, 0.54f).apply {
            firstComponent = masterScroll
            secondComponent = detailScroll
            setHonorComponentsMinimumSize(true)
        }

        rootPanel.add(north, BorderLayout.NORTH)
        rootPanel.add(splitter, BorderLayout.CENTER)
    }

    private fun installShortcuts() {
        val im = rootPanel.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
        val am = rootPanel.actionMap
        fun bind(key: KeyStroke, name: String, action: () -> Unit) {
            im.put(key, name)
            am.put(name, object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent) {
                    if (searchField.textEditor.hasFocus()) return
                    action()
                }
            })
        }
        bind(KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0), "wt-next") { moveFocus(1) }
        bind(KeyStroke.getKeyStroke(KeyEvent.VK_UP, 0), "wt-prev") { moveFocus(-1) }
        bind(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), "wt-toggle") {
            val item = focusedPath?.let { itemsByPath[it] } ?: return@bind
            if (item.canRemoveCleanly) {
                if (!checkedPaths.remove(item.path)) checkedPaths.add(item.path)
                rebuildAll()
            }
        }
        bind(KeyStroke.getKeyStroke(KeyEvent.VK_D, 0), "wt-diff") {
            val item = focusedPath?.let { itemsByPath[it] } ?: return@bind
            openDiffFor(item, uncommitted = item.isDirty)
        }
    }

    private fun moveFocus(delta: Int) {
        if (visibleOrderedPaths.isEmpty()) return
        val idx = focusedPath?.let { visibleOrderedPaths.indexOf(it) } ?: -1
        val next = when {
            idx < 0 -> if (delta > 0) 0 else visibleOrderedPaths.lastIndex
            else -> (idx + delta).coerceIn(0, visibleOrderedPaths.lastIndex)
        }
        focusedPath = visibleOrderedPaths[next]
        rebuildAll()
    }

    private fun applyFocusRequest(req: WorktreeFocusRequest, triggerScan: Boolean = true) {
        if (req.extraCandidateDirs.isNotEmpty()) {
            extraCandidateDirs.addAll(req.extraCandidateDirs.map { it.toAbsolutePath().normalize() })
        }
        if (req.projectRoot != null) {
            selectedProjectRoot = req.projectRoot
        }
        if (req.worktreePath != null) {
            focusedPath = req.worktreePath
            activeFilter = WorktreeFilter.ALL
        }
        if (triggerScan) {
            if (req.worktreePath != null && req.worktreePath in itemsByPath) {
                rebuildAll()
            } else {
                startScan()
            }
        }
    }

    // --- Scanning & Live Refresh ---

    private fun collectScanInputsOnEdt(): Pair<Set<Path>, WorktreeScanInputs> {
        val candidateDirs = LinkedHashSet<Path>().apply {
            addAll(collectAllCandidateDirsOnEdt())
            addAll(extraCandidateDirs)
        }
        val openTabIds = HashSet<String>()
        for (p in ProjectManager.getInstance().openProjects) {
            if (p.isDisposed) continue
            for (vf in FileEditorManager.getInstance(p).openFiles) {
                sessionFileOf(vf)?.let { openTabIds += it.sessionId }
            }
        }
        val detachedIds = terminals.detached().mapTo(HashSet()) { it.second.sessionId }
        val inputs = WorktreeScanInputs(
            mainRoots = emptySet(),
            sessions = service.listed,
            pins = service.pins,
            live = service.live,
            unread = service.unread,
            openTabSessionIds = openTabIds,
            detachedSessionIds = detachedIds,
            activeRefs = collectActiveWorktreeRefsOnEdt(),
            openProjectDirs = collectOpenProjectDirsOnEdt(),
        )
        return candidateDirs to inputs
    }

    private fun startScan() {
        scanCancel.set(true)
        val cancel = AtomicBoolean(false)
        scanCancel = cancel
        scanInProgress = true
        scanPhase2Remaining = 0
        refreshButton.isEnabled = false
        updateHeaderStats()

        val (candidateDirs, baseInputs) = collectScanInputsOnEdt()

        bgExecutor.execute {
            val roots = discoverMainRoots(candidateDirs)
            if (cancel.get() || disposed) return@execute
            val listing = listWorktreesFast(baseInputs.copy(mainRoots = roots))
            if (cancel.get() || disposed) return@execute

            invokeOnEdt {
                if (cancel.get() || disposed) return@invokeOnEdt
                mainRoots = listing.mainRoots.sortedBy { (it.fileName ?: it).toString().lowercase() }
                scanErrors = listing.errors
                val oldByPath = itemsByPath.toMap()
                itemsByPath.clear()
                for (item in listing.items) {
                    // Keep prior details momentarily if re-scanning so UI doesn't flash blank.
                    val prior = oldByPath[item.path]
                    itemsByPath[item.path] = if (prior?.details != null) {
                        item.copy(details = prior.details, detailsLoaded = false)
                    } else item
                }
                checkedPaths.retainAll(itemsByPath.keys)
                if (focusedPath != null && focusedPath !in itemsByPath) {
                    focusedPath = null
                }
                scanPhase2Remaining = listing.items.size
                refreshProjectCombo()
                rebuildAll()
            }

            if (listing.items.isEmpty()) {
                invokeOnEdt {
                    if (cancel.get() || disposed) return@invokeOnEdt
                    scanInProgress = false
                    refreshButton.isEnabled = true
                    updateHeaderStats()
                }
                return@execute
            }

            enrichWorktreesProgressive(
                items = listing.items,
                measureDiskSize = true,
                cancelled = cancel,
            ) { enriched ->
                invokeOnEdt {
                    if (cancel.get() || disposed) return@invokeOnEdt
                    if (enriched.path in itemsByPath) {
                        itemsByPath[enriched.path] = enriched
                        // Invalidate stale Haiku assessment if dirty signature changed
                        assessments[enriched.path]?.let { prev ->
                            if (prev.signature != enriched.dirtySignature) assessments.remove(enriched.path)
                        }
                    }
                    scanPhase2Remaining = (scanPhase2Remaining - 1).coerceAtLeast(0)
                    rebuildAll()
                }
            }

            invokeOnEdt {
                if (cancel.get() || disposed) return@invokeOnEdt
                scanInProgress = false
                scanPhase2Remaining = 0
                refreshButton.isEnabled = true
                rebuildAll()
            }
        }
    }

    /** Fast EDT refresh of session counts/statuses when ClaudeSessionsService changes without running git. */
    private fun refreshSessionSummariesInPlace() {
        if (itemsByPath.isEmpty()) return
        val (_, inputs) = collectScanInputsOnEdt()
        for ((path, item) in itemsByPath.entries.toList()) {
            val updatedSessions = buildSessionSummary(path, inputs)
            val openIde = inputs.openProjectDirs
                .map { it.toAbsolutePath().normalize() }
                .firstOrNull { isPathAtOrUnder(it, path) }
            itemsByPath[path] = item.copy(sessions = updatedSessions, openIdeProject = openIde)
        }
        rebuildAll()
    }

    private fun refreshProjectCombo() {
        suppressComboEvents = true
        try {
            val options = buildList {
                add(ProjectOption(null, "All Projects (${itemsByPath.size})"))
                for (root in mainRoots) {
                    val count = itemsByPath.values.count { it.mainRoot == root }
                    val name = (root.fileName ?: root).toString()
                    add(ProjectOption(root, "$name ($count)"))
                }
            }
            projectCombo.model = DefaultComboBoxModel(options.toTypedArray())
            val selectedOpt = options.firstOrNull { it.root == selectedProjectRoot } ?: options.first()
            selectedProjectRoot = selectedOpt.root
            projectCombo.selectedItem = selectedOpt
        } finally {
            suppressComboEvents = false
        }
    }

    // --- Rendering ---

    private fun rebuildAll() {
        val allItems = itemsByPath.values.toList()
        val projectScoped = filterWorktreeItems(allItems, selectedProjectRoot, WorktreeFilter.ALL, "")
        val filtered = sortWorktreeItems(
            filterWorktreeItems(allItems, selectedProjectRoot, activeFilter, searchQuery),
            sortMode,
        )

        // Ensure a valid focused item
        if (focusedPath == null || filtered.none { it.path == focusedPath }) {
            focusedPath = filtered.firstOrNull()?.path
        }

        updateHeaderStats()
        rebuildFilterBar(projectScoped)
        rebuildMasterList(filtered)
        rebuildInspector(focusedPath?.let { itemsByPath[it] })
        updateBatchControls()
    }

    private fun updateHeaderStats() {
        val all = itemsByPath.values
        val safeCount = all.count { it.verdict == SafetyVerdict.SAFE }
        val reclaimable = all.filter { it.verdict == SafetyVerdict.SAFE }.mapNotNull { it.diskSizeBytes }.sum()
        statsLabel.text = buildString {
            append("${all.size} worktree${if (all.size == 1) "" else "s"}")
            if (safeCount > 0) append(" · $safeCount safe")
            if (reclaimable > 0L) append(" · ~${formatBytes(reclaimable)} reclaimable")
            if (scanInProgress) {
                append(if (scanPhase2Remaining > 0) " · checking git ($scanPhase2Remaining left)..." else " · scanning...")
            }
        }

        val unassessedDirty = all.count { it.isDirty && !it.isPrunable && !assessments.containsKey(it.path) && it.path !in assessingPaths }
        val runningAssess = assessingPaths.size
        assessDirtyButton.text = when {
            runningAssess > 0 -> "Assessing ($runningAssess)..."
            unassessedDirty > 0 -> "Assess Dirty ($unassessedDirty)"
            else -> "Assess Dirty"
        }
        assessDirtyButton.isEnabled = unassessedDirty > 0 && runningAssess == 0
    }

    private fun rebuildFilterBar(scopedItems: List<WorktreeItem>) {
        filterBar.removeAll()
        fun countFor(f: WorktreeFilter) = filterWorktreeItems(scopedItems, null, f, "").size
        for (f in WorktreeFilter.entries) {
            val count = countFor(f)
            val tone = when (f) {
                WorktreeFilter.SAFE -> WT_GREEN
                WorktreeFilter.REVIEW -> WT_AMBER
                WorktreeFilter.ACTIVE -> WT_RED
                WorktreeFilter.DIRTY -> WT_ORANGE
                else -> null
            }
            filterBar.add(
                FilterPillButton("${f.label} ($count)", active = activeFilter == f, accent = tone) {
                    activeFilter = f
                    rebuildAll()
                },
            )
        }
        filterBar.revalidate()
        filterBar.repaint()
    }

    private fun rebuildMasterList(filtered: List<WorktreeItem>) {
        listContainer.removeAll()
        val orderedPaths = ArrayList<Path>(filtered.size)
        val now = Instant.now()

        for (err in scanErrors) {
            listContainer.add(JBLabel(err).apply {
                foreground = WT_RED.fg
                alignmentX = Component.LEFT_ALIGNMENT
                border = JBUI.Borders.empty(2, 4, 6, 4)
            })
        }

        if (filtered.isEmpty()) {
            val msg = if (scanInProgress) "Scanning linked worktrees..."
            else if (itemsByPath.isEmpty()) "No linked git worktrees found across your projects."
            else "No worktrees match the current filter."
            listContainer.add(JBLabel(msg).apply {
                foreground = UIUtil.getContextHelpForeground()
                alignmentX = Component.LEFT_ALIGNMENT
                border = JBUI.Borders.empty(24, 12)
            })
            visibleOrderedPaths = emptyList()
            listContainer.revalidate()
            listContainer.repaint()
            return
        }

        when (grouping) {
            WorktreeGrouping.PROJECT -> {
                val byProject = filtered.groupBy { it.mainRoot }
                for ((root, groupItems) in byProject) {
                    val projName = (root.fileName ?: root).toString()
                    val safeInProj = groupItems.count { it.verdict == SafetyVerdict.SAFE }
                    val sizeInProj = groupItems.mapNotNull { it.diskSizeBytes }.sum()
                    val subtitle = buildList {
                        add("${groupItems.size}")
                        if (safeInProj > 0) add("$safeInProj safe")
                        if (sizeInProj > 0L) add(formatBytes(sizeInProj))
                    }.joinToString(" · ")
                    listContainer.add(groupHeader(projName, subtitle, UIUtil.getLabelForeground()))
                    for (item in groupItems) {
                        orderedPaths.add(item.path)
                        listContainer.add(worktreeRow(item, now))
                    }
                }
            }

            WorktreeGrouping.SAFETY -> {
                for (verdict in SafetyVerdict.entries) {
                    val groupItems = filtered.filter { it.verdict == verdict }
                    if (groupItems.isEmpty()) continue
                    val sizeInGroup = groupItems.mapNotNull { it.diskSizeBytes }.sum()
                    val subtitle = buildList {
                        add("${groupItems.size}")
                        if (sizeInGroup > 0L) add(formatBytes(sizeInGroup))
                    }.joinToString(" · ")
                    listContainer.add(groupHeader(verdict.label, subtitle, verdictTone(verdict).fg))
                    for (item in groupItems) {
                        orderedPaths.add(item.path)
                        listContainer.add(worktreeRow(item, now))
                    }
                }
            }
        }

        listContainer.add(Box.createVerticalGlue())
        visibleOrderedPaths = orderedPaths
        listContainer.revalidate()
        listContainer.repaint()
    }

    private fun groupHeader(title: String, meta: String, color: java.awt.Color): JComponent =
        JPanel(BorderLayout()).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            border = JBUI.Borders.empty(10, 4, 4, 4)
            maximumSize = Dimension(Int.MAX_VALUE, JBUI.scale(28))
            add(JBLabel(title).apply {
                font = JBFont.label().asBold()
                foreground = color
            }, BorderLayout.WEST)
            add(JBLabel(meta).apply {
                font = JBUI.Fonts.smallFont()
                foreground = UIUtil.getContextHelpForeground()
            }, BorderLayout.EAST)
        }

    private fun worktreeRow(item: WorktreeItem, now: Instant): JComponent {
        val isFocused = item.path == focusedPath
        val tone = verdictTone(item.verdict)

        val check = JBCheckBox("", item.path in checkedPaths).apply {
            isOpaque = false
            isEnabled = item.canRemoveCleanly
            toolTipText = when {
                item.canRemoveCleanly -> "Include in batch removal"
                item.isDirty -> "Has uncommitted changes — inspect on the right to Stash & Remove or Discard"
                item.isHardBlocked -> "Protected: active session, open IDE, or locked"
                else -> "Waiting for git check..."
            }
            addActionListener {
                if (isSelected) checkedPaths.add(item.path) else checkedPaths.remove(item.path)
                updateBatchControls()
            }
        }

        val topLine = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            add(JBLabel("●").apply {
                foreground = tone.fg
                font = JBUI.Fonts.smallFont()
            })
            add(JBLabel(item.name).apply {
                font = JBFont.label().asBold()
                if (item.isHardBlocked) foreground = UIUtil.getContextHelpForeground()
            })
            val branchText = item.branch ?: "detached"
            add(JBLabel("($branchText)").apply {
                foreground = UIUtil.getContextHelpForeground()
            })
            if (grouping == WorktreeGrouping.SAFETY) {
                add(StatusPill(item.projectName, WT_NEUTRAL))
            }
            item.created?.let { created ->
                add(JBLabel("· ${shortAge(created, now)}").apply {
                    font = JBUI.Fonts.smallFont()
                    foreground = UIUtil.getContextHelpForeground()
                })
            }
            item.diskSizeBytes?.let { bytes ->
                add(JBLabel("· ${formatBytes(bytes)}").apply {
                    font = JBUI.Fonts.smallFont()
                    foreground = UIUtil.getContextHelpForeground()
                })
            }
        }

        val pillsLine = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(5), JBUI.scale(2))).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            border = JBUI.Borders.emptyLeft(16)

            // Git state pills
            if (!item.detailsLoaded) {
                add(StatusPill("checking git...", WT_NEUTRAL))
            } else {
                when {
                    item.isPrunable -> add(StatusPill("missing dir · prune", WT_NEUTRAL))
                    item.isMerged -> {
                        val pr = item.details?.fate?.merged?.pr
                        add(StatusPill(if (pr != null) "PR #$pr merged" else "merged", WT_GREEN, bold = true))
                    }
                    item.commitsAhead == 0 -> add(StatusPill("0 ahead", WT_GREEN))
                    item.commitsAhead != null && item.commitsAhead!! > 0 ->
                        add(StatusPill("+${item.commitsAhead} unmerged", WT_ORANGE))
                }
                if (item.isDirty) {
                    val d = item.details!!
                    val label = if (d.hasOnlyNoise) "${d.uncommitted.size} dirty (noise)" else "${d.uncommitted.size} dirty (+${d.addedLines}/-${d.removedLines})"
                    add(StatusPill(label, if (d.hasOnlyNoise) WT_AMBER else WT_ORANGE, bold = !d.hasOnlyNoise))
                }
                if ((item.details?.stashCount ?: 0) > 0) {
                    add(StatusPill("${item.details!!.stashCount} stash", WT_BLUE))
                }
                assessments[item.path]?.let { a ->
                    add(StatusPill("AI: ${a.importance.label}", importanceTone(a.importance)))
                }
            }

            // Session pills
            val s = item.sessions
            if (s.liveCount > 0) {
                val tag = when {
                    s.needsInputCount > 0 -> "${s.liveCount} LIVE · needs input"
                    s.workingCount > 0 -> "${s.liveCount} LIVE · working"
                    else -> "${s.liveCount} LIVE"
                }
                add(StatusPill(tag, WT_RED, bold = true))
            } else if (s.openTabCount > 0) {
                add(StatusPill("${s.openTabCount} open tab", WT_RED))
            }
            if (s.pinnedCount > 0) {
                add(StatusPill("${s.pinnedCount} pinned", WT_AMBER))
            }
            if (s.unsettledCount > 0) {
                add(StatusPill("${s.unsettledCount} unsettled", WT_BLUE))
            }
            if (s.unreadCount > 0) {
                add(StatusPill("${s.unreadCount} unread", WT_BLUE, bold = true))
            }
            if (item.tree.locked) {
                add(StatusPill("locked", WT_RED, bold = true))
            }
            if (item.openIdeProject != null) {
                add(StatusPill("open in IDEA", WT_RED, bold = true))
            }
            if (!s.hasAnyNonSettled && !item.tree.locked && item.openIdeProject == null) {
                val settledLabel = if (s.settledCount > 0) "${s.settledCount} settled" else "no sessions"
                add(StatusPill(settledLabel, WT_NEUTRAL))
            }
        }

        val center = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(topLine)
            add(pillsLine)
        }

        return object : JPanel(BorderLayout(JBUI.scale(6), 0)) {
            private var hovered = false

            init {
                isOpaque = true
                background = if (isFocused) WT_ROW_SELECTED else WT_BG
                alignmentX = Component.LEFT_ALIGNMENT
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                border = JBUI.Borders.compound(
                    JBUI.Borders.customLine(if (isFocused) tone.fg else JBColor.border(), 0, if (isFocused) 3 else 0, 1, 0),
                    JBUI.Borders.empty(6, 8),
                )
                add(check, BorderLayout.WEST)
                add(center, BorderLayout.CENTER)
                val clickListener = object : MouseAdapter() {
                    override fun mouseEntered(e: MouseEvent) {
                        hovered = true
                        if (!isFocused) background = WT_ROW_HOVER
                    }

                    override fun mouseExited(e: MouseEvent) {
                        hovered = false
                        if (!isFocused) background = WT_BG
                    }

                    override fun mousePressed(e: MouseEvent) {
                        if (e.button == MouseEvent.BUTTON1) {
                            focusedPath = item.path
                            rebuildAll()
                        }
                    }
                }
                addMouseListener(clickListener)
                center.addMouseListener(clickListener)
                topLine.addMouseListener(clickListener)
                pillsLine.addMouseListener(clickListener)
            }

            override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
        }
    }

    // --- Inspector Pane (Detail) ---

    private fun rebuildInspector(item: WorktreeItem?) {
        inspectorContainer.removeAll()
        if (item == null) {
            inspectorContainer.add(JBLabel("Select a worktree on the left to inspect its git changes, sessions, and cleanup actions.").apply {
                foreground = UIUtil.getContextHelpForeground()
                alignmentX = Component.LEFT_ALIGNMENT
                border = JBUI.Borders.empty(24, 8)
            })
            inspectorContainer.revalidate()
            inspectorContainer.repaint()
            return
        }

        val now = Instant.now()
        val tone = verdictTone(item.verdict)

        // 1. Header Card
        val headerCard = InspectorCard().apply {
            val titleRow = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                isOpaque = false
                alignmentX = Component.LEFT_ALIGNMENT
                add(JBLabel(item.name).apply { font = JBFont.h3().asBold() }, BorderLayout.WEST)
                add(StatusPill(item.verdict.label, tone, bold = true), BorderLayout.EAST)
            }
            add(titleRow)
            add(Box.createVerticalStrut(JBUI.scale(4)))

            val branchInfo = buildString {
                append("Branch: ${item.branch ?: "detached"}")
                item.details?.base?.let { append("  →  $it") }
                if (item.isMerged) {
                    val pr = item.details?.fate?.merged?.pr
                    append(if (pr != null) "  (PR #$pr merged)" else "  (merged)")
                } else if (item.commitsAhead != null) {
                    append("  (${item.commitsAhead} commit${if (item.commitsAhead == 1) "" else "s"} ahead")
                    if (item.unpushedCommits > 0) append(", ${item.unpushedCommits} unpushed")
                    append(")")
                }
            }
            add(JBLabel(branchInfo).apply {
                alignmentX = Component.LEFT_ALIGNMENT
                foreground = UIUtil.getLabelForeground()
            })

            val metaParts = buildList {
                add(item.projectName)
                add(item.path.toString())
                item.created?.let { add("created ${shortAge(it, now)} ago") }
                item.diskSizeBytes?.let { add(formatBytes(it)) }
            }
            add(JBLabel(metaParts.joinToString(" · ")).apply {
                font = JBUI.Fonts.smallFont()
                foreground = UIUtil.getContextHelpForeground()
                alignmentX = Component.LEFT_ALIGNMENT
                border = JBUI.Borders.emptyTop(3)
            })

            if (!item.isPrunable && item.path.isDirectory()) {
                val quickLinks = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(10), 0)).apply {
                    isOpaque = false
                    alignmentX = Component.LEFT_ALIGNMENT
                    border = JBUI.Borders.emptyTop(8)
                    add(ActionLink("Open in IDEA") { openInIdea(project, item.path) })
                    add(ActionLink("Open in Terminal") { openInTerminal(project, item.path) })
                    add(ActionLink("Diff vs Base") { openDiffFor(item, uncommitted = false) })
                }
                add(quickLinks)
            }
        }
        inspectorContainer.add(headerCard)
        inspectorContainer.add(Box.createVerticalStrut(JBUI.scale(10)))

        // 2. Hard Blockers Card (when applicable)
        if (item.isHardBlocked) {
            val blockCard = InspectorCard(bgColor = WT_RED.bg, borderColor = WT_RED.fg).apply {
                add(sectionHeaderLabel("PROTECTED — CANNOT REMOVE RIGHT NOW"))
                for (reason in item.hardBlockReasons) {
                    add(JBLabel("• ${describeBlockReason(reason)}").apply {
                        foreground = WT_RED.fg
                        alignmentX = Component.LEFT_ALIGNMENT
                        border = JBUI.Borders.emptyBottom(2)
                    })
                }
            }
            inspectorContainer.add(blockCard)
            inspectorContainer.add(Box.createVerticalStrut(JBUI.scale(10)))
        }

        // 3. Uncommitted Changes & Haiku Assessment Card
        inspectorContainer.add(buildUncommittedCard(item))
        inspectorContainer.add(Box.createVerticalStrut(JBUI.scale(10)))

        // 4. Attached Sessions Card
        inspectorContainer.add(buildSessionsCard(item, now))
        inspectorContainer.add(Box.createVerticalStrut(JBUI.scale(10)))

        // 5. Actions Card
        inspectorContainer.add(buildActionsCard(item))
        inspectorContainer.add(Box.createVerticalGlue())

        inspectorContainer.revalidate()
        inspectorContainer.repaint()
    }

    private fun buildUncommittedCard(item: WorktreeItem): JComponent {
        val details = item.details
        return InspectorCard().apply {
            val top = JPanel(BorderLayout()).apply {
                isOpaque = false
                alignmentX = Component.LEFT_ALIGNMENT
                val heading = when {
                    !item.detailsLoaded -> "UNCOMMITTED CHANGES (CHECKING...)"
                    details == null || details.uncommitted.isEmpty() -> "UNCOMMITTED CHANGES (CLEAN)"
                    else -> "UNCOMMITTED CHANGES (${details.uncommitted.size} FILE${if (details.uncommitted.size == 1) "" else "S"} · +${details.addedLines} / -${details.removedLines})"
                }
                add(sectionHeaderLabel(heading), BorderLayout.WEST)
                if (item.isDirty && !item.isPrunable && item.path.isDirectory()) {
                    val links = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(8), 0)).apply {
                        isOpaque = false
                        add(ActionLink("Show Diff") { openDiffFor(item, uncommitted = true) })
                        val isAssessing = item.path in assessingPaths
                        val assessLink = ActionLink(if (isAssessing) "Assessing..." else "Assess with Haiku") {
                            if (item.path !in assessingPaths) runSingleAssess(item)
                        }.apply { isEnabled = !isAssessing }
                        add(assessLink)
                    }
                    add(links, BorderLayout.EAST)
                }
            }
            add(top)

            if (!item.detailsLoaded) {
                add(JBLabel("Reading git status and branch history...").apply {
                    foreground = UIUtil.getContextHelpForeground()
                    alignmentX = Component.LEFT_ALIGNMENT
                })
                return@apply
            }

            if (details == null || details.uncommitted.isEmpty()) {
                val cleanText = if (item.isPrunable) "Directory no longer exists on disk (safe to prune)."
                else "Working tree is clean — no modified, staged, or untracked files."
                add(JBLabel(cleanText).apply {
                    foreground = WT_GREEN.fg
                    alignmentX = Component.LEFT_ALIGNMENT
                })
                if ((details?.stashCount ?: 0) > 0) {
                    add(JBLabel("Note: ${details!!.stashCount} git stash entry(ies) recorded on this branch.").apply {
                        font = JBUI.Fonts.smallFont()
                        foreground = WT_BLUE.fg
                        alignmentX = Component.LEFT_ALIGNMENT
                        border = JBUI.Borders.emptyTop(4)
                    })
                }
                return@apply
            }

            // Haiku assessment banner (if present or failed)
            assessments[item.path]?.let { a ->
                val aTone = importanceTone(a.importance)
                val banner = InspectorCard(bgColor = aTone.bg, borderColor = aTone.fg, insets = JBUI.insets(8, 10)).apply {
                    add(JBLabel("Haiku Assessment: ${a.importance.label}").apply {
                        font = JBFont.small().asBold()
                        foreground = aTone.fg
                        alignmentX = Component.LEFT_ALIGNMENT
                    })
                    add(wrappedText(a.summary, aTone.fg))
                }
                add(banner)
                add(Box.createVerticalStrut(JBUI.scale(6)))
            }
            assessmentErrors[item.path]?.let { err ->
                add(JBLabel("Haiku assessment failed: $err").apply {
                    font = JBUI.Fonts.smallFont()
                    foreground = WT_RED.fg
                    alignmentX = Component.LEFT_ALIGNMENT
                    border = JBUI.Borders.emptyBottom(6)
                })
            }

            if (details.hasOnlyNoise) {
                add(JBLabel("All uncommitted files match config/noise heuristics (e.g. .claude/ or .worktreeinclude).").apply {
                    font = JBUI.Fonts.smallFont()
                    foreground = WT_AMBER.fg
                    alignmentX = Component.LEFT_ALIGNMENT
                    border = JBUI.Borders.emptyBottom(4)
                })
            }

            // File list (cap at 30 inline with overflow note)
            val shownFiles = details.uncommitted.take(30)
            for ((idx, df) in shownFiles.withIndex()) {
                val fc = df.change
                val kindCode = when (fc.kind) {
                    FileChange.Kind.ADDED -> "A"
                    FileChange.Kind.MODIFIED -> "M"
                    FileChange.Kind.DELETED -> "D"
                    FileChange.Kind.UNTRACKED -> "?"
                }
                val kindColor = when (fc.kind) {
                    FileChange.Kind.ADDED -> WT_GREEN.fg
                    FileChange.Kind.MODIFIED -> WT_BLUE.fg
                    FileChange.Kind.DELETED -> WT_RED.fg
                    FileChange.Kind.UNTRACKED -> WT_ORANGE.fg
                }
                val fileRow = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(1))).apply {
                    isOpaque = false
                    alignmentX = Component.LEFT_ALIGNMENT
                    add(JBLabel(kindCode).apply {
                        font = JBFont.small().asBold()
                        foreground = kindColor
                    })
                    add(ActionLink(fc.path) { openDiffFor(item, uncommitted = true, selectedIndex = idx) }.apply {
                        font = JBUI.Fonts.smallFont()
                    })
                    if (fc.added > 0 || fc.removed > 0) {
                        add(JBLabel("+${fc.added} -${fc.removed}").apply {
                            font = JBUI.Fonts.smallFont()
                            foreground = UIUtil.getContextHelpForeground()
                        })
                    }
                    if (df.hint == FileImportanceHint.CONFIG_OR_NOISE) {
                        add(StatusPill("config/noise", WT_NEUTRAL))
                    }
                }
                add(fileRow)
            }
            if (details.uncommitted.size > shownFiles.size) {
                add(JBLabel("... and ${details.uncommitted.size - shownFiles.size} more file(s) — click Show Diff to view all.").apply {
                    font = JBUI.Fonts.smallFont()
                    foreground = UIUtil.getContextHelpForeground()
                    alignmentX = Component.LEFT_ALIGNMENT
                    border = JBUI.Borders.emptyTop(4)
                })
            }
        }
    }

    private fun buildSessionsCard(item: WorktreeItem, now: Instant): JComponent {
        val s = item.sessions
        return InspectorCard().apply {
            val top = JPanel(BorderLayout()).apply {
                isOpaque = false
                alignmentX = Component.LEFT_ALIGNMENT
                val counts = buildList {
                    if (s.liveCount > 0) add("${s.liveCount} live")
                    if (s.pinnedCount > 0) add("${s.pinnedCount} pinned")
                    if (s.unsettledCount > 0) add("${s.unsettledCount} unsettled")
                    if (s.settledCount > 0) add("${s.settledCount} settled")
                }.ifEmpty { listOf("none") }.joinToString(" · ")
                add(sectionHeaderLabel("ATTACHED SESSIONS ($counts)"), BorderLayout.WEST)
                if (s.unsettledIds.isNotEmpty()) {
                    add(ActionLink("Settle All (${s.unsettledIds.size})") {
                        service.updatePins { it.settle(s.unsettledIds) }
                    }, BorderLayout.EAST)
                }
            }
            add(top)

            if (s.sessions.isEmpty() && s.extraLiveLabels.isEmpty()) {
                add(JBLabel("No Claude sessions associated with this worktree.").apply {
                    foreground = UIUtil.getContextHelpForeground()
                    alignmentX = Component.LEFT_ALIGNMENT
                })
                return@apply
            }

            for (extra in s.extraLiveLabels) {
                add(JBLabel("● $extra").apply {
                    foreground = WT_RED.fg
                    alignmentX = Component.LEFT_ALIGNMENT
                    border = JBUI.Borders.emptyBottom(4)
                })
            }

            for (info in s.sessions) {
                val left = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                    isOpaque = false
                    add(JBLabel(info.title).apply {
                        font = if (!info.isSettled) JBFont.label().asBold() else JBFont.label()
                        if (info.isSettled) foreground = UIUtil.getContextHelpForeground()
                    })
                    if (info.isLiveProcess) {
                        val st = info.liveStatus?.name?.lowercase()?.replace('_', ' ') ?: "live"
                        add(StatusPill("LIVE: $st", WT_RED, bold = true))
                    } else if (info.isOpenTab) {
                        add(StatusPill("open tab", WT_RED))
                    } else if (info.isDetached) {
                        add(StatusPill("detached", WT_RED))
                    }
                    if (info.isPinned) add(StatusPill("pinned", WT_AMBER))
                    if (info.isUnread) add(StatusPill("unread", WT_BLUE, bold = true))
                    if (!info.isSettled) add(StatusPill("unsettled", WT_BLUE)) else add(StatusPill("settled", WT_NEUTRAL))
                    add(JBLabel("· ${shortAge(info.lastMessage, now)}").apply {
                        font = JBUI.Fonts.smallFont()
                        foreground = UIUtil.getContextHelpForeground()
                    })
                }

                val right = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
                    isOpaque = false
                    info.session?.let { cs ->
                        add(ActionLink("Open") { ClaudeSessionOpener.open(project, cs, switchToWindow = true) })
                    }
                    if (info.isOpenTab && !info.isWorkingOrNeedsInput) {
                        add(ActionLink("Close Tab") { closeSessionTabs(info.id) })
                    }
                    if (info.isPinned) {
                        add(ActionLink("Unpin") { service.updatePins { it.unpin(listOf(info.id)) } })
                    }
                    if (!info.isSettled) {
                        add(ActionLink("Settle") { service.updatePins { it.settle(listOf(info.id)) } })
                    }
                }

                val row = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                    isOpaque = false
                    alignmentX = Component.LEFT_ALIGNMENT
                    border = JBUI.Borders.empty(3, 0)
                    maximumSize = Dimension(Int.MAX_VALUE, JBUI.scale(28))
                    add(left, BorderLayout.WEST)
                    add(right, BorderLayout.EAST)
                }
                add(row)
            }
        }
    }

    private fun buildActionsCard(item: WorktreeItem): JComponent = InspectorCard().apply {
        add(sectionHeaderLabel("CLEANUP ACTIONS"))

        val buttons = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), JBUI.scale(4))).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }

        when {
            !item.detailsLoaded -> {
                add(JBLabel("Waiting for git inspection to complete...").apply {
                    foreground = UIUtil.getContextHelpForeground()
                    alignmentX = Component.LEFT_ALIGNMENT
                })
            }

            item.isHardBlocked -> {
                add(JBLabel("Close active sessions/tabs or unlock the worktree above before removing.").apply {
                    foreground = UIUtil.getContextHelpForeground()
                    alignmentX = Component.LEFT_ALIGNMENT
                })
            }

            item.isPrunable -> {
                buttons.add(JButton("Prune Missing Worktree").apply {
                    isFocusable = false
                    addActionListener { executeSingleRemoval(item, RemovalMode.SAFE) }
                })
                add(buttons)
            }

            item.canRemoveCleanly -> {
                val label = if (item.sessions.unsettledIds.isNotEmpty() && settleSessionsCheck.isSelected) {
                    "Remove Worktree & Settle (${item.sessions.unsettledIds.size})"
                } else "Remove Worktree"
                buttons.add(JButton(label).apply {
                    isFocusable = false
                    addActionListener { confirmAndRemoveSingleClean(item) }
                })
                add(buttons)
            }

            item.canStashOrForceRemove -> {
                buttons.add(JButton("Stash & Remove").apply {
                    isFocusable = false
                    toolTipText = "Runs `git stash push --include-untracked` then cleanly removes the worktree"
                    addActionListener { executeSingleRemoval(item, RemovalMode.STASH_AND_REMOVE) }
                })
                buttons.add(JButton("Discard Changes & Remove...").apply {
                    isFocusable = false
                    foreground = WT_RED.fg
                    toolTipText = "Runs `git worktree remove --force` after confirmation, permanently discarding uncommitted files"
                    addActionListener { confirmAndForceRemove(item) }
                })
                add(buttons)
            }
        }
    }

    private fun updateBatchControls() {
        val safeItems = itemsByPath.values.filter { it.verdict == SafetyVerdict.SAFE && it.canRemoveCleanly }
        cleanAllSafeButton.text = "Clean All Safe (${safeItems.size})"
        cleanAllSafeButton.isEnabled = safeItems.isNotEmpty()

        val validChecked = checkedPaths.mapNotNull { itemsByPath[it] }.filter { it.canRemoveCleanly }
        removeSelectedButton.text = if (validChecked.isEmpty()) "Remove Selected" else "Remove Selected (${validChecked.size})"
        removeSelectedButton.isEnabled = validChecked.isNotEmpty()

        val branches = if (deleteBranchesCheck.isSelected) validChecked.count { it.canDeleteLocalBranch } else 0
        val bytes = validChecked.mapNotNull { it.diskSizeBytes }.sum()
        batchSummaryLabel.text = buildString {
            append("${validChecked.size} selected")
            if (branches > 0) append(" · $branches branch${if (branches == 1) "" else "es"} to delete")
            if (bytes > 0L) append(" · ~${formatBytes(bytes)}")
        }
    }

    // --- Actions & Execution ---

    private fun selectByPredicate(predicate: (WorktreeItem) -> Boolean) {
        checkedPaths.clear()
        val visibleSet = visibleOrderedPaths.toHashSet()
        for (item in itemsByPath.values) {
            if (item.path in visibleSet && item.canRemoveCleanly && predicate(item)) {
                checkedPaths.add(item.path)
            }
        }
        rebuildAll()
    }

    private fun closeSessionTabs(sessionId: String) {
        for (p in ProjectManager.getInstance().openProjects) {
            if (p.isDisposed) continue
            val fem = FileEditorManager.getInstance(p)
            for (vf in fem.openFiles) {
                if (sessionFileOf(vf)?.sessionId == sessionId) {
                    fem.closeFile(vf)
                }
            }
        }
        refreshSessionSummariesInPlace()
    }

    private fun openDiffFor(item: WorktreeItem, uncommitted: Boolean, selectedIndex: Int = 0) {
        if (!item.path.isDirectory()) return
        background(project, "Reading git changes", { Git.state(item.path) }) { state ->
            when {
                state == null -> Messages.showInfoMessage(project, "Could not read git state for ${item.path}.", "Show Diff")
                uncommitted && !state.uncommitted.isNullOrEmpty() -> showUncommittedDiff(project, state, selectedIndex)
                !state.changes.isNullOrEmpty() -> showBaseDiff(project, state, selectedIndex)
                else -> Messages.showInfoMessage(project, "No changes to show in ${item.path}.", "Show Diff")
            }
        }
    }

    private fun confirmAndCleanAllSafe() {
        val safeItems = itemsByPath.values.filter { it.verdict == SafetyVerdict.SAFE && it.canRemoveCleanly }
        if (safeItems.isEmpty()) return
        val branches = if (deleteBranchesCheck.isSelected) safeItems.count { it.canDeleteLocalBranch } else 0
        val bytes = safeItems.mapNotNull { it.diskSizeBytes }.sum()
        val msg = buildString {
            appendLine("Remove ${safeItems.size} safe worktree${if (safeItems.size == 1) "" else "s"}?")
            if (branches > 0) appendLine("• Delete $branches merged local branch${if (branches == 1) "" else "es"}")
            if (bytes > 0L) appendLine("• Reclaim approximately ${formatBytes(bytes)} on disk")
        }.trim()
        if (Messages.showYesNoDialog(project, msg, "Clean All Safe Worktrees", null) != Messages.YES) return
        val instructions = safeItems.map {
            WorktreeRemovalInstruction(
                item = it,
                mode = RemovalMode.SAFE,
                deleteBranch = deleteBranchesCheck.isSelected && it.canDeleteLocalBranch,
                settleSessions = settleSessionsCheck.isSelected,
            )
        }
        runRemovals(instructions)
    }

    private fun confirmAndRemoveChecked() {
        val selected = checkedPaths.mapNotNull { itemsByPath[it] }.filter { it.canRemoveCleanly }
        if (selected.isEmpty()) return
        val unmerged = selected.filter { !it.isMerged && (it.commitsAhead ?: 0) > 0 }
        if (unmerged.isNotEmpty()) {
            val names = unmerged.joinToString("\n") { "• ${it.name} (+${it.commitsAhead} unmerged commit(s))" }
            val confirm = Messages.showYesNoDialog(
                project,
                "The following selected worktrees have unmerged commits (local branches will be kept):\n\n$names\n\nRemove ${selected.size} worktree(s)?",
                "Remove Selected Worktrees",
                null,
            )
            if (confirm != Messages.YES) return
        }
        val instructions = selected.map {
            WorktreeRemovalInstruction(
                item = it,
                mode = RemovalMode.SAFE,
                deleteBranch = deleteBranchesCheck.isSelected && it.canDeleteLocalBranch,
                settleSessions = settleSessionsCheck.isSelected,
            )
        }
        runRemovals(instructions)
    }

    private fun confirmAndRemoveSingleClean(item: WorktreeItem) {
        if (!item.isMerged && (item.commitsAhead ?: 0) > 0) {
            val confirm = Messages.showYesNoDialog(
                project,
                "Worktree '${item.name}' has ${item.commitsAhead} unmerged commit(s). The local branch '${item.branch}' will be kept.\n\nRemove worktree directory?",
                "Remove Worktree",
                null,
            )
            if (confirm != Messages.YES) return
        }
        executeSingleRemoval(item, RemovalMode.SAFE)
    }

    private fun confirmAndForceRemove(item: WorktreeItem) {
        val files = item.details?.uncommitted.orEmpty()
        val sample = files.take(12).joinToString("\n") { "  • ${it.change.path} (${it.change.kind.name.lowercase()})" }
        val extra = if (files.size > 12) "\n  ... and ${files.size - 12} more file(s)" else ""
        val unmergedNote = if (!item.isMerged && (item.commitsAhead ?: 0) > 0) {
            "\n\nNote: Branch '${item.branch}' also has ${item.commitsAhead} unmerged commit(s) (the local branch will be kept)."
        } else ""
        val confirm = Messages.showYesNoDialog(
            project,
            "Permanently discard ${files.size} uncommitted file(s) and force-remove worktree '${item.name}'?\n\n$sample$extra$unmergedNote\n\nThis cannot be undone.",
            "Discard Changes & Remove Worktree",
            "Discard & Remove",
            "Cancel",
            Messages.getWarningIcon(),
        )
        if (confirm != Messages.YES) return
        executeSingleRemoval(item, RemovalMode.FORCE_DISCARD)
    }

    private fun executeSingleRemoval(item: WorktreeItem, mode: RemovalMode) {
        runRemovals(
            listOf(
                WorktreeRemovalInstruction(
                    item = item,
                    mode = mode,
                    deleteBranch = deleteBranchesCheck.isSelected && item.canDeleteLocalBranch,
                    settleSessions = settleSessionsCheck.isSelected,
                ),
            ),
        )
    }

    private fun runRemovals(instructions: List<WorktreeRemovalInstruction>) {
        if (instructions.isEmpty()) return
        val freshRefs = collectActiveWorktreeRefsOnEdt().map { it.dir }
        val freshOpenProjects = collectOpenProjectDirsOnEdt()

        background(project, "Removing worktrees", {
            val liveNow = readFreshLiveDirsOffEdt()
            val allInUse = freshRefs + liveNow
            executeWorktreeRemovals(
                instructions = instructions,
                inUse = { treePath -> allInUse.any { isPathAtOrUnder(it, treePath) } },
                isOpenProject = { treePath -> freshOpenProjects.any { isPathAtOrUnder(it, treePath) } },
            )
        }) { report ->
            if (report.settledSessionIds.isNotEmpty()) {
                service.updatePins { it.settle(report.settledSessionIds) }
            }
            for (removed in report.removedPaths) {
                itemsByPath.remove(removed)
                checkedPaths.remove(removed)
                assessments.remove(removed)
                assessmentErrors.remove(removed)
                if (focusedPath == removed) focusedPath = null
            }
            if (report.removedCount > 0) {
                service.notifyWorktreesChanged()
                lastWorktreeGeneration = service.worktreeGeneration
            }
            service.refresh()
            refreshProjectCombo()
            rebuildAll()
            showRemovalNotification(report)
        }
    }

    private fun showRemovalNotification(report: WorktreeRemovalReport) {
        val summary = report.summaryLine()
        if (!report.hasErrors) {
            NotificationGroupManager.getInstance()
                .getNotificationGroup("My Air")
                .createNotification("Worktrees Manager", summary, NotificationType.INFORMATION)
                .notify(project)
            return
        }
        val details = buildString {
            appendLine(summary)
            if (report.failedWorktrees.isNotEmpty()) {
                appendLine()
                appendLine("Worktrees not removed:")
                for (o in report.failedWorktrees) {
                    appendLine("• ${o.item.name} (${o.item.branch ?: "detached"}): ${o.worktreeError}")
                }
            }
            if (report.failedBranches.isNotEmpty()) {
                appendLine()
                appendLine("Branches kept:")
                for (o in report.failedBranches) {
                    appendLine("• ${o.item.branch}: ${o.branchError}")
                }
            }
        }.trim()
        Messages.showWarningDialog(project, details, "Worktree Removal Report")
    }

    // --- Haiku Diff Assessment ---

    private fun runSingleAssess(item: WorktreeItem) {
        if (!item.isDirty || item.isPrunable) return
        if (!assessingPaths.add(item.path)) return
        assessmentErrors.remove(item.path)
        rebuildAll()

        bgExecutor.execute {
            val result = runCatching { assessWorktreeDiff(item) }
            invokeOnEdt {
                assessingPaths.remove(item.path)
                if (disposed) return@invokeOnEdt
                result.fold(
                    onSuccess = { assessments[item.path] = it },
                    onFailure = { assessmentErrors[item.path] = it.message ?: it.toString() },
                )
                rebuildAll()
            }
        }
    }

    private fun runBatchAssessDirty() {
        val targets = itemsByPath.values.filter {
            it.isDirty && !it.isPrunable && !assessments.containsKey(it.path) && it.path !in assessingPaths
        }
        if (targets.isEmpty()) return
        batchAssessCancel.set(true)
        val cancel = AtomicBoolean(false)
        batchAssessCancel = cancel
        targets.forEach {
            assessingPaths.add(it.path)
            assessmentErrors.remove(it.path)
        }
        rebuildAll()

        bgExecutor.execute {
            for (item in targets) {
                if (cancel.get() || disposed) {
                    assessingPaths.remove(item.path)
                    continue
                }
                val result = runCatching { assessWorktreeDiff(item) }
                invokeOnEdt {
                    assessingPaths.remove(item.path)
                    if (disposed) return@invokeOnEdt
                    result.fold(
                        onSuccess = { assessments[item.path] = it },
                        onFailure = { assessmentErrors[item.path] = it.message ?: it.toString() },
                    )
                    rebuildAll()
                }
            }
        }
    }

    private fun invokeOnEdt(block: () -> Unit) {
        ApplicationManager.getApplication().invokeLater(block, ModalityState.any())
    }

    private data class ProjectOption(val root: Path?, val label: String)

    private inline fun <reified T> enumRenderer(crossinline label: (T) -> String) =
        object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?,
                value: Any?,
                index: Int,
                isSelected: Boolean,
                cellHasFocus: Boolean,
            ): Component {
                val c = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
                if (value is T) text = label(value)
                return c
            }
        }

    private fun wrappedText(text: String, color: java.awt.Color): JComponent = JTextArea(text).apply {
        isEditable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        foreground = color
        font = JBUI.Fonts.smallFont()
        border = JBUI.Borders.emptyTop(3)
        alignmentX = Component.LEFT_ALIGNMENT
    }
}

/** Re-reads live session directories across all configured profiles right before destructive removal. Off EDT. */
private fun readFreshLiveDirsOffEdt(): List<Path> =
    runCatching { ProfileStore.getInstance().all() }.getOrDefault(emptyList()).flatMap { profile ->
        val sessionsDir = profile.dir.resolve("sessions")
        if (!sessionsDir.isDirectory()) emptyList()
        else runCatching { LiveSessionRegistry(sessionsDir).read().values.map { it.cwd } }.getOrDefault(emptyList())
    }
