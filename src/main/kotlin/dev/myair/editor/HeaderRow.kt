package dev.myair.editor

import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.MessageType
import com.intellij.openapi.ui.popup.Balloon
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.GraphicsUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities

/** The last [parts] names of [path] after an ellipsis; the whole of a path that has no more than those. */
fun shortPath(path: Path, parts: Int): String {
    require(parts > 0) { "no parts to show of $path" }
    if (path.nameCount <= parts) return path.toString()
    return "…" + File.separator + path.subpath(path.nameCount - parts, path.nameCount)
}

/** A text of the header and the lines of its tooltip. */
data class HeaderPart(val text: String, val tooltip: List<String>)

/** What the header says of the branch; [name] is what a click copies, null on a detached HEAD, which has no branch. */
data class HeaderBranch(val part: HeaderPart, val name: String?)

/** The branch as [tree] has it, before the first reading [listed], the one the last refresh found; null when there is none to name. */
fun headerBranch(listed: String?, tree: WorkTree?): HeaderBranch? {
    val name = if (tree == null) listed else tree.head?.branch
    val linked = tree?.linkedTo?.let { "In a linked worktree of $it" }
    if (name != null) return HeaderBranch(HeaderPart(name, listOfNotNull("Branch: $name", linked, cleanLine(tree), "Click to copy the name")), name)
    val commit = tree?.detachedAt ?: return null
    return HeaderBranch(HeaderPart("detached at $commit", listOfNotNull("No branch is checked out: HEAD is detached at $commit", linked, cleanLine(tree))), null)
}

private const val UNTRACKED = "Untracked files are not counted"

/** A clean tree shows no lines, so the branch's tooltip says it. */
private fun cleanLine(tree: WorkTree?) = "No uncommitted changes. $UNTRACKED.".takeIf { tree?.lines?.files == 0 }

/** The uncommitted lines [added] and [removed], both null when they could not be read, which shows as "?". */
data class HeaderLines(val added: String?, val removed: String?, val tooltip: List<String>)

/** Null when nothing is uncommitted, nothing can be, or it is not read yet. */
fun headerLines(tree: WorkTree?): HeaderLines? {
    if (tree == null) return null
    if (tree.problem != null) return HeaderLines(null, null, listOf("Cannot read the uncommitted changes:") + tree.problem.lines())
    val lines = tree.lines?.takeIf { it.files > 0 } ?: return null
    val files = if (lines.files == 1) "1 file" else "${lines.files} files"
    return HeaderLines(
        "+${lines.added}", "−${lines.removed}",
        listOf("Uncommitted changes against HEAD: $files, ${lines.added} lines added, ${lines.removed} removed", UNTRACKED),
    )
}

/** The tooltip of the directory [dir] of a session of [project]. */
fun directoryTooltip(dir: Path, project: Path, tree: WorkTree?): List<String> = listOfNotNull(
    "Works in: $dir",
    "Project: $project".takeIf { dir != project },
    tree?.linkedTo?.let { "Linked worktree of $it" },
    if (tree?.exists == false) "This folder is gone" else "Click to open the folder",
)

/** What each part of the header's line takes, the gap before it included; 0 for a part there is nothing of. */
data class HeaderWidths(val title: Int, val branch: Int, val lines: Int, val worktree: Int, val path: Int, val shorterPath: Int, val profile: Int)

enum class PathFit { FULL, SHORTER, NONE }

/** What of [HeaderWidths] shows: the widths of the title and the branch, which are cut with an ellipsis, and which other parts. */
data class HeaderFit(val title: Int, val branch: Int, val lines: Boolean, val worktree: Boolean, val path: PathFit, val profile: Boolean)

/**
 * Fits [parts] into [available]. The path gets shorter first, then the title is cut down to [minTitle]; then go the path,
 * the profile, the worktree mark and the changed lines, and only then is the branch
 * cut. With less than [minBranch] left for it beside the title, the title goes too.
 */
