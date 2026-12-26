package dev.myair.remarks

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.EditorNotificationPanel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import javax.swing.JPanel

/**
 * Tells in the view of [session] of its remarks that are in no message yet; without any it is not there. [showDiff] opens
 * the diff of the turn a remark is about.
 */
class RemarksBar(private val project: () -> Project, private val session: RemarkedSession, parent: Disposable, private val showDiff: (Remark) -> Unit) : JPanel(BorderLayout()) {
    init {
        isVisible = false
        Remarks.getInstance().reload(session.id)
        val scope = service<RemarksScope>().child()
        Disposer.register(parent) { scope.cancel() }
        scope.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) { session.remarks.collect(::show) }
    }

    private fun show(remarks: List<Remark>) {
        removeAll()
        isVisible = remarks.isNotEmpty()
        if (remarks.isNotEmpty()) add(EditorNotificationPanel(EditorNotificationPanel.Status.Info).apply {
            text = "${remarkCount(remarks.size).lowercase()} on changed lines not in a message yet"
            createActionLabel("Put into Message") { service<PutRemarks>().put(project(), session) }
            createActionLabel("Show Diff") { showDiff(remarks.last()) }
        })
        revalidate()
        repaint()
    }
}
