package dev.myair.editor

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction

/** Opens the list of the user's messages in a session view, to go to one of them; again closes it. */
class SessionMessagesAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = sessionPaneOf(e)?.showsThread == true
    }

    override fun actionPerformed(e: AnActionEvent) {
        sessionPaneOf(e)?.listMessages()
    }
}