fun fitHeader(available: Int, parts: HeaderWidths, minTitle: Int, minBranch: Int): HeaderFit {
    val title = minOf(parts.title, minTitle)
    fun fit(path: PathFit, profile: Boolean, worktree: Boolean, lines: Boolean, titleAtLeast: Int): HeaderFit? {
        val pathWidth = when (path) {
            PathFit.FULL -> parts.path
            PathFit.SHORTER -> parts.shorterPath
            PathFit.NONE -> 0
        }
        val left = available - parts.branch - pathWidth -
            (if (profile) parts.profile else 0) - (if (worktree) parts.worktree else 0) - (if (lines) parts.lines else 0)
        return if (left < titleAtLeast) null else HeaderFit(minOf(parts.title, left), parts.branch, lines, worktree, path, profile)
    }
    return fit(PathFit.FULL, profile = true, worktree = true, lines = true, titleAtLeast = parts.title)
        ?: fit(PathFit.SHORTER, profile = true, worktree = true, lines = true, titleAtLeast = title)
        ?: fit(PathFit.NONE, profile = true, worktree = true, lines = true, titleAtLeast = title)
        ?: fit(PathFit.NONE, profile = false, worktree = true, lines = true, titleAtLeast = title)
        ?: fit(PathFit.NONE, profile = false, worktree = false, lines = true, titleAtLeast = title)
        ?: fit(PathFit.NONE, profile = false, worktree = false, lines = false, titleAtLeast = title)
        ?: (available - title).let { beside ->
            val fits = beside >= minOf(parts.branch, minBranch)
            HeaderFit(if (fits) title else 0, minOf(parts.branch, if (fits) beside else available), lines = false, worktree = false, PathFit.NONE, profile = false)
        }
}

/** What [SessionHeader] says beside its badges and buttons: the title, the branch, the uncommitted lines, the worktree mark, the directory, then the profile. */
internal class HeaderRow(private val copy: (String) -> Unit, private val openFolder: (Path) -> Unit) : JPanel(null) {
    private val title = label()
    private val branch = label().apply { icon = AllIcons.Vcs.Branch }
    private val lines = SimpleColoredComponent().apply {
        isOpaque = false
        ipad = JBUI.emptyInsets()
    }
    private val worktree = WorktreePill()
    private val path = label()
    private val profile = label()

    /** The two texts [path] has, the shorter for a narrow tab. */
    private var paths = "" to ""

    init {
        isOpaque = false
        listOf(title, branch, lines, worktree, path, profile).forEach(::add)
    }

    fun show(text: HeaderText, tree: WorkTree?, projectColor: Color) {
        title.font = JBFont.label().biggerOn(1f).asBold()
        title.text = text.title
        title.toolTipText = html(listOf(text.title))

        val on = headerBranch(text.branch, tree)
        branch.text = on?.part?.text.orEmpty()
        branch.toolTipText = on?.part?.tooltip?.let(::html)
        branch.onClick(on?.name?.let { name -> { copied(name) } })

        val changed = headerLines(tree)
        lines.clear()
        if (changed != null) {
            if (changed.added == null || changed.removed == null) lines.append("?", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            else {
                lines.append(changed.added, SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, ADDED))
                lines.append(" ${changed.removed}", SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, REMOVED))
            }
        }
        lines.toolTipText = changed?.tooltip?.let(::html)

        worktree.text = if (tree?.linkedTo != null) "worktree" else ""
        worktree.toolTipText = tree?.linkedTo?.let { html(listOf("Linked git worktree of $it")) }

        paths = shortPath(text.dir, 2) to shortPath(text.dir, 1)
        path.text = paths.first
        path.foreground = projectColor
        path.toolTipText = html(directoryTooltip(text.dir, text.project, tree))
        path.onClick(if (tree?.exists == false) null else { { openFolder(text.dir) } })

