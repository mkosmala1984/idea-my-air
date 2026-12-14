package dev.myair.actions

import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.JBColor
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.myair.claude.LiveSessionRegistry
import dev.myair.editor.SessionTerminals
import dev.myair.planview.sessionFileOf
import dev.myair.service.ClaudeSessionsService
import dev.myair.store.ProfileStore
import dev.myair.toolwindow.shortAge
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Rectangle
import java.nio.file.Path
import java.time.Instant
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.Scrollable
import kotlin.io.path.isDirectory

/** Tools menu action: scans repositories across open projects and bound folders, then opens [WorktreeCleanupDialog]. */
class CleanUpWorktreesAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project?.basePath != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        showWorktreeCleanup(project, collectAllCandidateDirsOnEdt())
    }
}

/** Collects candidate repository directories across open projects, bound folders, and listed sessions. EDT. */
fun collectAllCandidateDirsOnEdt(): Set<Path> {
    val service = ClaudeSessionsService.getInstance()
    val sessionDirs = service.listed.flatMap { listOf(it.project, it.workDir) }
    val folderDirs = service.folders.all().mapNotNull { it.startDir?.let(Path::of) }.toList()
    val projectDirs = ProjectManager.getInstance().openProjects.mapNotNull { it.basePath?.let(Path::of) }
    return (projectDirs + folderDirs + sessionDirs).mapTo(LinkedHashSet()) { it.toAbsolutePath().normalize() }
}

/** Collects active worktree references (running sessions, open tabs, detached terminals) on the EDT. */
fun collectActiveWorktreeRefsOnEdt(): List<ActiveWorktreeRef> {
    val service = ClaudeSessionsService.getInstance()
    val terminals = SessionTerminals.getInstance()
    val live = service.live
    val refs = ArrayList<ActiveWorktreeRef>()

    for (session in service.listed) {
        if (session.id in live) {
            refs += ActiveWorktreeRef(session.cwd, "Running session: ${session.title}")
            if (session.workDir != session.cwd) {
                refs += ActiveWorktreeRef(session.workDir, "Running session: ${session.title}")
            }
        }
    }
    for ((_, entry) in live) {
        refs += ActiveWorktreeRef(entry.cwd, "Running claude session (pid ${entry.pid})")
    }
    for (p in ProjectManager.getInstance().openProjects) {
        if (p.isDisposed) continue
        for (vf in FileEditorManager.getInstance(p).openFiles) {
            val sf = sessionFileOf(vf) ?: continue
            refs += ActiveWorktreeRef(sf.cwd, "Open tab: ${sf.title}")
        }
    }
    for ((_, file) in terminals.detached()) {
        refs += ActiveWorktreeRef(file.cwd, "Detached session: ${file.title}")
    }
    return refs
}

/** Open IntelliJ project directories on the EDT; linked worktrees opened as IDE windows are protected from deletion. */
fun collectOpenProjectDirsOnEdt(): List<Path> =
    ProjectManager.getInstance().openProjects
        .filterNot { it.isDisposed }
        .mapNotNull { it.basePath?.let { p -> Path.of(p).toAbsolutePath().normalize() } }

/** Re-reads live session directories across all configured profiles right before destructive removal. Off EDT. */
private fun readFreshLiveDirsOffEdt(): List<Path> =
    runCatching { ProfileStore.getInstance().all() }.getOrDefault(emptyList()).flatMap { profile ->
        val sessionsDir = profile.dir.resolve("sessions")
        if (!sessionsDir.isDirectory()) emptyList()
        else runCatching { LiveSessionRegistry(sessionsDir).read().values.map { it.cwd } }.getOrDefault(emptyList())
    }

/**
 * Scans [candidateDirs] off the EDT for linked worktrees, opens [WorktreeCleanupDialog] to preview and pick targets,
 * executes the confirmed removals off the EDT with live TOCTOU re-checks, settles associated sessions, and reports results.
 * When [focusWorktree] is given, only that single worktree is pre-selected (if removable) instead of all recommended ones.
 */
