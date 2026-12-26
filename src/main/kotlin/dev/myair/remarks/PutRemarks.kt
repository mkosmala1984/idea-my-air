package dev.myair.remarks

import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import dev.myair.editor.ClaudeSessionOpener
import dev.myair.editor.NO_FIELD_WITH_JOB
import dev.myair.editor.SessionPane
import dev.myair.editor.SessionPaneHost
import dev.myair.service.ClaudeSessionsService
import dev.myair.sessionpage.sessionFile
import dev.myair.tabs.SessionHosts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** `1 Remark`, `3 Remarks`. */
fun remarkCount(count: Int) = if (count == 1) "1 Remark" else "$count Remarks"

/** In the toolbar of a diff: how many remarks of the session wait, those of its other files too, and puts them into its message field. */
internal class PutRemarksAction(private val session: RemarkedSession) : DumbAwareAction(null, "Writes them into the session's message field, for you to check and send", AllIcons.Actions.Upload) {
    init {
        templatePresentation.putClientProperty(ActionUtil.SHOW_TEXT_IN_TOOLBAR, true)
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val count = Remarks.getInstance().of(session.id).value.size
        e.presentation.isVisible = count > 0
        e.presentation.isEnabled = e.project != null && !service<PutRemarks>().writes(session.id)
        e.presentation.text = "Put ${remarkCount(count)} into Message"
    }

    override fun actionPerformed(e: AnActionEvent) {
        service<PutRemarks>().put(checkNotNull(e.project), session)
    }
}

/** Brings the remarks of a session into its message field, opening the session when it is not. Nothing is sent. EDT. */
@Service(Service.Level.APP)
class PutRemarks(private val scope: CoroutineScope) {
    private val writing = HashSet<String>()

    fun writes(session: String): Boolean = session in writing

    fun put(project: Project, of: RemarkedSession) {
        val session = of.id
        val remarks = Remarks.getInstance().of(session).value
        if (remarks.isEmpty() || !writing.add(session)) return
        scope.launch(Dispatchers.EDT) {
            try {
                val text = withContext(Dispatchers.IO) { remarks.associateWith { now(it, of.dir) }.let { now -> remarksMessage(remarks, now::getValue) } }
                if (!show(project, session)) return@launch kept(project, of, "The session is not open in this IDE.")
                // The tab may only be opening, and claude's terminal takes text only once it shows its prompt.
                val written = withTimeoutOrNull(FIELD_LIMIT) {
                    while (paneOf(session)?.append(text) != true) {
                        // No waiting helps: the field is back only once the job has ended.
                        if (paneOf(session)?.followsJob == true) return@withTimeoutOrNull false
                        delay(200.milliseconds)
                    }
                    true
                }
                if (written == false) return@launch kept(project, of, NO_FIELD_WITH_JOB)
                if (written == null) return@launch kept(project, of, "The session shows no message field now: Claude may be asking something, or has not started.")
                Remarks.getInstance().written(session, remarks).await()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                thisLogger().error("Cannot put the remarks into the message of session $session", e)
                kept(project, of, "They cannot be put into the message: ${e.message}")
            } finally {
                writing -= session
            }
        }
    }

    /** False when the user gave up opening the session, or it is to be found in no tab here. */
    private fun show(project: Project, session: String): Boolean {
        SessionHosts.findTab(session)?.let(SessionHosts::focus)
            ?: ClaudeSessionsService.getInstance().listed.firstOrNull { it.id == session }?.let { ClaudeSessionOpener.open(project, it) }
        return SessionHosts.findTab(session) != null
    }

    private fun paneOf(session: String): SessionPane? = SessionHosts.findTab(session)
        ?.let { tab -> FileEditorManager.getInstance(tab.project).getEditors(tab.file).filterIsInstance<SessionPaneHost>().firstOrNull()?.pane }

    private fun now(remark: Remark, dir: Path): FileNow = try {
        fileNow(remark, sessionFile(remark.path, dir)?.let { contentSum(Files.readString(it)) })
    } catch (e: IOException) {
        thisLogger().info("Cannot compare ${remark.path} with what the turn left: $e")
        FileNow.UNREADABLE
    }

    private fun kept(project: Project, of: RemarkedSession, why: String) {
        NotificationGroupManager.getInstance().getNotificationGroup("My Air")
            .createNotification("Your remarks are kept, but not in the message yet. $why", NotificationType.WARNING)
            .addAction(NotificationAction.createSimpleExpiring("Try Again") { put(project, of) })
            .notify(project)
    }

    private companion object {
        val FIELD_LIMIT = 30.seconds
    }
}
