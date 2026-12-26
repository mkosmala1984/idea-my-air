package dev.myair.editor

import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import dev.myair.bots.BotService
import dev.myair.bots.managedBotFolder
import dev.myair.canvas.CanvasService
import dev.myair.canvas.managedCanvasFolder
import dev.myair.planview.PlanFiles
import dev.myair.planview.managedPlanFolder
import dev.myair.review.ReviewService
import dev.myair.review.managedReviewFolder
import dev.myair.service.ClaudeSessionsService
import dev.myair.service.NEW_SESSION_TITLE
import dev.myair.sessioninput.SessionDrafts
import dev.myair.sessionpage.NewSessionPoint
import dev.myair.sessionview.SessionStart
import dev.myair.store.ForkOrigin
import dev.myair.store.Homes
import dev.myair.store.SessionForkStore
import dev.myair.store.splitSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

private const val FORK = "Fork: "

/** The title of a session begun from one called [source]. */
fun forkTitle(source: String): String = FORK + source.removePrefix(FORK)

/**
 * Opens a new session, in the session view, that begins at [point] of [sessionId], which [file] shows and which goes on
 * untouched: with the same directory, project, profile and flags, filed where New Session Here files one. [prompted]: the source has the
 * prompt of a folder, which the new one must not act on.
 */
internal fun forkSession(project: Project, file: ClaudeSessionVirtualFile, sessionId: String, prompted: Boolean, point: NewSessionPoint, scope: CoroutineScope) {
    val service = ClaudeSessionsService.getInstance()
    val session = service.sessions.firstOrNull { it.id == sessionId }
    val folder = managedPlanFolder(PlanFiles.getInstance().store.read(), service.folders, sessionId)
        ?: managedReviewFolder(ReviewService.getInstance().reviews, sessionId)
        ?: managedCanvasFolder(CanvasService.getInstance().canvases, sessionId)
        ?: managedBotFolder(BotService.getInstance().bots, sessionId)
        ?: if (session != null) service.folders.placeOf(session) else service.folders.folderOf(sessionId)
    val id = UUID.randomUUID().toString()
    val upTo = point.upTo
    val title = if (upTo == null) NEW_SESSION_TITLE else forkTitle(session?.title ?: file.title)
    val flags = splitSettings(sessionLaunch(file.claudeArgs).flags).second + point.settings.flatMap { (flag, value) -> listOf(flag, value) }
    scope.launch(Dispatchers.EDT) {
        try {
            withContext(Dispatchers.IO) {
                val forks = SessionForkStore.getInstance()
                // A copy of a copy still has the prompt of the first.
                if (upTo != null) forks.write(id, ForkOrigin(sessionId, upTo, title, prompted || forks.read(sessionId)?.ownPrompt == true))
                SessionDrafts(Homes.myAir.resolve("drafts")).write(id, point.draft)
            }
            if (project.isDisposed) return@launch
            ClaudeSessionOpener.startNew(
                project, file.project, file.cwd, id, flags, folderId = folder, profile = file.profile, disabledMcpServers = file.disabledMcpServers, title = title,
                look = SessionLook.VIEW, start = if (upTo != null) SessionStart.Fork(id, sessionId, upTo, title) else SessionStart.New(id),
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger<SessionTerminals>().error("Cannot begin a session from $sessionId", e)
            Messages.showErrorDialog(project, "The new session was not started: ${e.message}", "New Session from Here")
        }
    }
}
