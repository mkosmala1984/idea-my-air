package dev.myair.sessionpage

import com.google.gson.JsonObject
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.project.DumbAwareAction
import java.awt.Component
import java.awt.KeyboardFocusManager
import javax.swing.JComponent
import javax.swing.SwingUtilities

/** What the plugin asks of the page's search. */
enum class FindStep(val wire: Int) {
    /** Opens it, or takes the keyboard to its field. */
    OPEN(0), NEXT(1), PREVIOUS(-1)
}

fun findMessage(step: FindStep) = JsonObject().apply {
    addProperty("type", "find")
    addProperty("step", step.wire)
}

/** Whom the keyboard goes back to when the page's search closes: whoever beside the page had it when the search took it. */
class FindFocus<C : Any> {
    private var open = false
    private var from: C? = null

    /** [step] is asked while [owner] has the focus, null for the page or nobody of the view. */
    fun asked(step: FindStep, owner: C?) {
        // One that is open keeps the keyboard where it is while the matches are walked through.
        if (!open || step == FindStep.OPEN && owner != null) from = owner
    }

    fun opened() {
        open = true
    }

    /** Who gets the focus now that the search has closed, null to leave it. */
    fun closed(): C? {
        open = false
        return from.also { from = null }
    }
}

/**
 * The shortcuts of the IDE's Find, Find Next and Find Previous anywhere in [view], from the message field too, go to the search
 * of the [page] shown. The search itself is the page's (`session-web/src/find`), which holds the whole thread.
 */
class ThreadFind(private val view: JComponent, private val page: () -> SessionPage?, parent: Disposable) {
    private val focus = FindFocus<Component>()

    init {
        on(IdeActions.ACTION_FIND, FindStep.OPEN, parent)
        on(IdeActions.ACTION_FIND_NEXT, FindStep.NEXT, parent)
        on(IdeActions.ACTION_FIND_PREVIOUS, FindStep.PREVIOUS, parent)
    }

    private fun on(id: String, step: FindStep, parent: Disposable) = object : DumbAwareAction() {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = page() != null
        }

        override fun actionPerformed(e: AnActionEvent) {
            val page = page() ?: return
            focus.asked(step, ownerBeside(view, page))
            if (step == FindStep.OPEN) page.component.requestFocusInWindow()
            page.find(step)
        }
    }.registerCustomShortcutSet(ActionManager.getInstance().getAction(id).shortcutSet, view, parent)

    /** The page's search opened or closed. */
    fun told(open: Boolean) {
        if (open) {
            focus.opened()
            page()?.component?.requestFocusInWindow()
        } else focus.closed()?.takeIf { it.isShowing }?.requestFocusInWindow()
    }
}

/** Who in [view] but outside its [page] has the keyboard. */
internal fun ownerBeside(view: JComponent, page: SessionPage): Component? =
    KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner?.takeIf { SwingUtilities.isDescendingFrom(it, view) && !SwingUtilities.isDescendingFrom(it, page.component) }