fun showWorktreeCleanup(
    project: Project,
    candidateDirs: Collection<Path>,
    focusWorktree: Path? = null,
    onCompleted: (CleanupReport) -> Unit = {},
) {
    val service = ClaudeSessionsService.getInstance()
    val sessions = service.listed
    val settled = service.pins.settled
    val live = service.live
    val activeRefs = collectActiveWorktreeRefsOnEdt()
    val openProjects = collectOpenProjectDirsOnEdt()

    background(project, "Scanning worktrees", {
        val mainRoots = discoverMainRoots(candidateDirs)
        scanWorktreesForCleanup(mainRoots, sessions, settled, live, activeRefs, openProjects)
    }) { scan ->
        if (scan.candidates.isEmpty() && scan.errors.isEmpty()) {
            Messages.showInfoMessage(project, "No linked worktrees found to clean up.", "Clean Up Worktrees")
            return@background
        }
        val dialog = WorktreeCleanupDialog(project, scan, focusWorktree?.toAbsolutePath()?.normalize())
        if (!dialog.showAndGet()) return@background

        val plan = dialog.selectedPlan()
        if (plan.isEmpty()) return@background

        val freshRefs = collectActiveWorktreeRefsOnEdt().map { it.dir }
        val freshOpenProjects = collectOpenProjectDirsOnEdt()

        background(project, "Cleaning up worktrees", {
            val liveNow = readFreshLiveDirsOffEdt()
            val allInUse = freshRefs + liveNow
            executeWorktreeCleanup(
                items = plan,
                inUse = { treePath -> allInUse.any { isPathAtOrUnder(it, treePath) } },
                isOpenProject = { treePath -> freshOpenProjects.any { isPathAtOrUnder(it, treePath) } },
            )
        }) { report ->
            if (report.settledSessionIds.isNotEmpty()) {
                service.updatePins { it.settle(report.settledSessionIds) }
            }
            onCompleted(report)
            if (report.outcomes.any { it.worktreeRemoved }) {
                service.notifyWorktreesChanged()
            }
            service.refresh()
            showCleanupReport(project, report)
        }
    }
}

private fun showCleanupReport(project: Project, report: CleanupReport) {
    val summary = report.summaryLine()
    if (!report.hasErrors) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup("My Air")
            .createNotification("Worktree Cleanup", summary, NotificationType.INFORMATION)
            .notify(project)
        return
    }
    val details = buildString {
        appendLine(summary)
        if (report.failedWorktrees.isNotEmpty()) {
            appendLine()
            appendLine("Worktrees not removed:")
            for (o in report.failedWorktrees) {
                appendLine("• ${o.candidate.name} (${o.candidate.tree.branch ?: "detached"}): ${o.worktreeError}")
            }
        }
        if (report.failedBranches.isNotEmpty()) {
            appendLine()
            appendLine("Branches kept:")
            for (o in report.failedBranches) {
                appendLine("• ${o.candidate.tree.branch}: ${o.branchError}")
            }
        }
    }.trim()
    Messages.showWarningDialog(project, details, "Worktree Cleanup Report")
}

/**
 * Preview and selection dialog for [CleanupScanResult], grouped into Merged & Clean, Empty / Stale, and Blocked.
 */
