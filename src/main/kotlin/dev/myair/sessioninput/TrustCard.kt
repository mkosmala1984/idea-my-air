package dev.myair.sessioninput

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import dev.myair.prompt.Rounded
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.nio.file.Path
import javax.swing.JPanel

/** What the user is asked before the first start of claude in [folder], by which trust is recorded; [dir] is the session's directory. */
fun trustQuestion(folder: Path, dir: Path): String =
    "Do you trust the files in $folder?" + if (folder == dir) "" else " The session works in $dir, which belongs to it."

const val TRUST_MEANING = "Claude will read, change and run files here. What the folder's own settings define, such as hooks and " +
    "MCP servers, runs on your computer without asking. Trust it only if you know where these files come from. Nothing has been started yet."

/**
 * Stands in the place of the message field while a session waits for the user to trust its folder. No key answers it: a
 * message being typed when it appears must not.
 */
class TrustCard(folder: Path, dir: Path, trust: () -> Unit, openInTerminal: () -> Unit) : JPanel(ColumnLayout()) {
    init {
        border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()), JBUI.Borders.empty(10, 0, 12, 0))
        add(Rounded(ASK, JBUI.scale(14), squareTop = false, ASK_LINE).apply {
            layout = BorderLayout(0, JBUI.scale(8))
            border = JBUI.Borders.empty(10, 14)
            add(wrapped(trustQuestion(folder, dir), SessionLooks::boldFont), BorderLayout.NORTH)
            add(wrapped(TRUST_MEANING), BorderLayout.CENTER)
            add(clear(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
                add(button("Trust and Start", tooltip = "My Air remembers it for this folder") { trust() })
                add(button("Open in Terminal", tooltip = "Claude asks there itself") { openInTerminal() })
            }, BorderLayout.SOUTH)
        })
    }

    /** As [SessionInput.refreshLooks]. */
    fun refreshLooks() = refreshFonts(this)
}
