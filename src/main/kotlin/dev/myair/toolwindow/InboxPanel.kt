package dev.myair.toolwindow

import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.JBColor
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.GraphicsUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import dev.myair.editor.CLAUDE_ORANGE
import dev.myair.editor.UNREAD_BLUE
import dev.myair.editor.projectColor
import dev.myair.planview.sessionIcon
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Arc2D
import java.awt.geom.Ellipse2D
import java.awt.geom.Line2D
import java.awt.geom.RoundRectangle2D
import java.time.Instant
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.ScrollPaneConstants
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeExpansionListener

private val INBOX_SURFACE = JBColor.namedColor("Editor.background", JBColor(0xFFFFFF, 0x2B2D30))
private val INBOX_SUBTLE_BG = JBColor(0xF0F2F6, 0x25272B)
private val INBOX_HOVER_BG = JBColor(0xEBEEF5, 0x32353B)
private val INBOX_BORDER = JBColor(0xE2E5EC, 0x393B40)
private val INBOX_AMBER_BORDER = JBColor(0xF2D28B, 0x6E5629)
private val INBOX_AMBER_TEXT = JBColor(0x7A4E00, 0xF2C76E)
private val INBOX_AMBER_BUTTON = JBColor(0xD9820B, 0xD9962B)
private val INBOX_TOAST_BG = JBColor(0x1F232B, 0xECEEF2)
private val INBOX_TOAST_FG = JBColor(0xF7F8FA, 0x1A1D24)
private val INBOX_BAR_TRACK = JBColor(0xE2E5EC, 0x45474D)
private val INBOX_ACTIVE_BAR = JBColor(0x3574F0, 0x4B85F5)
private val INBOX_ORANGE_TEXT = JBColor(0xC96240, 0xE58A6A)
private val INBOX_ORANGE_TINT = JBColor(Color(0xD9, 0x77, 0x57, 28), Color(0xE0, 0x82, 0x62, 42))
private val INBOX_BLUE_HALO = JBColor(Color(0x35, 0x74, 0xF0, 32), Color(0x54, 0x8A, 0xF7, 46))
private val INBOX_OPEN_GREEN = JBColor(0x2E8B57, 0x57B87A)
private val INBOX_GREEN_HALO = JBColor(Color(0x2E, 0x8B, 0x57, 30), Color(0x57, 0xB8, 0x7A, 42))

/** One frame of [INBOX_WORKING_ICON]: a smooth 270° orange arc rotating on a subtle circular track. */
private class WorkingRingFrame(private val step: Int) : Icon {
    override fun getIconWidth() = JBUIScale.scale(16)
    override fun getIconHeight() = JBUIScale.scale(16)
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            GraphicsUtil.setupAAPainting(g2)
            val cx = x + iconWidth / 2.0
            val cy = y + iconHeight / 2.0
            val r = JBUIScale.scale(5.5f).toDouble()
            g2.stroke = BasicStroke(JBUIScale.scale(1.9f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g2.color = INBOX_BAR_TRACK
            g2.draw(Ellipse2D.Double(cx - r, cy - r, 2 * r, 2 * r))
            g2.color = CLAUDE_ORANGE
            g2.draw(Arc2D.Double(cx - r, cy - r, 2 * r, 2 * r, 90.0 - step * 30.0, -255.0, Arc2D.OPEN))
        } finally {
            g2.dispose()
        }
    }
}

private val INBOX_WORKING_ICON: Icon = AnimatedIcon(80, *Array(12) { WorkingRingFrame(it) })

/** Semantic filled dot with a soft translucent halo (used for Unread and Live Open in Tabs). */
private class HaloDotIcon(
    private val dotColor: Color,
    private val haloColor: Color,
    private val dotRadiusPx: Float,
    private val haloRadiusPx: Float = 6.2f,
) : Icon {
    override fun getIconWidth() = JBUIScale.scale(16)
    override fun getIconHeight() = JBUIScale.scale(16)
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            GraphicsUtil.setupAAPainting(g2)
            val cx = x + iconWidth / 2.0
            val cy = y + iconHeight / 2.0
            val hr = JBUIScale.scale(haloRadiusPx).toDouble()
            g2.color = haloColor
            g2.fill(Ellipse2D.Double(cx - hr, cy - hr, 2 * hr, 2 * hr))
            val dr = JBUIScale.scale(dotRadiusPx).toDouble()
            g2.color = dotColor
            g2.fill(Ellipse2D.Double(cx - dr, cy - dr, 2 * dr, 2 * dr))
        } finally {
            g2.dispose()
        }
    }
}

/** Hollow circle for an open IDE tab whose Claude process is not currently running. */
private class OpenOfflineIcon : Icon {
    override fun getIconWidth() = JBUIScale.scale(16)
    override fun getIconHeight() = JBUIScale.scale(16)
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            GraphicsUtil.setupAAPainting(g2)
            val cx = x + iconWidth / 2.0
            val cy = y + iconHeight / 2.0
            val r = JBUIScale.scale(3.6f).toDouble()
            g2.color = INBOX_OPEN_GREEN
            g2.stroke = BasicStroke(JBUIScale.scale(1.6f))
            g2.draw(Ellipse2D.Double(cx - r, cy - r, 2 * r, 2 * r))
        } finally {
            g2.dispose()
        }
    }
}

/** Compact 12px browser/editor tab glyph for the OPEN IN TABS section header. */
private class SectionTabIcon(private val color: Color) : Icon {
    override fun getIconWidth() = JBUIScale.scale(12)
    override fun getIconHeight() = JBUIScale.scale(12)
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            GraphicsUtil.setupAAPainting(g2)
            g2.translate(x, y)
            g2.scale(iconWidth / 12.0, iconHeight / 12.0)
            g2.color = color
            g2.stroke = BasicStroke(1.25f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g2.draw(RoundRectangle2D.Double(1.0, 2.0, 10.0, 8.0, 2.0, 2.0))
            g2.draw(Line2D.Double(1.0, 4.8, 11.0, 4.8))
            g2.draw(Line2D.Double(5.6, 2.0, 5.6, 4.8))
        } finally {
            g2.dispose()
        }
    }
}

