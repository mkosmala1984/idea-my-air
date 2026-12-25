package dev.myair.sessionpage

import java.awt.Component
import java.awt.KeyboardFocusManager
import javax.swing.JComponent
import javax.swing.SwingUtilities

/** What opens over the thread in the page and takes the keyboard. One takes the place of the other. */
enum class PageOverlay { SEARCH, MESSAGES }

/** Whom the keyboard goes back to when what opened over the thread closes: whoever beside the page had it when the first of them took it. */
class PageFocus<C : Any> {
    private val open = mutableSetOf<PageOverlay>()
    private var from: C? = null

    /** One is asked for while [owner] has the focus, null for the page or nobody of the view. Without [taking] one that is open leaves the keyboard where it is. */
    fun asked(owner: C?, taking: Boolean = true) {
        if (open.isEmpty() || taking && owner != null) from = owner
    }

    fun opened(overlay: PageOverlay) {
        open += overlay
    }

    /** Who gets the focus now that [overlay] has closed; null to leave it, as when the other one has opened in its place. */
    fun closed(overlay: PageOverlay): C? {
        open -= overlay
        return if (open.isEmpty()) from.also { from = null } else null
    }
}

/** Who in [view] but outside its [page] has the keyboard. An open menu, which has it for a while only, does not count: the user may have chosen from it. */
internal fun ownerBeside(view: JComponent, page: JComponent): Component? =
    KeyboardFocusManager.getCurrentKeyboardFocusManager().permanentFocusOwner?.takeIf { SwingUtilities.isDescendingFrom(it, view) && !SwingUtilities.isDescendingFrom(it, page) }
