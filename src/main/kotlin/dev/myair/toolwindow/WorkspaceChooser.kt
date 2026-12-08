package dev.myair.toolwindow

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.myair.actions.Git
import dev.myair.editor.projectIcon
import dev.myair.service.gitWorktrees
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Rectangle
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Path
import java.time.Instant
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.Scrollable
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import kotlin.io.path.exists

/**
 * Discovers the Git worktrees of an IntelliJ IDEA workspace at [workspace], off the EDT:
 * the main checkout first (`isMain = true`), followed by linked worktrees newest first.
 * Returns an empty list for a non-Git directory so its sessions show directly under the workspace.
 */
fun discoverWorkspaceWorktrees(workspace: Path): List<WorkspaceWorktree> {
    val head = Git.head(workspace) ?: return emptyList()
    val mainRoot = runCatching { Git.mainCheckout(head.root) }.getOrElse { head.root }
    val main = WorkspaceWorktree(
        workspace = workspace,
        path = mainRoot,
        branch = Git.headBranch(mainRoot),
        isMain = true,
        created = Instant.EPOCH,
        gone = !mainRoot.exists(),
    )
    val linked = gitWorktrees(mainRoot)
        .sortedByDescending { it.created }
        .map { wt ->
            WorkspaceWorktree(
                workspace = workspace,
                path = wt.path,
                branch = Git.headBranch(wt.path),
                isMain = false,
                created = wt.created,
                gone = !wt.path.exists(),
            )
        }
    return listOf(main) + linked
}

/**
 * Modal chooser allowing the user to pick which IntelliJ IDEA projects appear under **Browse workspaces**.
 * Open IDEA projects are listed first, followed by recent projects; live search filters by name or path.
 */
class WorkspaceChooserDialog(
    project: Project,
    private val choices: List<WorkspaceChoice>,
    initialSelected: Set<Path>,
) : DialogWrapper(project, true) {
    private val checkedKeys = initialSelected.mapTo(HashSet()) { workspacePathKey(it) }
    private val search = SearchTextField(false)
    private val listPanel = object : JPanel(), Scrollable {
        init {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            border = JBUI.Borders.empty(4)
        }
        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
        override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int) = JBUI.scale(24)
        override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int) = visibleRect.height
        override fun getScrollableTracksViewportWidth() = true
        override fun getScrollableTracksViewportHeight() = false
    }
    private val countLabel = JBLabel()

    init {
        title = "Choose Workspaces"
        setOKButtonText("Save")
        init()
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = rebuildRows()
        })
        rebuildRows()
    }

    /** The normalized paths selected by the user. */
    fun selectedWorkspaces(): Set<Path> =
        choices.filter { workspacePathKey(it.path) in checkedKeys }.mapTo(LinkedHashSet()) { it.path }

    override fun getPreferredFocusedComponent(): JComponent = search.textEditor

    override fun createCenterPanel(): JComponent {
        val quick = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(10), 0)).apply {
            isOpaque = false
            add(ActionLink("Open projects") {
                checkedKeys.clear()
                choices.filter { it.open }.forEach { checkedKeys.add(workspacePathKey(it.path)) }
                rebuildRows()
            })
            add(ActionLink("All") {
                choices.forEach { checkedKeys.add(workspacePathKey(it.path)) }
                rebuildRows()
            })
            add(ActionLink("None") {
                checkedKeys.clear()
                rebuildRows()
            })
        }
        val topBar = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
            isOpaque = false
            border = JBUI.Borders.emptyBottom(8)
            add(search, BorderLayout.NORTH)
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(quick, BorderLayout.WEST)
                add(countLabel.apply { foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND }, BorderLayout.EAST)
            }, BorderLayout.SOUTH)
        }
        val scroll = ScrollPaneFactory.createScrollPane(
            listPanel,
            ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
            ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
        ).apply {
            preferredSize = Dimension(JBUI.scale(480), JBUI.scale(360))
            border = JBUI.Borders.customLine(JBColor.border())
        }
        return JPanel(BorderLayout()).apply {
            add(topBar, BorderLayout.NORTH)
            add(scroll, BorderLayout.CENTER)
        }
    }

    private fun rebuildRows() {
        listPanel.removeAll()
        val query = search.text.trim().lowercase()
        val filtered = if (query.isEmpty()) choices else choices.filter {
            it.name.lowercase().contains(query) || it.path.toString().lowercase().contains(query)
        }
        if (filtered.isEmpty()) {
            listPanel.add(JBLabel(if (choices.isEmpty()) "No IntelliJ IDEA projects found." else "No matching workspaces.").apply {
                foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
                border = JBUI.Borders.empty(12)
                alignmentX = Component.LEFT_ALIGNMENT
            })
        } else {
            for (choice in filtered) {
                listPanel.add(workspaceRow(choice))
            }
        }
        countLabel.text = "${checkedKeys.size} of ${choices.size} selected"
        listPanel.revalidate()
        listPanel.repaint()
    }

    private fun workspaceRow(choice: WorkspaceChoice): JComponent {
        val key = workspacePathKey(choice.path)
        val check = JBCheckBox("", key in checkedKeys).apply {
            isOpaque = false
            addActionListener {
                if (isSelected) checkedKeys.add(key) else checkedKeys.remove(key)
                countLabel.text = "${checkedKeys.size} of ${choices.size} selected"
            }
        }
        val iconLabel = JBLabel(projectIcon(choice.path, choice.name, 16))
        val nameLabel = JBLabel(choice.name).apply {
            font = if (choice.open) JBFont.label().asBold() else JBFont.label()
        }
        val openBadge = if (choice.open) JBLabel("open").apply {
            font = JBUI.Fonts.smallFont()
            foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
        } else null
        val pathLabel = JBLabel(choice.path.toString()).apply {
            font = JBUI.Fonts.smallFont()
            foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
        }
        val titleRow = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(iconLabel)
            add(nameLabel)
            if (openBadge != null) add(openBadge)
        }
        val textCol = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(titleRow.apply { alignmentX = Component.LEFT_ALIGNMENT })
            add(pathLabel.apply {
                border = JBUI.Borders.emptyLeft(22)
                alignmentX = Component.LEFT_ALIGNMENT
            })
        }
        val row = object : JPanel(BorderLayout(JBUI.scale(6), 0)) {
            override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
        }.apply {
            isOpaque = false
            border = JBUI.Borders.empty(5, 6)
            alignmentX = Component.LEFT_ALIGNMENT
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            add(check, BorderLayout.WEST)
            add(textCol, BorderLayout.CENTER)
        }
        val toggleRow = object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e)) return
                check.isSelected = !check.isSelected
                if (check.isSelected) checkedKeys.add(key) else checkedKeys.remove(key)
                countLabel.text = "${checkedKeys.size} of ${choices.size} selected"
            }
        }
        listOf(row, textCol, titleRow, iconLabel, nameLabel, pathLabel, openBadge).filterNotNull().forEach {
            it.addMouseListener(toggleRow)
        }
        return row
    }
}