/** Compact 8px filled dot for the IN MOTION section header. */
private class SectionDotIcon(private val color: Color) : Icon {
    override fun getIconWidth() = JBUIScale.scale(8)
    override fun getIconHeight() = JBUIScale.scale(8)
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            GraphicsUtil.setupAAPainting(g2)
            val r = JBUIScale.scale(3f).toDouble()
            val cx = x + iconWidth / 2.0
            val cy = y + iconHeight / 2.0
            g2.color = color
            g2.fill(Ellipse2D.Double(cx - r, cy - r, 2 * r, 2 * r))
        } finally {
            g2.dispose()
        }
    }
}

private val INBOX_UNREAD_ICON: Icon = HaloDotIcon(UNREAD_BLUE, INBOX_BLUE_HALO, dotRadiusPx = 3.8f)
private val INBOX_OPEN_LIVE_ICON: Icon = HaloDotIcon(INBOX_OPEN_GREEN, INBOX_GREEN_HALO, dotRadiusPx = 3.3f, haloRadiusPx = 5.8f)
private val INBOX_OPEN_OFFLINE_ICON: Icon = OpenOfflineIcon()
private val INBOX_MOTION_HEADER_DOT: Icon = SectionDotIcon(CLAUDE_ORANGE)
private val INBOX_TAB_HEADER_ICON: Icon = SectionTabIcon(INBOX_OPEN_GREEN)

/**
 * Zero-Shift Inbox view of the Claude Sessions tool window:
 * 1. **Needs you** (amber focus cards with `Settle` + `Jump in`; hidden when empty)
 * 2. **In motion** (unread and working sessions with semantic ring/dot icons and live progress bar)
 * 3. **Open in tabs** (idle sessions currently open in IDE tabs, marked with a green live dot and subtle pin mark when also pinned)
 * 4. **Pinned** (explicitly pinned sessions not currently open in a tab; always high-contrast titles)
 * 5. **Browse folders** (collapsible embedded folder tree with full drag-and-drop and context menu)
 * 6. **Browse workspaces** (collapsible embedded IDEA projects -> worktrees -> sessions tree with `Choose...`)
 *
 * Keeps row identity stable under a hovering pointer ([resolveInboxOrder]) and offers an inline 6-second Undo toast
 * whenever a session is settled from the inbox.
 */
