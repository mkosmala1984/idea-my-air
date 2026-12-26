package dev.myair.editor

import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.claude.LiveSessionRegistry
import dev.myair.claude.SessionProcesses
import dev.myair.planview.sessionFileOf
import dev.myair.service.ClaudeSessionsService
import dev.myair.store.ProfileStore
import dev.myair.tabs.SessionHosts
import dev.myair.tabs.TabsSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Why a session was not resumed, or what became of its message, for the agent that asked. */
class ResumeRefused(message: String) : Exception(message)

/** A session resumed: where its process runs, and whether it waits for the user to trust that folder before it reads the message. */
data class ResumedSession(val cwd: Path, val project: Path, val waitsForTrust: Boolean)

/** How long the session's tab may take to begin starting claude, and how long that start may take. */
private val TAB_LIMIT = 10.seconds
private val START_LIMIT = 45.seconds
private val LOOK_EVERY = 100.milliseconds

/**
 * Why session [id] cannot go on with a new message, null when it can: it runs ([live], or a process in this IDE as far as
 * [here]), no transcript of it is known ([known]), or only a tab [elsewhere] shows it, named so that the user finds it.
 */
fun resumeRefusal(id: String, known: Boolean, live: LiveSession?, here: StartState?, elsewhere: String?): String? = when {
    live != null -> "session $id is running already (${live.status.name.lowercase()}, " + (live.job?.let { "background job $it" } ?: "pid ${live.pid}") + "); only a finished session can be resumed"
    here != null && here != StartState.ENDED -> "session $id is running already, in a tab of this IDE; only a finished session can be resumed"
    !known -> "no session '$id'"
    elsewhere != null -> "session $id is open in $elsewhere; resume it there or close that tab"
    else -> null
}

/**
 * Goes on with the finished session [id] in its own directory and profile, with [prompt] as its next message: in its tab when
 * it has one here, else in the tab of the folder it manages, else in a new one in [project]. Returns once claude was given the
 * message; throws [ResumeRefused] otherwise, without ever asking the user anything. A message no process took is in the
 * session's message field when a start of it failed.
 */
suspend fun resumeSession(project: Project, id: String, prompt: String): ResumedSession {
    if (prompt.isBlank()) throw ResumeRefused("prompt is blank")
    val terminals = SessionTerminals.getInstance()
    val session = withContext(Dispatchers.EDT) { finished(id, null) }
    // Read now: the service's list still has a session that just ended, and a claude that starts or exits is in no registry.
    val live = withContext(Dispatchers.IO) {
        val registry = LiveSessionRegistry(ProfileStore.getInstance().byName(session.profile).dir.resolve("sessions"))
        try {
            SessionProcesses.shared.free(id) { registry.read()[id] }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            throw ResumeRefused(e.message ?: e.toString())
        }
    }
    withContext(Dispatchers.EDT) {
        // Again, as another call may have started it meanwhile.
        finished(id, live)
        val ended = fileOf(id)?.takeIf(terminals::runs)
        if (ended == null) terminals.holdFirst(id, prompt)
        try {
            ClaudeSessionOpener.openFinished(project, session)
            if (ended != null) check(terminals.send(ended, prompt)) { "the tab of session $id takes no message" }
        } catch (e: Throwable) {
            terminals.withdrawFirst(id)
            throw e
        }
    }
    val file = try {
        withTimeoutOrNull(TAB_LIMIT) { look { fileOf(id)?.takeIf(terminals::runs) } }
    } finally {
        // Not left for a start the user makes later. Taken already when the tab began to start.
        withContext(NonCancellable + Dispatchers.EDT) { terminals.withdrawFirst(id) }
    } ?: throw ResumeRefused("the tab of session $id is open but claude did not start in it, so the message was not sent; the tab says why")
    val state = withTimeoutOrNull(START_LIMIT) { look { (terminals.startOf(file) ?: StartState.ENDED).takeIf { it != StartState.STARTING } } }
    return when (state) {
        StartState.RUNS, StartState.WAITS_FOR_TRUST -> ResumedSession(file.cwd, file.project, state == StartState.WAITS_FOR_TRUST)
        StartState.FOLLOWS_JOB -> throw ResumeRefused("a background job took over session $id, so the message was not sent; it is in the session's message field")
        StartState.ENDED -> throw ResumeRefused("claude did not start for session $id; its tab says why")
        StartState.STARTING, null -> throw ResumeRefused("claude is still starting for session $id after $START_LIMIT; the message is sent once it runs, so do not send it again")
    }
}

/** Session [id] when it can go on, given that [live] runs it as the registry tells now; throws [resumeRefusal]'s reason otherwise. EDT. */
private fun finished(id: String, live: LiveSession?): ClaudeSession {
    val service = ClaudeSessionsService.getInstance()
    if (!service.loaded) throw ResumeRefused("My Air is still reading the sessions since the IDE started; call again in a few seconds")
    val session = service.sessions.firstOrNull { it.id == id }
    val tab = SessionHosts.findTab(id)
    val file = tab?.let { sessionFileOf(it.file) }
    val elsewhere = if (tab != null) "a JetBrains Air tab".takeIf { file == null } else TabsSync.getInstance().otherIdeOf(id)?.let { "another IDE (pid ${it.pid})" }
    // Without a transcript there is no profile to read the registry of, so the last refresh has to do.
    val running = live ?: if (session == null) service.live[id] else null
    resumeRefusal(id, session != null, running, file?.let(SessionTerminals.getInstance()::startOf), elsewhere)?.let { throw ResumeRefused(it) }
    checkNotNull(session)
    if (file == null && !session.cwd.isDirectory()) throw ResumeRefused("the directory of session $id no longer exists: ${session.cwd}")
    return session
}

private fun fileOf(id: String): ClaudeSessionVirtualFile? = SessionHosts.findTab(id)?.let { sessionFileOf(it.file) }

/** What [read] gives on the EDT, asked again until it gives something. */
private suspend fun <T : Any> look(read: () -> T?): T {
    while (true) {
        withContext(Dispatchers.EDT) { read() }?.let { return it }
        delay(LOOK_EVERY)
    }
}