class WorktreeCleanupDialog(
    private val project: Project,
    private val scan: CleanupScanResult,
    focusWorktree: Path? = null,
) : DialogWrapper(project, true) {
    private val selectedPaths = LinkedHashSet<Path>()
    private val checkBoxes = LinkedHashMap<Path, JBCheckBox>()
    private val deleteBranchesCheck = JBCheckBox("Delete merged local branches (safe delete)", true)
    private val settleSessionsCheck = JBCheckBox("Settle associated sessions", true)
    private val summaryLabel = JBLabel()
    private val now = Instant.now()

    init {
        title = "Clean Up Worktrees"
        for (c in scan.candidates) {
            if (c.isBlocked) continue
            val preselect = if (focusWorktree != null) c.tree.path == focusWorktree else c.recommendedRemove
            if (preselect) selectedPaths.add(c.tree.path)
        }
        init()
        updateControls()
    }

    fun selectedPlan(): List<CleanupPlanItem> {
        val deleteBranch = deleteBranchesCheck.isSelected
        val settle = settleSessionsCheck.isSelected
        return scan.candidates
            .filter { !it.isBlocked && it.tree.path in selectedPaths }
            .map { CleanupPlanItem(it, deleteBranch = deleteBranch && it.canDeleteLocalBranch, settleSessions = settle) }
    }

    override fun createCenterPanel(): JComponent {
        val quickBar = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(10), 0)).apply {
            isOpaque = false
            add(ActionLink("Select safe") {
                selectedPaths.clear()
                scan.candidates.filter { !it.isBlocked && it.recommendedRemove }.forEach { selectedPaths.add(it.tree.path) }
                syncCheckBoxes()
            })
            add(ActionLink("Merged only") {
                selectedPaths.clear()
                scan.mergedClean.forEach { selectedPaths.add(it.tree.path) }
                syncCheckBoxes()
            })
            add(ActionLink("None") {
                selectedPaths.clear()
                syncCheckBoxes()
            })
        }

        val topBar = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.emptyBottom(8)
            add(quickBar, BorderLayout.WEST)
            add(summaryLabel.apply { foreground = UIUtil.getContextHelpForeground() }, BorderLayout.EAST)
        }

        val listPanel = object : JPanel(), Scrollable {
            init {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                isOpaque = false
                border = JBUI.Borders.empty(6, 8)
            }
            override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
            override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int) = JBUI.scale(24)
            override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int) = visibleRect.height
            override fun getScrollableTracksViewportWidth() = true
            override fun getScrollableTracksViewportHeight() = false
        }

        for (err in scan.errors) {
            listPanel.add(JBLabel(err).apply {
                foreground = COLOR_RED
                alignmentX = Component.LEFT_ALIGNMENT
                border = JBUI.Borders.empty(2, 4, 6, 4)
            })
        }

        addGroup(listPanel, "Merged & Clean", scan.mergedClean, COLOR_GREEN)
        addGroup(listPanel, "Empty / Stale", scan.emptyOrStale, UIUtil.getLabelForeground())
        addGroup(listPanel, "Blocked (Protected)", scan.blocked, COLOR_AMBER)
        listPanel.add(Box.createVerticalGlue())

        val scroll = ScrollPaneFactory.createScrollPane(
            listPanel,
            ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
            ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
        ).apply {
            preferredSize = Dimension(JBUI.scale(680), JBUI.scale(420))
            border = JBUI.Borders.customLine(JBColor.border())
        }

        val optionsPanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            border = JBUI.Borders.emptyTop(8)
            val hasDeletableBranches = scan.candidates.any { it.canDeleteLocalBranch }
            val hasUnsettled = scan.candidates.any { !it.isBlocked && it.unsettledSessions.isNotEmpty() }
            deleteBranchesCheck.isEnabled = hasDeletableBranches
            if (!hasDeletableBranches) deleteBranchesCheck.isSelected = false
            settleSessionsCheck.isEnabled = hasUnsettled
            if (!hasUnsettled) settleSessionsCheck.isSelected = false
            deleteBranchesCheck.alignmentX = Component.LEFT_ALIGNMENT
            settleSessionsCheck.alignmentX = Component.LEFT_ALIGNMENT
            deleteBranchesCheck.addActionListener { updateControls() }
            settleSessionsCheck.addActionListener { updateControls() }
            add(deleteBranchesCheck)
            add(settleSessionsCheck)
        }

        return JPanel(BorderLayout()).apply {
            add(topBar, BorderLayout.NORTH)
            add(scroll, BorderLayout.CENTER)
            add(optionsPanel, BorderLayout.SOUTH)
        }
    }

    private fun addGroup(parent: JPanel, title: String, items: List<CleanupCandidate>, accent: java.awt.Color) {
        if (items.isEmpty()) return
        val header = JBLabel("$title (${items.size})").apply {
            font = JBFont.label().asBold()
            foreground = accent
            alignmentX = Component.LEFT_ALIGNMENT
            border = JBUI.Borders.empty(8, 2, 4, 2)
        }
        parent.add(header)
        for (item in items) {
            parent.add(candidateRow(item))
        }
    }

    private fun candidateRow(c: CleanupCandidate): JComponent {
        val check = JBCheckBox("", c.tree.path in selectedPaths).apply {
            isOpaque = false
            isEnabled = !c.isBlocked
            addActionListener {
                if (isSelected) selectedPaths.add(c.tree.path) else selectedPaths.remove(c.tree.path)
                updateControls()
            }
        }
        checkBoxes[c.tree.path] = check

        val titleLine = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            add(JBLabel(AllIcons.Vcs.Branch))
            add(JBLabel(c.name).apply {
                font = JBFont.label().asBold()
                if (c.isBlocked) foreground = UIUtil.getContextHelpForeground()
            })
            val branchText = c.tree.branch ?: "detached"
            add(JBLabel("($branchText)").apply {
                foreground = UIUtil.getContextHelpForeground()
            })
            badgeText(c)?.let { (text, color) ->
                add(JBLabel(text).apply {
                    font = JBUI.Fonts.smallFont().asBold()
                    foreground = color
                })
            }
            c.created?.let { created ->
                add(JBLabel("· ${shortAge(created, now)}").apply {
                    font = JBUI.Fonts.smallFont()
                    foreground = UIUtil.getContextHelpForeground()
                })
            }
        }

        val repoName = (c.mainRoot.fileName ?: c.mainRoot).toString()
        val detailParts = buildList {
            add(repoName)
            add(c.tree.path.toString())
            if (c.unsettledSessions.isNotEmpty()) {
                val n = c.unsettledSessions.size
                add("$n unsettled session${if (n == 1) "" else "s"}")
            }
        }
        val subtitle = JBLabel(detailParts.joinToString(" · ")).apply {
            font = JBUI.Fonts.smallFont()
            foreground = UIUtil.getContextHelpForeground()
            alignmentX = Component.LEFT_ALIGNMENT
            border = JBUI.Borders.emptyLeft(22)
        }

        val center = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(titleLine)
            add(subtitle)
            if (c.blockReasons.isNotEmpty()) {
                val reasonText = c.blockReasons.joinToString(" · ", transform = ::describeBlockReason)
                add(JBLabel(reasonText).apply {
                    font = JBUI.Fonts.smallFont()
                    foreground = COLOR_AMBER
                    alignmentX = Component.LEFT_ALIGNMENT
                    border = JBUI.Borders.empty(2, 22, 0, 0)
                })
            }
        }

        val actions = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            if (c.dirtyPaths.isNotEmpty() && c.tree.path.isDirectory()) {
                add(ActionLink("Show Diff") {
                    background(project, "Reading changes", { Git.state(c.tree.path) }) { state ->
                        if (state != null && !state.uncommitted.isNullOrEmpty()) showUncommittedDiff(project, state, 0)
                        else if (state != null && !state.changes.isNullOrEmpty()) showBaseDiff(project, state, 0)
                        else Messages.showInfoMessage(project, "No changes to show in ${c.tree.path}.", "Show Diff")
                    }
                })
            }
            if (c.tree.path.isDirectory()) {
                add(ActionLink("Terminal") { openInTerminal(project, c.tree.path) })
            }
        }

        return object : JPanel(BorderLayout(JBUI.scale(6), 0)) {
            override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
        }.apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            border = JBUI.Borders.empty(4, 4)
            add(check, BorderLayout.WEST)
            add(center, BorderLayout.CENTER)
            if (actions.componentCount > 0) add(actions, BorderLayout.EAST)
        }
    }

    private fun badgeText(c: CleanupCandidate): Pair<String, java.awt.Color>? = when {
        c.isBlocked -> "[blocked]" to COLOR_AMBER
        c.fate?.merged != null -> {
            val pr = c.fate.merged.pr
            (if (pr != null) "[PR #$pr merged]" else "[merged]") to COLOR_GREEN
        }
        c.isPrunable -> "[missing dir · prune]" to UIUtil.getContextHelpForeground()
        c.commitsAhead == 0 -> "[0 commits ahead]" to COLOR_GREEN
        c.commitsAhead != null && c.commitsAhead > 0 ->
            "[${c.commitsAhead} unmerged commit${if (c.commitsAhead == 1) "" else "s"}]" to COLOR_ORANGE
        c.tree.branch == null -> "[detached]" to UIUtil.getContextHelpForeground()
        else -> null
    }

    private fun syncCheckBoxes() {
        for ((path, cb) in checkBoxes) {
            if (cb.isEnabled) cb.isSelected = path in selectedPaths
        }
        updateControls()
    }

    private fun updateControls() {
        val count = selectedPaths.size
        val branchesToDelete = if (deleteBranchesCheck.isSelected) {
            scan.candidates.count { !it.isBlocked && it.tree.path in selectedPaths && it.canDeleteLocalBranch }
        } else 0
        summaryLabel.text = buildString {
            append("$count selected")
            if (branchesToDelete > 0) append(" · $branchesToDelete branch${if (branchesToDelete == 1) "" else "es"} to delete")
            if (scan.blocked.isNotEmpty()) append(" · ${scan.blocked.size} blocked")
        }
        setOKButtonText(if (count == 0) "Clean Up" else "Clean Up ($count)")
        isOKActionEnabled = count > 0
    }

    private companion object {
        val COLOR_GREEN = JBColor(0x15803D, 0x4ADE80)
        val COLOR_AMBER = JBColor(0xB45309, 0xFBBF24)
        val COLOR_ORANGE = JBColor(0xC2410C, 0xFB923C)
        val COLOR_RED = JBColor(0xB91C1C, 0xF87171)
    }
}