class InboxPanel(
    parentDisposable: Disposable,
    private val liveOf: (ClaudeSession) -> LiveSession?,
    private val isPinned: (ClaudeSession) -> Boolean,
    private val isSettled: (ClaudeSession) -> Boolean,
    private val isUnread: (ClaudeSession) -> Boolean,
    private val branchOf: (ClaudeSession) -> String?,
    private val density: () -> Density,
    private val singleClick: () -> Boolean,
    private val activeId: () -> String?,
    private val onOpenSession: (ClaudeSession) -> Unit,
    private val onTogglePin: (ClaudeSession) -> Unit,
    private val onSettle: (ClaudeSession) -> Unit,
    private val onUndoSettle: (SettledUndo) -> Unit,
    private val onSessionPopup: (ClaudeSession, Component, Int, Int) -> Unit,
    private val onChooseWorkspaces: () -> Unit,
    val foldersTree: DropLineTree,
    val workspacesTree: DropLineTree,
) : JPanel(BorderLayout()) {
    private var foldersExpanded = PropertiesComponent.getInstance().getBoolean(FOLDERS_EXPANDED, false)
    private var workspacesExpanded = PropertiesComponent.getInstance().getBoolean(WORKSPACES_EXPANDED, true)

    private var frozenSections: InboxSections? = null
    private var freshSections: InboxSections = InboxSections()
    private var lastOrder: InboxOrder = InboxOrder(InboxSections(), null, 0)
    private var hovering = false
    private var currentUndo: SettledUndo? = null

    private var foldersTotalCount = 0
    private var foldersUrgency: Urgency? = null
    private var foldersError: String? = null

    private var workspacesSessionCount = 0
    private var workspacesUrgency: Urgency? = null
    private var visibleWorkspaceCount = 0
    private var totalWorkspaceCount = 0
    private var workspacesLoaded = false

    private var baseFont: Font = JBFont.label()

    private val freezeBanner = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        isVisible = false
        background = NEEDS_INPUT_TINT
        border = JBUI.Borders.compound(
            JBUI.Borders.customLineBottom(INBOX_AMBER_BORDER),
            JBUI.Borders.empty(6, 12),
        )
    }
    private val freezeLabel = JBLabel().apply { foreground = INBOX_AMBER_TEXT }

    private val undoBanner = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        isVisible = false
        isOpaque = false
        border = JBUI.Borders.empty(6, 10, 8, 10)
    }
    private val undoText = JBLabel()

    private val sectionsArea = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
        isVisible = false
    }
    private val sectionsDivider = sectionDivider().apply { isVisible = false }

    private val foldersHeader = JPanel(BorderLayout())
    private val foldersContainer = JPanel(BorderLayout()).apply { isOpaque = false }
    private val workspacesHeader = JPanel(BorderLayout())
    private val workspacesContainer = JPanel(BorderLayout()).apply { isOpaque = false }

    private val body = object : JPanel(), Scrollable {
        init {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            border = JBUI.Borders.empty(10, 10, 14, 10)
        }
        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
        override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int) = JBUI.scale(24)
        override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int) = visibleRect.height
        override fun getScrollableTracksViewportWidth() = true
        override fun getScrollableTracksViewportHeight() = false
    }

    private val scrollPane = ScrollPaneFactory.createScrollPane(
        body,
        ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
        ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
    ).apply {
        border = JBUI.Borders.empty()
        viewportBorder = JBUI.Borders.empty()
        isOpaque = false
        viewport.isOpaque = false
    }

    private val undoTimer = Timer(6_000) { dismissUndo() }.apply { isRepeats = false }

    /** Coalesces exit checks so moving between child cards never drops the hover freeze prematurely. */
    private val hoverExitTimer = Timer(120) {
        if (sectionsArea.mousePosition == null && hovering) {
            hovering = false
            releaseFreeze()
        }
    }.apply { isRepeats = false }

    init {
        isOpaque = false
        setupFreezeBanner()
        setupUndoBanner()
        setupEmbeddedTree(foldersTree)
        setupEmbeddedTree(workspacesTree)

        val hoverTracker = object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) = onPointerInside()
            override fun mouseMoved(e: MouseEvent) = onPointerInside()
            override fun mouseExited(e: MouseEvent) = hoverExitTimer.restart()
        }
        sectionsArea.addMouseListener(hoverTracker)
        sectionsArea.addMouseMotionListener(hoverTracker)

        body.add(sectionsArea)
        body.add(sectionsDivider)
        body.add(foldersHeader)
        body.add(foldersContainer)
        body.add(sectionDivider())
        body.add(workspacesHeader)
        body.add(workspacesContainer)
        body.add(Box.createVerticalGlue())

        add(freezeBanner, BorderLayout.NORTH)
        add(scrollPane, BorderLayout.CENTER)
        add(undoBanner, BorderLayout.SOUTH)

        Disposer.register(parentDisposable) {
            undoTimer.stop()
            hoverExitTimer.stop()
        }
    }

    private fun setupFreezeBanner() {
        val updateLink = ActionLink("Update") { releaseFreeze() }.apply {
            foreground = INBOX_AMBER_TEXT
        }
        freezeBanner.add(freezeLabel, BorderLayout.CENTER)
        freezeBanner.add(updateLink, BorderLayout.EAST)
    }

    private fun setupUndoBanner() {
        val toastCard = object : JPanel(BorderLayout(JBUI.scale(8), 0)) {
            init {
                isOpaque = false
                border = JBUI.Borders.empty(8, 12)
            }
            override fun paintComponent(g: Graphics) {
                val g2 = g.create() as Graphics2D
                try {
                    GraphicsUtil.setupAAPainting(g2)
                    val arc = JBUI.scale(8)
                    g2.color = INBOX_TOAST_BG
                    g2.fillRoundRect(0, 0, width, height, arc, arc)
                } finally {
                    g2.dispose()
                }
            }
        }
        undoText.foreground = INBOX_TOAST_FG
        val undoBtn = pillButton("Undo", INBOX_ACTIVE_BAR, Color.WHITE) {
            val record = currentUndo ?: return@pillButton
            dismissUndo()
            onUndoSettle(record)
        }
        val closeBtn = JBLabel("×").apply {
            foreground = INBOX_TOAST_FG
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            border = JBUI.Borders.empty(0, 4)
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) = dismissUndo()
            })
        }
        val right = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(undoBtn)
            add(closeBtn)
        }
        toastCard.add(undoText, BorderLayout.CENTER)
        toastCard.add(right, BorderLayout.EAST)
        undoBanner.add(toastCard, BorderLayout.CENTER)
    }

    private fun setupEmbeddedTree(tree: DropLineTree) {
        tree.isRootVisible = false
        tree.toggleClickCount = 0
        tree.border = JBUI.Borders.empty(2, 0, 4, 0)
        tree.addTreeExpansionListener(object : TreeExpansionListener {
            override fun treeExpanded(event: TreeExpansionEvent) = syncEmbeddedTreeHeights()
            override fun treeCollapsed(event: TreeExpansionEvent) = syncEmbeddedTreeHeights()
        })
    }

    private fun onPointerInside() {
        hoverExitTimer.stop()
        if (!hovering) {
            hovering = true
            if (frozenSections == null) frozenSections = lastOrder.shown
        }
    }

    private fun releaseFreeze() {
        frozenSections = null
        val order = resolveInboxOrder(null, freshSections, hovering = false)
        lastOrder = order
        updateFreezeBanner()
        rebuildSections()
    }

    fun showUndo(record: SettledUndo) {
        currentUndo = record
        undoText.text = "Settled \"${record.title}\""
        undoBanner.isVisible = true
        undoTimer.restart()
        revalidate()
        repaint()
    }

    private fun dismissUndo() {
        undoTimer.stop()
        currentUndo = null
        undoBanner.isVisible = false
        revalidate()
        repaint()
    }

    fun applyFont(font: Font) {
        baseFont = font
        foldersTree.font = font
        workspacesTree.font = font
        val d = density()
        val base = JBFont.label()
        val rowHeight = JBUI.scale(d.rowHeight) + foldersTree.getFontMetrics(font).height - foldersTree.getFontMetrics(base).height
        foldersTree.rowHeight = rowHeight
        workspacesTree.rowHeight = rowHeight
        rebuildSections()
        rebuildFoldersSection()
        rebuildWorkspacesSection()
    }

    /** Updates the inbox priority sections, honoring hover freeze when the pointer rests inside [sectionsArea]. */
    fun updateInbox(fresh: InboxSections) {
        freshSections = fresh
        val stillHovering = hovering && sectionsArea.mousePosition != null
        hovering = stillHovering
        val order = resolveInboxOrder(frozenSections, fresh, stillHovering)
        lastOrder = order
        if (stillHovering) {
            frozenSections = order.shown
        } else {
            frozenSections = null
        }
        updateFreezeBanner()
        rebuildSections()
    }

    /** Updates the Browse folders header & embedded tree visibility. */
    fun updateFoldersMeta(totalSessions: Int, urgency: Urgency?, error: String?, forceExpand: Boolean) {
        foldersTotalCount = totalSessions
        foldersUrgency = urgency
        foldersError = error
        if (forceExpand) {
            foldersContainer.isVisible = true
        }
        rebuildFoldersSection(forceExpand)
    }

    /** Updates the Browse workspaces header & embedded tree visibility. */
    fun updateWorkspacesMeta(
        sessionCount: Int,
        urgency: Urgency?,
        visibleCount: Int,
        totalCount: Int,
        loaded: Boolean,
        forceExpand: Boolean,
    ) {
        workspacesSessionCount = sessionCount
        workspacesUrgency = urgency
        visibleWorkspaceCount = visibleCount
        totalWorkspaceCount = totalCount
        workspacesLoaded = loaded
        rebuildWorkspacesSection(forceExpand)
    }

    fun repaintAll() {
        rebuildSections()
        foldersTree.repaint()
        workspacesTree.repaint()
    }

    private fun updateFreezeBanner() {
        val pending = lastOrder.pending
        freezeBanner.isVisible = pending != null
        if (pending != null) {
            freezeLabel.text = when {
                lastOrder.pendingNeedsYou == 1 -> "↑ 1 session needs you · order paused on hover"
                lastOrder.pendingNeedsYou > 1 -> "↑ ${lastOrder.pendingNeedsYou} sessions need you · order paused on hover"
                else -> "Session order updated · paused on hover"
            }
        }
    }

    private fun rebuildSections() {
        sectionsArea.removeAll()
        val shown = lastOrder.shown
        val compact = density() == Density.COMPACT
        val sectionGap = JBUI.scale(if (compact) 12 else 16)
        val itemGap = JBUI.scale(if (compact) 5 else 7)

        // 1. NEEDS YOU
        if (shown.needsYou.isNotEmpty()) {
            sectionsArea.add(sectionHeader("NEEDS YOU", shown.needsYou.size, INBOX_AMBER_TEXT))
            sectionsArea.add(Box.createVerticalStrut(JBUI.scale(6)))
            shown.needsYou.forEachIndexed { idx, session ->
                if (idx > 0) sectionsArea.add(Box.createVerticalStrut(itemGap))
                sectionsArea.add(needsYouCard(session))
            }
        }

        // 2. IN MOTION
        if (shown.inMotion.isNotEmpty()) {
            if (sectionsArea.componentCount > 0) sectionsArea.add(Box.createVerticalStrut(sectionGap))
            sectionsArea.add(
                sectionHeader(
                    label = "IN MOTION",
                    count = shown.inMotion.size,
                    fg = INBOX_ORANGE_TEXT,
                    leadingIcon = INBOX_MOTION_HEADER_DOT,
                    countBg = INBOX_ORANGE_TINT,
                    countFg = INBOX_ORANGE_TEXT,
                ),
            )
            sectionsArea.add(Box.createVerticalStrut(JBUI.scale(6)))
            shown.inMotion.forEachIndexed { idx, session ->
                if (idx > 0) sectionsArea.add(Box.createVerticalStrut(itemGap))
                sectionsArea.add(inMotionCard(session))
            }
        }

        // 3. OPEN IN TABS
        if (shown.openInTabs.isNotEmpty()) {
            if (sectionsArea.componentCount > 0) sectionsArea.add(subtleSectionRule(compact))
            sectionsArea.add(
                sectionHeader(
                    label = "OPEN IN TABS",
                    count = shown.openInTabs.size,
                    fg = INBOX_OPEN_GREEN,
                    leadingIcon = INBOX_TAB_HEADER_ICON,
                ),
            )
            sectionsArea.add(Box.createVerticalStrut(JBUI.scale(4)))
            shown.openInTabs.forEachIndexed { idx, session ->
                if (idx > 0) sectionsArea.add(Box.createVerticalStrut(JBUI.scale(2)))
                sectionsArea.add(openTabRow(session))
            }
        }

        // 4. PINNED
        if (shown.pinned.isNotEmpty()) {
            if (sectionsArea.componentCount > 0) sectionsArea.add(subtleSectionRule(compact))
            sectionsArea.add(
                sectionHeader(
                    label = "PINNED",
                    count = shown.pinned.size,
                    fg = JBUI.CurrentTheme.ContextHelp.FOREGROUND,
                    leadingIcon = AllIcons.General.Pin_tab,
                ),
            )
            sectionsArea.add(Box.createVerticalStrut(JBUI.scale(4)))
            shown.pinned.forEachIndexed { idx, session ->
                if (idx > 0) sectionsArea.add(Box.createVerticalStrut(JBUI.scale(2)))
                sectionsArea.add(pinnedRow(session))
            }
        }

        val hasSections = sectionsArea.componentCount > 0
        sectionsArea.isVisible = hasSections
        sectionsDivider.isVisible = hasSections

        sectionsArea.revalidate()
        sectionsArea.repaint()
        body.revalidate()
        body.repaint()
    }

    private fun sectionHeader(
        label: String,
        count: Int,
        fg: Color,
        leadingIcon: Icon? = null,
        countBg: Color? = null,
        countFg: Color = JBUI.CurrentTheme.ContextHelp.FOREGROUND,
    ): JComponent = JPanel(BorderLayout()).apply {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
        border = JBUI.Borders.empty(0, 4)
        val title = JBLabel(label, leadingIcon, SwingConstants.LEFT).apply {
            font = baseFont.deriveFont(Font.BOLD, (baseFont.size2D - JBUIScale.scale(1.5f)).coerceAtLeast(11f))
            foreground = fg
            iconTextGap = JBUI.scale(6)
        }
        val num: JComponent = if (countBg != null) {
            object : JBLabel(count.toString()) {
                init {
                    font = baseFont.deriveFont(Font.BOLD, (baseFont.size2D - JBUIScale.scale(1.5f)).coerceAtLeast(10.5f))
                    foreground = countFg
                    border = JBUI.Borders.empty(1, 7)
                }
                override fun paintComponent(g: Graphics) {
                    val g2 = g.create() as Graphics2D
                    try {
                        GraphicsUtil.setupAAPainting(g2)
                        val arc = height
                        g2.color = countBg
                        g2.fillRoundRect(0, 0, width, height, arc, arc)
                    } finally {
                        g2.dispose()
                    }
                    super.paintComponent(g)
                }
            }
        } else {
            JBLabel(count.toString()).apply {
                font = baseFont.deriveFont(Font.PLAIN, (baseFont.size2D - JBUIScale.scale(1f)).coerceAtLeast(11f))
                foreground = countFg
            }
        }
        add(title, BorderLayout.WEST)
        add(num, BorderLayout.EAST)
        maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    private fun subtleSectionRule(compact: Boolean): JComponent = JPanel(BorderLayout()).apply {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
        val top = if (compact) 8 else 11
        val bottom = if (compact) 6 else 8
        border = JBUI.Borders.empty(top, 4, bottom, 4)
        add(object : JComponent() {
            init { preferredSize = Dimension(0, 1) }
            override fun paintComponent(g: Graphics) {
                g.color = INBOX_BORDER
                g.fillRect(0, 0, width, 1)
            }
        }, BorderLayout.CENTER)
        maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    private fun needsYouCard(session: ClaudeSession): JComponent {
        val live = liveOf(session)
        val active = session.id == activeId()
        val reason = live?.waitingFor ?: "Needs input"
        val card = RoundedCard(NEEDS_INPUT_TINT, INBOX_AMBER_BORDER, active, arcPx = 10).apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(10, 12)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        }

        val topRow = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            add(JBLabel(density().grow(sessionIcon(session.id, live?.status, isUnread(session)))).apply {
                verticalAlignment = SwingConstants.TOP
            }, BorderLayout.WEST)
            add(JBLabel(session.title).apply {
                font = baseFont.deriveFont(Font.BOLD)
                foreground = UIUtil.getLabelForeground()
            }, BorderLayout.CENTER)
            add(JBLabel(shortAge(session.lastMessage, Instant.now())).apply {
                font = baseFont.deriveFont(Font.PLAIN, (baseFont.size2D - JBUIScale.scale(0.5f)).coerceAtLeast(11f))
                foreground = INBOX_AMBER_TEXT
            }, BorderLayout.EAST)
        }

        val reasonRow = JBLabel(reason).apply {
            font = baseFont.deriveFont(Font.PLAIN, (baseFont.size2D - JBUIScale.scale(0.5f)).coerceAtLeast(12f))
            foreground = INBOX_AMBER_TEXT
            border = JBUI.Borders.empty(4, JBUI.scale(density().iconSize + 8), 6, 0)
            alignmentX = Component.LEFT_ALIGNMENT
        }

        val projLabel = JBLabel(projectName(session.project)).apply {
            font = baseFont.deriveFont(Font.PLAIN, (baseFont.size2D - JBUIScale.scale(1f)).coerceAtLeast(11f))
            foreground = projectColor(session.project) { repaint() } ?: JBUI.CurrentTheme.ContextHelp.FOREGROUND
        }
        val settleBtn = ghostButton("Settle", INBOX_AMBER_TEXT) { settleWithUndo(session) }
        val jumpBtn = pillButton("Jump in →", INBOX_AMBER_BUTTON, Color.WHITE) { onOpenSession(session) }
        val actionRow = JPanel(BorderLayout()).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            border = JBUI.Borders.emptyLeft(JBUI.scale(density().iconSize + 8))
            add(projLabel, BorderLayout.WEST)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
                isOpaque = false
                add(settleBtn)
                add(jumpBtn)
            }, BorderLayout.EAST)
        }

        card.add(topRow)
        card.add(reasonRow)
        card.add(actionRow)
        card.maximumSize = Dimension(Int.MAX_VALUE, card.preferredSize.height)
        wireSessionMouse(card, session)
        return card
    }

    private fun inMotionCard(session: ClaudeSession): JComponent {
        val live = liveOf(session)
        val unread = isUnread(session)
        val active = session.id == activeId()
        val brief = session.brief?.takeIf { it.tasks.isNotEmpty() }
        val progress = brief?.takeIf { live?.status == SessionStatus.WORKING }?.let { it.done.toDouble() / it.tasks.size }

        val card = RoundedCard(
            fill = INBOX_SURFACE,
            outline = if (active) INBOX_ACTIVE_BAR else INBOX_BORDER,
            activeBar = active,
            arcPx = 8,
            hoverFill = INBOX_HOVER_BG,
        ).apply {
            layout = BorderLayout(JBUI.scale(8), 0)
            border = JBUI.Borders.empty(if (density() == Density.COMPACT) 8 else 10, 10)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        }

        val motionIcon = if (unread) INBOX_UNREAD_ICON else INBOX_WORKING_ICON
        val iconLabel = JBLabel(density().grow(motionIcon)).apply {
            verticalAlignment = SwingConstants.TOP
            putClientProperty(AnimatedIcon.ANIMATION_IN_RENDERER_ALLOWED, true)
        }

        val titleLabel = JBLabel(session.title).apply {
            font = if (unread) baseFont.deriveFont(Font.BOLD) else baseFont
            foreground = UIUtil.getLabelForeground()
        }

        val ageLabel = JBLabel(shortAge(session.lastMessage, Instant.now())).apply {
            font = baseFont.deriveFont(Font.PLAIN, (baseFont.size2D - JBUIScale.scale(1f)).coerceAtLeast(11f))
            foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
        }
        val hoverActions = hoverActionButtons(session)
        val rightStack = JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply {
            isOpaque = false
            add(ageLabel)
            add(hoverActions)
        }

        val firstLine = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(titleLabel, BorderLayout.CENTER)
            add(rightStack, BorderLayout.EAST)
        }

        val meta = secondLinePanel(session, progress)
        val centerCol = JPanel(BorderLayout(0, JBUI.scale(3))).apply {
            isOpaque = false
            add(firstLine, BorderLayout.NORTH)
            add(meta, BorderLayout.SOUTH)
        }

        card.add(iconLabel, BorderLayout.WEST)
        card.add(centerCol, BorderLayout.CENTER)
        card.maximumSize = Dimension(Int.MAX_VALUE, card.preferredSize.height)
        wireSessionMouse(card, session, onHover = { over ->
            card.hovered = over
            ageLabel.isVisible = !over
            hoverActions.isVisible = over
            card.repaint()
        })
        return card
    }

    private fun openTabRow(session: ClaudeSession): JComponent {
        val live = liveOf(session)
        val rowIcon = if (live != null) INBOX_OPEN_LIVE_ICON else INBOX_OPEN_OFFLINE_ICON
        return quietSessionRow(session, rowIcon, showPinBadge = isPinned(session))
    }

    private fun pinnedRow(session: ClaudeSession): JComponent =
        quietSessionRow(session, icon = null, showPinBadge = false)

    private fun quietSessionRow(session: ClaudeSession, icon: Icon?, showPinBadge: Boolean): JComponent {
        val settled = isSettled(session)
        val active = session.id == activeId()
        val row = RoundedCard(
            fill = null,
            outline = null,
            activeBar = active,
            arcPx = 8,
            hoverFill = INBOX_HOVER_BG,
        ).apply {
            layout = BorderLayout(JBUI.scale(8), 0)
            border = JBUI.Borders.empty(if (density() == Density.COMPACT) 6 else 8, 10)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        }

        // Always keep titles high-contrast regardless of live/offline status; only settled sessions become muted italic.
        val titleLabel = JBLabel(session.title).apply {
            font = if (settled) baseFont.deriveFont(Font.ITALIC) else baseFont
            foreground = if (settled) JBUI.CurrentTheme.ContextHelp.FOREGROUND else UIUtil.getLabelForeground()
        }

        val ageLabel = JBLabel(shortAge(session.lastMessage, Instant.now())).apply {
            font = baseFont.deriveFont(Font.PLAIN, (baseFont.size2D - JBUIScale.scale(1f)).coerceAtLeast(11f))
            foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
        }
        val ageCluster = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
            isOpaque = false
            if (showPinBadge) {
                add(JBLabel(AllIcons.General.Pin_tab).apply { toolTipText = "Pinned session" })
            }
            add(ageLabel)
        }
        val hoverActions = hoverActionButtons(session)
        val rightStack = JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply {
            isOpaque = false
            add(ageCluster)
            add(hoverActions)
        }

        val firstLine = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(titleLabel, BorderLayout.CENTER)
            add(rightStack, BorderLayout.EAST)
        }

        val centerCol = JPanel(BorderLayout(0, JBUI.scale(2))).apply {
            isOpaque = false
            add(firstLine, BorderLayout.NORTH)
            add(secondLinePanel(session, progress = null), BorderLayout.SOUTH)
        }

        if (icon != null) {
            val iconLabel = JBLabel(density().grow(icon)).apply {
                verticalAlignment = SwingConstants.TOP
            }
            row.add(iconLabel, BorderLayout.WEST)
        }
        row.add(centerCol, BorderLayout.CENTER)
        row.maximumSize = Dimension(Int.MAX_VALUE, row.preferredSize.height)
        wireSessionMouse(row, session, onHover = { over ->
            row.hovered = over
            ageCluster.isVisible = !over
            hoverActions.isVisible = over
            row.repaint()
        })
        return row
    }

    private fun secondLinePanel(session: ClaudeSession, progress: Double?): JComponent {
        val smallFont = baseFont.deriveFont(Font.PLAIN, (baseFont.size2D - JBUIScale.scale(1f)).coerceAtLeast(11f))
        val proj = JBLabel(projectName(session.project)).apply {
            font = smallFont
            foreground = projectColor(session.project) { repaint() } ?: JBUI.CurrentTheme.ContextHelp.FOREGROUND
        }
        val details = listOfNotNull(branchOf(session), briefCount(session.brief))
        val rest = details.takeIf { it.isNotEmpty() }?.let {
            JBLabel(" · " + it.joinToString(" · ")).apply {
                font = smallFont
                foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
            }
        }
        val leftParts = buildList<JComponent> {
            add(proj)
            if (rest != null) add(rest)
        }
        val panel = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            add(ShrinkingLine(leftParts), BorderLayout.CENTER)
        }
        if (progress != null) {
            panel.add(object : JComponent() {
                init {
                    preferredSize = Dimension(JBUI.scale(44), JBUI.scale(10))
                }
                override fun paintComponent(g: Graphics) {
                    val g2 = g.create() as Graphics2D
                    try {
                        GraphicsUtil.setupAAPainting(g2)
                        val h = JBUI.scale(4)
                        val y = (height - h) / 2
                        g2.color = INBOX_BAR_TRACK
                        g2.fillRoundRect(0, y, width, h, h, h)
                        g2.color = CLAUDE_ORANGE
                        g2.fillRoundRect(0, y, (width * progress).toInt().coerceIn(0, width), h, h, h)
                    } finally {
                        g2.dispose()
                    }
                }
            }, BorderLayout.EAST)
        }
        return panel
    }

    private fun hoverActionButtons(session: ClaudeSession): JComponent {
        val pinBtn = iconActionButton(AllIcons.General.Pin_tab, isPinned(session), "Pin / unpin session") {
            onTogglePin(session)
        }
        val settleBtn = iconActionButton(AllIcons.Actions.Checked, isSettled(session), "Settle session") {
            settleWithUndo(session)
        }
        return JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(2), 0)).apply {
            isOpaque = false
            isVisible = false
            add(settleBtn)
            add(pinBtn)
        }
    }

    private fun iconActionButton(icon: javax.swing.Icon, active: Boolean, tooltip: String, onClick: () -> Unit): JComponent {
        val label = object : JBLabel(icon) {
            var hovered = false
            init {
                toolTipText = tooltip
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                border = JBUI.Borders.empty(2, 4)
            }
            override fun paintComponent(g: Graphics) {
                val fill = when {
                    hovered -> JBUI.CurrentTheme.ActionButton.hoverBackground()
                    active -> JBUI.CurrentTheme.ActionButton.pressedBackground()
                    else -> null
                }
                if (fill != null) {
                    val g2 = g.create() as Graphics2D
                    try {
                        GraphicsUtil.setupAAPainting(g2)
                        val arc = JBUI.scale(6)
                        g2.color = fill
                        g2.fillRoundRect(0, 0, width, height, arc, arc)
                    } finally {
                        g2.dispose()
                    }
                }
                super.paintComponent(g)
            }
        }
        label.addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                label.hovered = true
                label.repaint()
                onPointerInside()
            }
            override fun mouseExited(e: MouseEvent) {
                label.hovered = false
                label.repaint()
                hoverExitTimer.restart()
            }
            override fun mouseClicked(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e)) return
                e.consume()
                onClick()
            }
        })
        return label
    }

    private fun settleWithUndo(session: ClaudeSession) {
        val wasPinned = isPinned(session)
        val alreadySettled = isSettled(session)
        onSettle(session)
        if (!alreadySettled) {
            showUndo(SettledUndo(session.id, session.title, wasPinned))
        }
    }

    private fun wireSessionMouse(component: JComponent, session: ClaudeSession, onHover: ((Boolean) -> Unit)? = null) {
        val listener = object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                onPointerInside()
                onHover?.invoke(true)
            }
            override fun mouseExited(e: MouseEvent) {
                if (component.mousePosition == null) onHover?.invoke(false)
                hoverExitTimer.restart()
            }
            override fun mousePressed(e: MouseEvent) = maybePopup(e)
            override fun mouseReleased(e: MouseEvent) = maybePopup(e)
            override fun mouseClicked(e: MouseEvent) {
                if (e.isPopupTrigger || !SwingUtilities.isLeftMouseButton(e) || e.modifiersEx != 0) return
                if (singleClick() && e.clickCount == 1) onOpenSession(session)
                else if (!singleClick() && e.clickCount == 2) onOpenSession(session)
            }
            private fun maybePopup(e: MouseEvent) {
                if (e.isPopupTrigger) onSessionPopup(session, e.component, e.x, e.y)
            }
        }
        fun attach(c: Component) {
            c.addMouseListener(listener)
            if (c is java.awt.Container) c.components.forEach(::attach)
        }
        attach(component)
    }

    private fun rebuildFoldersSection(forceExpand: Boolean = false) {
        val expanded = forceExpand || foldersExpanded
        foldersHeader.removeAll()
        foldersHeader.isOpaque = false
        foldersHeader.alignmentX = Component.LEFT_ALIGNMENT
        foldersHeader.add(collapsibleHeader(
            title = "Browse folders",
            expanded = expanded,
            countText = foldersTotalCount.toString(),
            urgency = foldersUrgency,
            extraRight = null,
            onToggle = {
                foldersExpanded = !foldersExpanded
                PropertiesComponent.getInstance().setValue(FOLDERS_EXPANDED, foldersExpanded, false)
                rebuildFoldersSection()
            },
        ), BorderLayout.CENTER)
        foldersHeader.maximumSize = Dimension(Int.MAX_VALUE, foldersHeader.preferredSize.height)

        foldersContainer.removeAll()
        foldersContainer.alignmentX = Component.LEFT_ALIGNMENT
        if (expanded) {
            if (foldersError != null) {
                foldersContainer.add(JBLabel("Cannot read folders: $foldersError").apply {
                    foreground = UIUtil.getErrorForeground()
                    border = JBUI.Borders.empty(6, 8)
                }, BorderLayout.CENTER)
            } else {
                foldersContainer.add(foldersTree, BorderLayout.CENTER)
            }
        }
        foldersContainer.isVisible = expanded
        syncEmbeddedTreeHeights()
    }

    private fun rebuildWorkspacesSection(forceExpand: Boolean = false) {
        val expanded = forceExpand || workspacesExpanded
        workspacesHeader.removeAll()
        workspacesHeader.isOpaque = false
        workspacesHeader.alignmentX = Component.LEFT_ALIGNMENT

        val chooseLink = ActionLink("Choose...") { onChooseWorkspaces() }.apply {
            font = baseFont.deriveFont(Font.PLAIN, (baseFont.size2D - JBUIScale.scale(1f)).coerceAtLeast(11f))
        }
        val countText = if (workspacesLoaded) workspacesSessionCount.toString() else "…"
        workspacesHeader.add(collapsibleHeader(
            title = "Browse workspaces",
            expanded = expanded,
            countText = countText,
            urgency = workspacesUrgency,
            extraRight = chooseLink,
            onToggle = {
                workspacesExpanded = !workspacesExpanded
                PropertiesComponent.getInstance().setValue(WORKSPACES_EXPANDED, workspacesExpanded, true)
                rebuildWorkspacesSection()
            },
        ), BorderLayout.CENTER)
        workspacesHeader.maximumSize = Dimension(Int.MAX_VALUE, workspacesHeader.preferredSize.height)

        workspacesContainer.removeAll()
        workspacesContainer.alignmentX = Component.LEFT_ALIGNMENT
        if (expanded) {
            when {
                !workspacesLoaded -> {
                    workspacesContainer.add(JBLabel("Reading IntelliJ workspaces…").apply {
                        foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
                        border = JBUI.Borders.empty(6, 12)
                    }, BorderLayout.CENTER)
                }
                visibleWorkspaceCount == 0 -> {
                    val empty = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), JBUI.scale(4))).apply {
                        isOpaque = false
                        border = JBUI.Borders.empty(4, 8)
                        add(JBLabel("No workspaces selected ($totalWorkspaceCount available).").apply {
                            foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
                            font = baseFont.deriveFont(Font.PLAIN, (baseFont.size2D - JBUIScale.scale(0.5f)).coerceAtLeast(11f))
                        })
                        add(ActionLink("Choose workspaces...") { onChooseWorkspaces() })
                    }
                    workspacesContainer.add(empty, BorderLayout.CENTER)
                }
                else -> {
                    workspacesContainer.add(workspacesTree, BorderLayout.CENTER)
                }
            }
        }
        workspacesContainer.isVisible = expanded
        syncEmbeddedTreeHeights()
    }

    private fun collapsibleHeader(
        title: String,
        expanded: Boolean,
        countText: String,
        urgency: Urgency?,
        extraRight: JComponent?,
        onToggle: () -> Unit,
    ): JComponent {
        val row = RoundedCard(fill = null, outline = null, activeBar = false, arcPx = 6, hoverFill = INBOX_HOVER_BG).apply {
            layout = BorderLayout(JBUI.scale(6), 0)
            border = JBUI.Borders.empty(6, 6)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        }
        val chevron = if (expanded) AllIcons.General.ArrowDown else AllIcons.General.ArrowRight
        val left = JBLabel(title, chevron, SwingConstants.LEFT).apply {
            font = baseFont.deriveFont(Font.BOLD, (baseFont.size2D - JBUIScale.scale(0.5f)).coerceAtLeast(12f))
            foreground = UIUtil.getLabelForeground()
            iconTextGap = JBUI.scale(6)
        }
        val countPill = object : JBLabel(countText) {
            init {
                font = baseFont.deriveFont(Font.PLAIN, (baseFont.size2D - JBUIScale.scale(1f)).coerceAtLeast(11f))
                foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
                border = JBUI.Borders.empty(1, 6)
            }
            override fun paintComponent(g: Graphics) {
                val g2 = g.create() as Graphics2D
                try {
                    GraphicsUtil.setupAAPainting(g2)
                    val arc = JBUI.scale(8)
                    g2.color = INBOX_SUBTLE_BG
                    g2.fillRoundRect(0, 0, width, height, arc, arc)
                } finally {
                    g2.dispose()
                }
                super.paintComponent(g)
            }
        }
        val right = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            if (extraRight != null) add(extraRight)
            urgency?.dot?.let { add(JBLabel(it)) }
            add(countPill)
        }
        row.add(left, BorderLayout.WEST)
        row.add(right, BorderLayout.EAST)
        val click = object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) { row.hovered = true; row.repaint() }
            override fun mouseExited(e: MouseEvent) { if (row.mousePosition == null) { row.hovered = false; row.repaint() } }
            override fun mouseClicked(e: MouseEvent) {
                if (SwingUtilities.isLeftMouseButton(e)) onToggle()
            }
        }
        row.addMouseListener(click)
        left.addMouseListener(click)
        return row
    }

    fun syncEmbeddedTreeHeights() {
        SwingUtilities.invokeLater {
            fun fit(tree: JTree, container: JPanel) {
                if (!container.isVisible) return
                val h = if (tree.rowCount == 0) JBUI.scale(28) else tree.preferredSize.height
                container.preferredSize = Dimension(0, h)
                container.maximumSize = Dimension(Int.MAX_VALUE, h)
            }
            fit(foldersTree, foldersContainer)
            fit(workspacesTree, workspacesContainer)
            body.revalidate()
            body.repaint()
        }
    }

    private fun sectionDivider(): JComponent = JPanel(BorderLayout()).apply {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
        border = JBUI.Borders.empty(12, 2, 6, 2)
        add(object : JComponent() {
            init { preferredSize = Dimension(0, 1) }
            override fun paintComponent(g: Graphics) {
                g.color = INBOX_BORDER
                g.fillRect(0, 0, width, 1)
            }
        }, BorderLayout.CENTER)
        maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    private fun pillButton(text: String, bg: Color, fg: Color, onClick: () -> Unit): JComponent = object : JBLabel(text) {
        var hovered = false
        init {
            font = baseFont.deriveFont(Font.BOLD, (baseFont.size2D - JBUIScale.scale(1f)).coerceAtLeast(11f))
            foreground = fg
            border = JBUI.Borders.empty(4, 9)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) { hovered = true; repaint(); onPointerInside() }
                override fun mouseExited(e: MouseEvent) { hovered = false; repaint(); hoverExitTimer.restart() }
                override fun mouseClicked(e: MouseEvent) {
                    if (!SwingUtilities.isLeftMouseButton(e)) return
                    e.consume()
                    onClick()
                }
            })
        }
        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                GraphicsUtil.setupAAPainting(g2)
                val arc = JBUI.scale(6)
                g2.color = if (hovered) bg.darker() else bg
                g2.fillRoundRect(0, 0, width, height, arc, arc)
            } finally {
                g2.dispose()
            }
            super.paintComponent(g)
        }
    }

    private fun ghostButton(text: String, fg: Color, onClick: () -> Unit): JComponent = object : JBLabel(text) {
        var hovered = false
        init {
            font = baseFont.deriveFont(Font.PLAIN, (baseFont.size2D - JBUIScale.scale(1f)).coerceAtLeast(11f))
            foreground = fg
            border = JBUI.Borders.empty(4, 7)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) { hovered = true; repaint(); onPointerInside() }
                override fun mouseExited(e: MouseEvent) { hovered = false; repaint(); hoverExitTimer.restart() }
                override fun mouseClicked(e: MouseEvent) {
                    if (!SwingUtilities.isLeftMouseButton(e)) return
                    e.consume()
                    onClick()
                }
            })
        }
        override fun paintComponent(g: Graphics) {
            if (hovered) {
                val g2 = g.create() as Graphics2D
                try {
                    GraphicsUtil.setupAAPainting(g2)
                    val arc = JBUI.scale(6)
                    g2.color = JBUI.CurrentTheme.ActionButton.hoverBackground()
                    g2.fillRoundRect(0, 0, width, height, arc, arc)
                } finally {
                    g2.dispose()
                }
            }
            super.paintComponent(g)
        }
    }

    private class RoundedCard(
        private val fill: Color?,
        private val outline: Color?,
        private val activeBar: Boolean,
        private val arcPx: Int,
        private val hoverFill: Color? = null,
    ) : JPanel() {
        var hovered = false

        init {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }

        override fun getMinimumSize() = Dimension(0, super.getMinimumSize().height)

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                GraphicsUtil.setupAAPainting(g2)
                val arc = JBUI.scale(arcPx)
                val bg = if (hovered && hoverFill != null) hoverFill else fill
                if (bg != null) {
                    g2.color = bg
                    g2.fillRoundRect(0, 0, width, height, arc, arc)
                }
                if (outline != null) {
                    g2.color = outline
                    g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
                }
                if (activeBar) {
                    val barW = JBUI.scale(3)
                    g2.color = INBOX_ACTIVE_BAR
                    g2.fillRoundRect(0, JBUI.scale(4), barW, height - JBUI.scale(8), barW, barW)
                }
            } finally {
                g2.dispose()
            }
        }
    }

    companion object {
        private const val FOLDERS_EXPANDED = "dev.myair.inbox.foldersExpanded"
        private const val WORKSPACES_EXPANDED = "dev.myair.inbox.workspacesExpanded"
    }
}