        profile.text = text.profile.orEmpty()
        profile.foreground = SimpleTextAttributes.GRAYED_ATTRIBUTES.fgColor
        revalidate()
        repaint()
    }

    private fun copied(name: String) {
        copy(name)
        if (!branch.isShowing) return
        JBPopupFactory.getInstance().createHtmlTextBalloonBuilder("Branch name copied", MessageType.INFO, null)
            .setFadeoutTime(1_500).createBalloon()
            .show(RelativePoint(branch, Point(branch.width / 2, branch.height)), Balloon.Position.below)
    }

    private fun widths(): HeaderWidths {
        fun width(part: JComponent) = if (says(part)) part.preferredSize.width + JBUI.scale(GAP) else 0
        // Measured apart from the label: a text set during a layout asks for another layout.
        fun pathWidth(text: String) = path.getFontMetrics(path.font).stringWidth(text) + 1 + JBUI.scale(GAP)
        return HeaderWidths(
            title.preferredSize.width, width(branch), width(lines), width(worktree), pathWidth(paths.first), pathWidth(paths.second), width(profile),
        )
    }

    private fun says(part: JComponent) = when (part) {
        is JBLabel -> part.text.isNotEmpty()
        is SimpleColoredComponent -> part.fragmentCount > 0
        else -> error("not a part of the header: $part")
    }

    override fun doLayout() {
        val parts = widths()
        val fit = fitHeader(width, parts, JBUI.scale(MIN_TITLE), JBUI.scale(MIN_BRANCH))
        path.text = if (fit.path == PathFit.FULL) paths.first else paths.second
        val gap = JBUI.scale(GAP)
        // In the middle of the height, which the badges and buttons beside it give.
        val line = above() + (height - rowHeight()) / 2
        fun place(part: JComponent, x: Int, width: Int) =
            if (width <= 0) part.setBounds(x, 0, 0, 0) else part.setBounds(x, line - baseline(part), width, part.preferredSize.height)
        place(title, 0, if (says(title)) fit.title else 0)
        var x = fit.title
        // The gap before a part belongs to its width.
        fun next(part: JComponent, width: Int) {
            place(part, x + gap, width - gap)
            x += width
        }
        next(branch, fit.branch)
        next(lines, if (fit.lines) parts.lines else 0)
        next(worktree, if (fit.worktree) parts.worktree else 0)
        next(path, when (fit.path) {
            PathFit.FULL -> parts.path
            PathFit.SHORTER -> parts.shorterPath
            PathFit.NONE -> 0
        })
        next(profile, if (fit.profile) parts.profile else 0)
    }

    /** The height above the line all parts stand on. */
    private fun above() = saying().maxOf(::baseline)

    private fun rowHeight() = above() + saying().maxOf { it.preferredSize.height - baseline(it) }

    private fun saying() = listOf(title, branch, lines, worktree, path, profile).filter(::says)

    private fun baseline(part: JComponent): Int {
        val size = part.preferredSize
        return part.getBaseline(size.width, size.height).also { check(it >= 0) { "no baseline of $part" } }
    }

    override fun getPreferredSize(): Dimension {
        val parts = widths()
        // Before anything is shown.
        if (saying().isEmpty()) return Dimension()
        return Dimension(
            parts.title + parts.branch + parts.lines + parts.worktree + parts.path + parts.profile,
            rowHeight(),
        )
    }

    override fun getMinimumSize() = Dimension(0, preferredSize.height)

    private companion object {
        const val GAP = 12
        /** Little, as the tab says the title too. */
        const val MIN_TITLE = 80
        const val MIN_BRANCH = 100
        val ADDED = JBColor(0x2E8B57, 0x57B87A)
        val REMOVED = JBColor(0xC75450, 0xDB5C5C)

        /** A label showing its text as it is: a title may start with `<html>`. */
        fun label() = JBLabel().apply { putClientProperty("html.disable", true) }
    }
}

/** Runs [action] on a click, with the hand over the label; none with null. */
private fun JBLabel.onClick(action: (() -> Unit)?) {
    mouseListeners.filterIsInstance<Click>().forEach(::removeMouseListener)
    cursor = if (action == null) null else Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
    if (action != null) addMouseListener(Click(action))
}

private class Click(private val action: () -> Unit) : MouseAdapter() {
    override fun mouseClicked(e: MouseEvent) {
        if (SwingUtilities.isLeftMouseButton(e)) action()
    }
}

private class WorktreePill : JBLabel("", SwingConstants.CENTER) {
    init {
        font = JBUI.Fonts.smallFont()
        border = JBUI.Borders.empty(1, 6)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            GraphicsUtil.setupAAPainting(g2)
            g2.color = FILL
            g2.fillRoundRect(0, 0, width, height, JBUI.scale(8), JBUI.scale(8))
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }

    private companion object {
        val FILL = JBColor(0xDFE1E5, 0x43454A)
    }
}
