package dev.myair.sessionpage

import com.google.gson.JsonObject
import java.awt.Component
import javax.swing.JComponent

fun outlineMessage() = JsonObject().apply { addProperty("type", "outline") }

/**
 * Opens and closes the list of the user's messages over the [page] shown in [view], and gives the keyboard back to whoever
 * beside the page had it. The list itself is the page's (`session-web/src/outline`), which holds the whole thread.
 */
class ThreadOutline(private val view: JComponent, private val focus: PageFocus<Component>, private val page: () -> SessionPage?) {
    /** The user asked for the list, or for it to go. */
    fun ask() {
        val page = page() ?: return
        focus.asked(ownerBeside(view, page.component))
        page.component.requestFocusInWindow()
        page.outline()
    }

    /** The page's list opened or closed; with [back] the user is done with it, else they went elsewhere and the keyboard with them. */
    fun told(open: Boolean, back: Boolean) {
        if (open) {
            focus.opened(PageOverlay.MESSAGES)
            page()?.component?.requestFocusInWindow()
        } else focus.closed(PageOverlay.MESSAGES)?.takeIf { back && it.isShowing }?.requestFocusInWindow()
    }
}
