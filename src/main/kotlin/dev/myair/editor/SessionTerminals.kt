package dev.myair.editor

import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileEditor.FileEditorManagerKeys
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectCloseListener
import com.intellij.terminal.frontend.session.TransferableTerminalSession
import com.intellij.terminal.frontend.session.TransferableTerminalSessionFactory
import com.intellij.terminal.frontend.view.TerminalViewSessionState
import com.intellij.ui.jcef.JBCefApp
import com.intellij.util.concurrency.ThreadingAssertions
import dev.myair.MyAirSettings
import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.claude.LiveSessionRegistry
import dev.myair.claude.SessionProcesses
import dev.myair.claude.SessionStatus
import dev.myair.claude.TrustScope
import dev.myair.claude.shownBy
import dev.myair.claude.trustScope
import dev.myair.actions.runClaude
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import dev.myair.service.ClaudeSessionsService
import dev.myair.planview.FolderLookStore
import dev.myair.planview.PlanFiles
import dev.myair.planview.tabFileOf
import dev.myair.projects.ProjectsService
import dev.myair.projects.ThreadSession
import dev.myair.bots.BotService
import dev.myair.botview.BotTabs
import dev.myair.reviewview.ReviewTabs
import dev.myair.canvasview.CanvasTabs
import dev.myair.sessioninput.JobState
import dev.myair.sessioninput.SessionDrafts
import dev.myair.sessioninput.jobAsks
import dev.myair.sessionpage.NewSessionPoint
import dev.myair.sessionpage.SessionView
import dev.myair.sessionpage.SessionViewTab
import dev.myair.sessionview.SessionHost
import dev.myair.sessionview.SessionStart
import dev.myair.sessionview.ToolItem
import dev.myair.sessionview.ToolState
import dev.myair.sessionview.UserMessage
import dev.myair.sessionview.streamArgs
import dev.myair.sessionview.streamEnv
import dev.myair.store.Homes
import dev.myair.store.MODE_FLAG
import dev.myair.store.ProfileStore
import dev.myair.store.SessionForkStore
import dev.myair.store.addedProfileEnv
import dev.myair.store.PromptFiles
import dev.myair.store.SessionSettings
import dev.myair.store.SessionSettingsStore
import dev.myair.store.TrustedFolders
import dev.myair.store.lastMode
import dev.myair.store.nextSettings
import dev.myair.store.profileEnv
import dev.myair.store.splitSettings
import dev.myair.tabs.SessionHosts
import dev.myair.tabs.TabsSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.future.asDeferred
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.plugins.terminal.ShellStartupOptions
import org.jetbrains.plugins.terminal.TerminalEmulatorType
import org.jetbrains.plugins.terminal.startup.TerminalProcessType
import java.io.File
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.io.path.deleteIfExists
import kotlin.jvm.optionals.getOrNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toKotlinDuration

/** How long a process may take to go after it was told to end, before its session starts again. */
private const val END_LIMIT_SECONDS = 20L

/** How long a hosted process may take to answer its first request. */
private const val ANSWER_LIMIT_SECONDS = 60L
private const val KEPT_LIMIT_SECONDS = 10L

/** How often a tab looks at what its background job wrote and does. */
private val FOLLOW_EVERY = 700.milliseconds

/** How long `claude stop` may take. */
private val STOP_LIMIT = java.time.Duration.ofSeconds(30)

/** Exiting waits this long, all sessions together, for the hosted ones to end; they would otherwise finish their turn first. */
private const val EXIT_LIMIT_SECONDS = 3L

/**
 * The `claude` process of every session tab, apart from the tab, as Air 263 keeps them: a terminal, or a stream-json process
 * whose thread My Air draws ([ClaudeSessionVirtualFile.look]). A tab binds a view of the process ([attach]) and lets go of it when it closes ([release]). With [MyAirSettings.keepDetached] the process then runs on,
 * detached, until [retireIdle] finds it idle ([retires]); reopening the session binds the same process again. Touched on
 * the EDT only.
 */
@Service(Service.Level.APP)
class SessionTerminals(private val scope: CoroutineScope) : Disposable {
    // Every process lives here, so an exit cannot miss one: before this service there is none.
    init {
        ApplicationManager.getApplication().addApplicationListener(ExitConfirmation(), this)
    }

    /** A running `claude`. [end] completes once it is gone; its session may start elsewhere only then. */
    private sealed interface TabProcess {
        fun end(): CompletableFuture<*>
    }

    private class InTerminal(val session: TransferableTerminalSession, val pid: () -> Long?) : TabProcess {
        override fun end(): CompletableFuture<*> {
            val process = pid()?.let { ProcessHandle.of(it).orElse(null) }
            session.close()
            return process?.onExit() ?: CompletableFuture.completedFuture(null)
        }
    }

    private class Hosted(val host: SessionHost) : TabProcess {
        override fun end(): CompletableFuture<*> =
            if (ApplicationManager.getApplication().isExitInProgress) host.close(java.time.Duration.ofSeconds(1)) else host.close()
    }

    /** No `claude` of this tab: its view shows what the background job writes that runs the session, for as long as [watch] goes on. */
    private class Followed(val watch: Job) : TabProcess {
        override fun end(): CompletableFuture<*> = CompletableFuture<Unit>().also { gone ->
            watch.invokeOnCompletion { gone.complete(Unit) }
            watch.cancel()
        }
    }

    /**
     * [process] is null while it starts; [owner] the pane showing it, null while detached since [detachedAt].
     * [ended]: the process exited by itself while a tab showed it, which keeps showing the ended terminal until it closes, or
     * the thread with an offer to start again. [view] is there once the session showed as one, and stays while it is in the terminal.
     * [sessionId]: the session the process is known to have gone on to, before [ClaudeSessionsService] re-targets the file.
     */
    private class Runtime(@Volatile var project: Project, @Volatile var owner: SessionPane?) {
        var promptFile: Path? = null
        var process: TabProcess? = null
        var view: SessionView? = null
        @Volatile
        var sessionId: String? = null
        @Volatile
        var detachedAt: Instant? = null
        var watch: Job? = null
        var ended = false

        /** Set while no process starts because the user has not said yet whether to trust the folder. */
        @Volatile
        var trustAsked: TrustAsked? = null

        /** Messages sent to the session view while no process takes them: the next one gets them ([send]). */
        val held = ArrayList<String>()

        /** The user ended the background job this tab follows in order to go on here. */
        @Volatile
        var takesOver = false

        /** The user's yes, which also covers the later starts of this session when it cannot be recorded. */
        var trusted: Path? = null
    }

    private class TrustAsked(val scope: TrustScope, val since: Instant)

    // ConcurrentHashMap so [detached] can be read safely from the refresh thread while mutations happen on the EDT.
    private val runtimes = ConcurrentHashMap<ClaudeSessionVirtualFile, Runtime>()
    // In a coroutine thisLogger() would be that of its scope.
    private val log = thisLogger()
    private val listeners = ArrayList<() -> Unit>()

    /** Messages by session id for processes no tab has started yet ([holdFirst]). EDT. */
    private val firstMessages = HashMap<String, String>()

    /** By session id, the ends of processes told to end: the session starts again only after them. */
    private val ending = ConcurrentHashMap<String, CompletableFuture<*>>()

    /** Whether this run already said that a closed tab leaves its session working. */
    private var hinted = false

    /** Calls [listener] on the EDT whenever a process attaches, detaches, starts detached, or closes, until [parent] is disposed. */
    fun subscribe(parent: Disposable, listener: () -> Unit) {
        ThreadingAssertions.assertEventDispatchThread()
        listeners += listener
        Disposer.register(parent) { listeners -= listener }
    }

    private fun changed() {
        for (listener in listeners.toList()) listener()
    }

    /** Shows [file]'s process in [pane], starting it on first use; the pane that showed it before gets [SessionPane.showElsewhere]. */
    fun attach(file: ClaudeSessionVirtualFile, pane: SessionPane, project: Project) {
        ThreadingAssertions.assertEventDispatchThread()
        val runtime = runtimes[file]
        if (runtime == null) return start(file, pane, project)
        val previous = runtime.owner
        val wasDetached = runtime.detachedAt != null
        runtime.owner = pane
        runtime.project = project
        runtime.detachedAt = null
        if (previous != null && previous != pane) previous.showElsewhere()
        if (wasDetached) changed()
        // Still starting: the view goes to the owner once the process is there.
        when (val process = runtime.process) {
            is InTerminal -> pane.show(process.session.bind(project))
            is Hosted, is Followed -> pane.show(checkNotNull(runtime.view))
            null -> if (file.look == SessionLook.VIEW) runtime.view?.let(pane::show)
        }
    }

    /** [pane] closes: its process ends, runs on detached or is left to the pane now showing it ([releaseOf]). */
    fun release(file: ClaudeSessionVirtualFile, pane: SessionPane) {
        val runtime = runtimes[file] ?: return
        val started = when (val process = runtime.process) {
            is InTerminal -> process.session.sessionState.value != TerminalViewSessionState.NotStarted
            is Hosted, is Followed -> true
            null -> false
        }
        val reopening = file.getUserData(FileEditorManagerKeys.CLOSING_TO_REOPEN) == true
        val job = jobOf(file) != null
        when (releaseOf(runtime.owner == pane, started, runtime.ended, MyAirSettings.getInstance().keepDetached, reopening, job)) {
            Release.IGNORE -> return
            Release.CLOSE -> return close(file)
            Release.DETACH -> {}
        }
        runCatching { keepTerminalMode(file, runtime) }.onFailure { log.error("Cannot keep the permission mode of session ${file.sessionId}", it) }
        runtime.owner = null
        runtime.detachedAt = Instant.now()
        log.info("claude for session ${file.sessionId} (pid ${file.pid}) runs on without a tab")
        changed()
        if (file.status == SessionStatus.WORKING && !hinted) {
            hinted = true
            NotificationGroupManager.getInstance().getNotificationGroup("My Air")
                .createNotification("\"${file.title}\" keeps working. Open it again from Claude Sessions.", NotificationType.INFORMATION)
                .notify(runtime.project)
        }
    }

    /**
     * Lets [file]'s process run on without a pane, whatever [MyAirSettings.keepDetached] says, so the pane showing it may
     * close next without ending it ([release] ignores a pane that is not the owner); nothing when it has no process.
     */
    fun detach(file: ClaudeSessionVirtualFile) {
        ThreadingAssertions.assertEventDispatchThread()
        val runtime = runtimes[file] ?: return
        runtime.owner = null
        runtime.detachedAt = Instant.now()
        log.info("claude for session ${file.sessionId} (pid ${file.pid}) detached by a manager replacement")
        // Other IDEs open a detached session here.
        TabsSync.getInstance().publish()
        changed()
    }

    /** How far the process of [file] is; null when it has none, as after a start that failed. */
    fun startOf(file: ClaudeSessionVirtualFile): StartState? {
        ThreadingAssertions.assertEventDispatchThread()
        val runtime = runtimes[file] ?: return null
        return when {
            runtime.ended -> StartState.ENDED
            runtime.trustAsked != null -> StartState.WAITS_FOR_TRUST
            runtime.process == null -> StartState.STARTING
            runtime.process is Followed -> StartState.FOLLOWS_JOB
            else -> StartState.RUNS
        }
    }

    /**
     * The next process a tab starts for [sessionId] gets [message] as soon as it takes one, whichever tab that is; for a
     * session without a process here, whose tab opens next. [withdrawFirst] takes back what no process got.
     */
    fun holdFirst(sessionId: String, message: String) {
        ThreadingAssertions.assertEventDispatchThread()
        check(firstMessages.putIfAbsent(sessionId, message) == null) { "a message waits for the start of session $sessionId already" }
    }

    /** Whether [holdFirst]'s message still waited for a start of [sessionId]; it is dropped then. */
    fun withdrawFirst(sessionId: String): Boolean {
        ThreadingAssertions.assertEventDispatchThread()
        return firstMessages.remove(sessionId) != null
    }

    /** [file]'s process is still starting: no view of it exists yet. */
    fun starting(file: ClaudeSessionVirtualFile): Boolean {
        ThreadingAssertions.assertEventDispatchThread()
        return checkNotNull(runtimes[file]) { "no process of session ${file.sessionId}" }.let { it.process == null && !it.ended }
    }

    /** [file]'s session does not start before the user says whether to trust its folder; [starting] is true meanwhile. */
    fun waitsForTrust(file: ClaudeSessionVirtualFile): Boolean = runtimes[file]?.trustAsked != null

    /**
     * The sessions waiting for trust, by id, as the live registry would tell of them: they have no process that could write
     * there, and must be seen all the same. Any thread.
     */
    fun waitingForTrust(): Map<String, LiveSession> = runtimes.entries.mapNotNull { (file, runtime) ->
        val asked = runtime.trustAsked ?: return@mapNotNull null
        (runtime.sessionId ?: file.sessionId) to LiveSession(
            ProcessHandle.current().pid(), "My Air", SessionStatus.NEEDS_INPUT, "trust in its folder", asked.since, file.cwd, asked.since, profile = file.profile.name,
        )
    }.toMap()

    /** The user trusts the folder [file]'s session waits for: it starts. */
    private fun trust(file: ClaudeSessionVirtualFile, runtime: Runtime) {
        val asked = runtime.trustAsked ?: return
        scope.launch(Dispatchers.EDT) {
            try {
                withContext(Dispatchers.IO) { TrustedFolders.getInstance().trust(file.profile, asked.scope) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log.error("Cannot record the trust in ${asked.scope.folder}", e)
                return@launch Messages.showErrorDialog(runtime.project, "The answer cannot be saved, so Claude was not started: ${e.message}", "Trust Folder")
            }
            if (runtimes[file] !== runtime || runtime.trustAsked !== asked) return@launch
            log.info("the user trusts ${asked.scope.folder} (profile ${file.profile.name}); session ${file.sessionId} starts")
            runtime.trusted = asked.scope.folder
            restart(file, runtime)
        }
    }

    /** What to ask before [file]'s session starts hosted, null when its folder is trusted. The terminal's claude asks itself. */
    private suspend fun untrusted(file: ClaudeSessionVirtualFile, runtime: Runtime): TrustScope? = withContext(Dispatchers.IO) {
        trustScope(file.cwd).takeUnless { it.folder == runtime.trusted || TrustedFolders.getInstance().isTrusted(file.profile, it) }
    }

    private fun askTrust(file: ClaudeSessionVirtualFile, runtime: Runtime, scope: TrustScope) {
        log.info("session ${file.sessionId} waits for the user to trust ${scope.folder} (profile ${file.profile.name})")
        runtime.trustAsked = TrustAsked(scope, Instant.now())
        file.status = SessionStatus.NEEDS_INPUT
        checkNotNull(runtime.view).askTrust(scope.folder)
        changed()
        ClaudeSessionsService.getInstance().refresh()
        if (runtime.owner != null) return
        TabsSync.getInstance().publish()
        NotificationGroupManager.getInstance().getNotificationGroup("My Air")
            .createNotification("\"${file.title}\" has not started: it waits for you to trust ${scope.folder}", NotificationType.WARNING)
            .addAction(NotificationAction.createSimpleExpiring("Open Session") { SessionHosts.findTab(file.sessionId)?.let(SessionHosts::focus) })
            .notify(runtime.project)
    }

    /** Shows [file]'s session as [look] from its next process on, and keeps that for the folder it manages. */
    fun choose(file: ClaudeSessionVirtualFile, look: SessionLook) {
        file.look = look
        FolderLookStore.getInstance().keepOf(file)
    }

    /**
     * Sends [text] to [file]'s session, which shows in the session view: at once when claude takes messages, else as soon
     * as it does, starting it again when it ended. Not sent after all when that start fails or is given up: the text is then
     * in the message field ([giveBack]). False when the session has no process here, as while a background job runs it.
     */
    fun send(file: ClaudeSessionVirtualFile, text: String): Boolean {
        ThreadingAssertions.assertEventDispatchThread()
        val runtime = runtimes[file] ?: return false
        if (runtime.process is Followed && !runtime.ended) return false
        if (runtime.process is Hosted && checkNotNull(runtime.view).send(text)) return true
        runtime.held += text
        if (!starting(file)) restart(file, runtime)
        return true
    }

    /** Puts the messages [send] still holds back into the session's message field. */
    private fun giveBack(file: ClaudeSessionVirtualFile, runtime: Runtime) {
        if (runtime.held.isEmpty()) return
        val held = runtime.held.toList()
        runtime.held.clear()
        log.info("${held.size} messages to session ${file.sessionId} were not sent and are in its message field")
        val view = runtime.view
        if (view != null) view.putBack(held)
        else runCatching { SessionDrafts(Homes.myAir.resolve("drafts")).putBack(runtime.sessionId ?: file.sessionId, held.map { UserMessage(it, emptyList()) }) }
            .onFailure { log.error("Messages to session ${file.sessionId} were not sent and cannot be kept: $held", it) }
    }

    /** Ends [file]'s process now; nothing when it has none. */
    fun close(file: ClaudeSessionVirtualFile) {
        val runtime = runtimes.remove(file) ?: return
        endProcess(file, runtime)
        giveBack(file, runtime)
        runtime.view?.let(Disposer::dispose)
        // It has no process whose end the watcher would see.
        if (runtime.trustAsked != null) ClaudeSessionsService.getInstance().refresh()
        changed()
    }

    private fun endProcess(file: ClaudeSessionVirtualFile, runtime: Runtime) {
        runCatching { keepTerminalMode(file, runtime) }.onFailure { log.error("Cannot keep the permission mode of session ${file.sessionId}", it) }
        runtime.watch?.cancel()
        runtime.watch = null
        runtime.process?.let { end(runtime.sessionId ?: file.sessionId, it) }
        runtime.process = null
        runtime.promptFile?.deleteIfExists()
        runtime.promptFile = null
    }

    /**
     * Keeps the permission mode the terminal shows: one changed there without a message after it is told nowhere else, and
     * the session must not come back in a freer one. Only for a session the view ran or is about to run. The file is a few
     * bytes, so it is written here, on the EDT, before the screen is gone.
     */
    private fun keepTerminalMode(file: ClaudeSessionVirtualFile, runtime: Runtime) {
        if (runtime.process !is InTerminal || file.job != null) return
        val sessionId = runtime.sessionId ?: file.sessionId
        val store = SessionSettingsStore.getInstance()
        val kept = store.read(sessionId)
        if (kept == null && file.look == SessionLook.TERMINAL) return
        val mode = runtime.owner?.screenLines()?.let(::terminalMode) ?: return
        val flags = kept?.flags ?: splitSettings(sessionLaunch(file.claudeArgs).flags).first
        store.write(sessionId, SessionSettings(flags + (MODE_FLAG to mode), terminal = true))
    }

    /** Tells [process] of session [sessionId] to end; the next start of that session waits for it ([awaitEnd]). */
    private fun end(sessionId: String, process: TabProcess) {
        val end = process.end()
        if (end.isDone) return
        ending[sessionId] = end
        end.whenComplete { _, _ -> ending.remove(sessionId, end) }
    }

    private suspend fun awaitEnd(sessionId: String) {
        val end = ending[sessionId] ?: return
        withTimeoutOrNull(END_LIMIT_SECONDS.seconds) { end.asDeferred().join(); true }
            ?: error("The process that ran this session before did not end within $END_LIMIT_SECONDS s.")
    }

    /**
     * Shows [file]'s session as [look] from now on: its process ends, and only once it is gone another one goes on with the
     * conversation. Asks first when that interrupts it. Nothing while it starts or when it shows as [look] already.
     */
    fun switch(file: ClaudeSessionVirtualFile, look: SessionLook) {
        ThreadingAssertions.assertEventDispatchThread()
        val runtime = runtimes[file] ?: return
        if (file.look == look || starting(file) && !waitsForTrust(file)) return
        val job = jobOf(file)
        if (job != null && isManager(file)) return Messages.showInfoMessage(runtime.project, "This tab shows the background job $job, which only the terminal can show in a folder's tab.", "Open in Session View")
        // The job has not begun, so there is nothing to attach to yet.
        if (runtime.process is Followed && !runtime.ended && job == null) return
        val process = runtime.process
        scope.launch(Dispatchers.EDT) {
            // Read now: the last refresh may be from before the message just sent, or before `/clear`.
            val live = try {
                withContext(Dispatchers.IO) { LiveSessionRegistry(file.profile.dir.resolve("sessions")).read() }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log.error("Cannot tell whether session ${file.sessionId} works", e)
                return@launch Messages.showErrorDialog(runtime.project, "Cannot tell whether Claude works now: ${e.message}", "Open in ${look.title}")
            }
            fun current() = runtimes[file] === runtime && runtime.process === process
            if (!current()) return@launch
            if (withContext(Dispatchers.IO) { (runtime.sessionId ?: file.sessionId).let { !hasTranscript(it, file.profile.dir) && SessionForkStore.getInstance().read(it) != null } }) {
                return@launch Messages.showInfoMessage(runtime.project, "This session begins with a part of another one's conversation, which the terminal can show only after the first message here.", "Open in ${look.title}")
            }
            if (!current()) return@launch
            val (status, tasks) = activity(file, live, ClaudeSessionsService.getInstance().sessions.associateBy { it.id })
            // The tab only shows a job, which goes on.
            if (job == null && !runtime.ended && interrupts(status, tasks) && !switchConfirmed(runtime.project, file.title, look)) return@launch
            // The dialog let other events in.
            if (!current()) return@launch
            live.shownBy(file.pid, file.job)?.let { runtime.sessionId = it.key }
            log.info("session ${file.sessionId} goes from the ${file.look.title} (pid ${file.pid}) to the ${look.title}")
            choose(file, look)
            restart(file, runtime)
        }
    }

    private fun switchConfirmed(project: Project, title: String, look: SessionLook) = Messages.showOkCancelDialog(
        project, "'$title' works now. Opening it in the ${look.title.lowercase()} interrupts what Claude does; the conversation goes on there.",
        "Open in ${look.title}", "Interrupt and Open", "Cancel", Messages.getWarningIcon(),
    ) == Messages.OK

    /** Starts [file]'s session again after its process ended or failed in the session view. */
    fun startAgain(file: ClaudeSessionVirtualFile) {
        ThreadingAssertions.assertEventDispatchThread()
        if (!runs(file) || starting(file)) return
        restart(file, runtimes.getValue(file))
    }

    private fun restart(file: ClaudeSessionVirtualFile, runtime: Runtime) {
        endProcess(file, runtime)
        runtime.ended = false
        runtime.takesOver = false
        file.job = null
        if (runtime.trustAsked != null) {
            runtime.trustAsked = null
            ClaudeSessionsService.getInstance().refresh()
        }
        file.pid = null
        file.status = null
        if (file.look == SessionLook.TERMINAL) runtime.view?.rest()
        runtime.owner?.showStarting()
        changed()
        launch(file, runtime)
    }

    /** [file] has a process here, running, detached or ended in the tab that shows it. */
    fun runs(file: ClaudeSessionVirtualFile): Boolean {
        ThreadingAssertions.assertEventDispatchThread()
        return runtimes.containsKey(file)
    }

    /** The model the session view runs [file]'s session with; null in the terminal, which does not tell, and until claude said it. */
    fun viewModel(file: ClaudeSessionVirtualFile): String? {
        ThreadingAssertions.assertEventDispatchThread()
        return if (file.look == SessionLook.VIEW) runtimes[file]?.view?.model else null
    }

    /** Sessions whose process runs without a tab, with the project it last showed in. */
    fun detached(): List<Pair<Project, ClaudeSessionVirtualFile>> =
        runtimes.filter { it.value.owner == null && it.value.detachedAt != null }.map { it.value.project to it.key }

    /** Session id to the instant its process became detached without a tab. */
    fun detachedTimes(): Map<String, Instant> {
        ThreadingAssertions.assertEventDispatchThread()
        return runtimes.filter { it.value.owner == null && it.value.detachedAt != null }
            .entries.associate { it.key.sessionId to checkNotNull(it.value.detachedAt) }
    }

    /**
     * Ends every detached process that [retires] at [now], reading its status from [live] by pid and its tasks from
     * [sessions]; one whose session is in [held] stays.
     */
    fun retireIdle(live: Map<String, LiveSession>, sessions: Map<String, ClaudeSession>, now: Instant, held: Set<String>) {
        val before = runtimes.size
        for ((project, file) in detached()) {
            val detachedAt = checkNotNull(runtimes.getValue(file).detachedAt)
            val (status, tasks) = activity(file, live, sessions)
            if (!retires(java.time.Duration.between(detachedAt, now).toKotlinDuration(), status, tasks, file.sessionId in held)) continue
            log.info("claude for session ${file.sessionId} (pid ${file.pid}) ends: idle without a tab since $detachedAt in ${project.name}")
            close(file)
        }
        // Other IDEs and the taskbar open a detached session here; one gone sends them elsewhere.
        if (runtimes.size != before) TabsSync.getInstance().publish()
    }

    /**
     * The background job [file]'s process shows: the one it attached to, else the one `/bg` parked it into, as
     * [ClaudeSessionsService]'s last refresh saw it. Ending such a process ends only a view of the job, which runs on.
     */
    fun jobOf(file: ClaudeSessionVirtualFile): String? =
        file.job ?: ClaudeSessionsService.getInstance().live.shownBy(file.pid, null)?.value?.job

    /**
     * The titles of the sessions that ending the processes of [project] (with a tab or detached), or all when null, would
     * interrupt ([interrupts]), read from [ClaudeSessionsService]'s last refresh. A job outlives its views, so ending one interrupts nothing.
     */
    fun interrupted(project: Project?): List<String> =
        runtimes.filter { project == null || it.value.project == project }.keys.filter(::wouldInterrupt).map { it.title }

    /** Whether ending [file]'s process now would interrupt its session ([interrupts]), as [interrupted] tells. */
    fun wouldInterrupt(file: ClaudeSessionVirtualFile): Boolean {
        ThreadingAssertions.assertEventDispatchThread()
        val service = ClaudeSessionsService.getInstance()
        return runtimes.containsKey(file) && jobOf(file) == null &&
            activity(file, service.live, service.sessions.associateBy { it.id }).let { (status, tasks) -> interrupts(status, tasks) }
    }

    /** [file]'s registry status ([shownBy]) and the number of its own background tasks still running ([runningTasks]). */
    private fun activity(file: ClaudeSessionVirtualFile, live: Map<String, LiveSession>, sessions: Map<String, ClaudeSession>): Pair<SessionStatus?, Int> {
        val status = live.shownBy(file.pid, file.job)?.value?.status
        val started = file.pid?.let { ProcessHandle.of(it).flatMap { process -> process.info().startInstant() }.getOrNull() }
        val view = runtimes[file]?.takeIf { it.process is Hosted }?.view
        return (if (view == null) status else hostedStatus(status, view.working, view.asks)) to runningTasks(sessions[file.sessionId]?.background.orEmpty(), started)
    }

    /** Ends the processes that last showed in [project], detached ones included. */
    private fun closeAll(project: Project) {
        runtimes.filterValues { it.project == project }.keys.forEach(::close)
    }

    /**
     * Starts [file]'s process with no tab showing it, detached from the start, so it runs at once rather than when a view
     * first shows; a tab opened later binds it ([attach]) and [retireIdle] ends it as any detached one.
     */
    fun startDetached(file: ClaudeSessionVirtualFile, project: Project) {
        ThreadingAssertions.assertEventDispatchThread()
        check(!runtimes.containsKey(file)) { "session ${file.sessionId} already has a process" }
        start(file, null, project)
        TabsSync.getInstance().publish()
        changed()
    }

    private fun start(file: ClaudeSessionVirtualFile, pane: SessionPane?, project: Project) {
        // Checked before anything is written or registered: a profile removed since the tab opened has no directory to run in.
        check(file.profile in ProfileStore.getInstance().all()) { "Profile ${file.profile.name} is gone" }
        val runtime = Runtime(project, pane)
        if (pane == null) runtime.detachedAt = Instant.now()
        firstMessages.remove(file.sessionId)?.let { runtime.held += it }
        // Seed from the last refresh so Close and Settle sees a known background job even while IO preparation runs.
        if (file.job == null) file.job = ClaudeSessionsService.getInstance().live[file.sessionId]?.job
        runtimes[file] = runtime
        launch(file, runtime)
    }

    /** What a start needs besides the session itself. [flags] come before those of the tab file. */
    private class Prepared(val claude: File, val flags: List<String>, val launch: SessionLaunch?, val settings: Map<String, String> = emptyMap())

    /**
     * Starts a process for [runtime], which has none. Files are read and written off the EDT, so it starts a moment later;
     * a start that fails then shows its message in the pane.
     */
    private fun launch(file: ClaudeSessionVirtualFile, runtime: Runtime) {
        val sessionId = runtime.sessionId ?: file.sessionId
        scope.launch(Dispatchers.EDT) {
            var promptFile: Path? = null
            var created: TabProcess? = null
            // Closed while preparing (Close and Settle, its project closed): nobody wants this process any more.
            fun wanted() = runtimes[file] === runtime
            try {
                awaitEnd(sessionId)
                if (!wanted()) return@launch
                // Read now: a tab restored on startup opens before the service's first refresh.
                val thread = ProjectsService.getInstance().threadOf(sessionId)
                val (live, starting) = withContext(Dispatchers.IO) { liveOrStarting(file, sessionId, thread, waits = file.look == SessionLook.TERMINAL) }
                if (!wanted()) return@launch
                startBlocker(live, file.openAnyway)?.let { return@launch runsElsewhere(file, runtime, it) }
                val job = live?.job
                // A folder's manager is written to from the folder's tab, which only the terminal of a job allows.
                if (job != null && isManager(file)) file.look = SessionLook.TERMINAL
                if (file.look == SessionLook.VIEW && (job != null || starting)) return@launch follow(file, runtime, sessionId, live, thread)
                val host = if (file.look == SessionLook.VIEW) showThread(file, runtime, sessionId) else null
                if (!wanted()) return@launch
                if (host != null) {
                    val scope = untrusted(file, runtime)
                    if (!wanted()) return@launch
                    if (scope != null) return@launch askTrust(file, runtime, scope)
                }
                val prepared = prepare(file, sessionId, job, thread, runtime.view?.settingsKept) { promptFile = it }
                if (!wanted()) return@launch deletePromptFileOffEdt(promptFile)
                if (runtime.project.isDisposed) {
                    close(file)
                    deletePromptFileOffEdt(promptFile)
                    if (runtime.owner == null) TabsSync.getInstance().publish()
                    return@launch
                }
                runtime.promptFile = promptFile
                file.job = job
                if (host != null) {
                    created = Hosted(host)
                    startHosted(file, runtime, host, prepared, thread)
                } else {
                    startTerminal(file, runtime, prepared, job) { created = it }
                    if (job != null) ClaudeSessionsService.getInstance().refresh()
                }
                // It counts for one start: a later one would again put a second process beside whatever runs then.
                file.openAnyway = false
            } catch (e: Throwable) {
                if (wanted() && e !is CancellationException && file.look == SessionLook.VIEW && runtime.owner != null && runtime.view != null) {
                    // The thread stays, with what is wrong above it.
                    log.error("Failed to start claude for session $sessionId", e)
                    created?.takeIf { runtime.process === it }?.let { endProcess(file, runtime) }
                    runtime.ended = true
                    giveBack(file, runtime)
                    checkNotNull(runtime.view).failed("Failed to start Claude: ${e.message ?: e.javaClass.simpleName}")
                    changed()
                } else if (runtimes.remove(file, runtime)) {
                    runtime.watch?.cancel()
                    endSafely(sessionId, created)
                    giveBack(file, runtime)
                    runtime.view?.let(Disposer::dispose)
                    if (e !is CancellationException) {
                        log.error("Failed to start claude for session $sessionId", e)
                        val owner = runtime.owner
                        owner?.showError("Failed to start Claude:\n${e.message ?: e.javaClass.simpleName}")
                        if (owner == null) TabsSync.getInstance().publish()
                        changed()
                    }
                    deletePromptFileOffEdt(promptFile)
                } else {
                    // Already closed or replaced while suspended: clean up only resources close() could not see yet.
                    if (runtime.process == null) endSafely(sessionId, created)
                    if (runtime.promptFile == null) deletePromptFileOffEdt(promptFile)
                }
                if (e is CancellationException) throw e
            }
        }
    }

    /** Another process has the session, so none starts here unless the user says so. */
    private fun runsElsewhere(file: ClaudeSessionVirtualFile, runtime: Runtime, live: LiveSession) {
        log.warn("session ${file.sessionId} is not started: pid ${live.pid} runs it")
        val owner = runtime.owner
        close(file)
        if (owner == null) TabsSync.getInstance().publish() else owner.showRunsElsewhere(live)
    }

    /** Writes the files a start needs and builds its flags; [kept] is done when the settings chosen in the view are on the disk. claude refuses or forks a `--resume` of a session a [job] runs; `attach` opens the job itself, with its own prompt. A [thread] goes on with the prompt, hooks and mode of its job. */
    private suspend fun prepare(file: ClaudeSessionVirtualFile, sessionId: String, job: String?, thread: ThreadSession?, kept: Future<*>?, wrote: (Path) -> Unit): Prepared {
        val claude = withContext(Dispatchers.IO) { claudeExecutable() }
        if (job != null) return Prepared(claude, emptyList(), null)
        val settings = MyAirSettings.getInstance()
        val briefs = settings.briefs
        val fileSessions = settings.fileSessions
        val folderPrompt = folderPrompt(file, briefs)
        val plan = PlanFiles.getInstance().planOf(file)
        val hook = if (plan != null) ProjectsService.getInstance().coordinatorHook(plan.folderId) else null
        file.coordinates = plan?.folderId.takeIf { hook != null }
        if (thread != null) return withContext(Dispatchers.IO) {
            val promptFile = PromptFiles.write(Homes.myAir.resolve("prompts"), checkNotNull(sessionPrompt(thread.prompt(), file.look))).also(wrote)
            kept?.get(KEPT_LIMIT_SECONDS, TimeUnit.SECONDS)
            val given = sessionLaunch(file.claudeArgs)
            val (settings, rest) = settingsFor(file, sessionId, given.flags, thread.flags(file.profile.dir))
            val flags = listOf("--settings", thread.settings.toString(), "--append-system-prompt-file", promptFile.toString()) +
                thread.addDirs.flatMap { listOf("--add-dir", it) }
            Prepared(claude, flags, launchOf(file, sessionId, given, settings, rest), settings)
        }
        return withContext(Dispatchers.IO) {
            val copied = SessionForkStore.getInstance().read(sessionId)?.ownPrompt == true
            val prompt = listOfNotNull(folderPrompt, COPIED_PROMPT.takeIf { copied }).joinToString("\n\n").ifEmpty { null }
            val promptFile = sessionPrompt(prompt, file.look)?.let { PromptFiles.write(Homes.myAir.resolve("prompts"), it) }?.also(wrote)
            val settingsFile = writeSessionSettings(Homes.myAir.resolve("hooks"), briefs, file.disabledMcpServers, hook)
            val flags = listOf("--append-system-prompt", appendedSystemPrompt(briefs, fileSessions)) +
                (if (settingsFile != null) listOf("--settings", settingsFile.toString()) else emptyList()) +
                (if (promptFile != null) listOf("--append-system-prompt-file", promptFile.toString()) else emptyList()) +
                (if (copied) listOf("--system-prompt-snapshot", "off") else emptyList())
            kept?.get(KEPT_LIMIT_SECONDS, TimeUnit.SECONDS)
            val given = sessionLaunch(file.claudeArgs)
            val (settings, rest) = settingsFor(file, sessionId, given.flags)
            Prepared(claude, flags, launchOf(file, sessionId, given, settings, rest), settings)
        }
    }

    private fun launchOf(file: ClaudeSessionVirtualFile, sessionId: String, given: SessionLaunch, settings: Map<String, String>, rest: List<String>): SessionLaunch {
        val first = given.copy(flags = rest + settings.flatMap { (flag, value) -> listOf(flag, value) })
        return if (file.launched) relaunch(first, sessionId, hasTranscript(sessionId, file.profile.dir)) else first
    }

    /**
     * The settings the next process gets, kept for the one after it, and the flags of [given] that are none. A session the
     * view never ran is left to claude in the terminal, but for a thread, which had [thread]'s in its job.
     */
    private fun settingsFor(file: ClaudeSessionVirtualFile, sessionId: String, given: List<String>, thread: Map<String, String>? = null): Pair<Map<String, String>, List<String>> {
        val store = SessionSettingsStore.getInstance()
        val kept = store.read(sessionId)
        val terminal = file.look == SessionLook.TERMINAL
        if (terminal && kept == null && thread == null) return emptyMap<String, String>() to given
        val (own, rest) = splitSettings(given)
        val tab = thread.orEmpty() + own
        // The job may have run since the view did, and the mode have changed in its terminal.
        val mode = if (kept?.terminal == false && thread == null) null else transcriptOf(sessionId, file.profile.dir)?.let(::lastMode)
        val settings = nextSettings(tab, file.launched, if (thread == null) kept else kept?.copy(terminal = true), mode)
        store.write(sessionId, SessionSettings(settings, terminal))
        return settings to rest
    }

    private fun viewOf(file: ClaudeSessionVirtualFile, runtime: Runtime, sessionId: String): SessionView {
        check(JBCefApp.isSupported()) { "The session view needs the IDE's browser (JCEF), which this IDE runs without." }
        return runtime.view ?: SessionView(ViewTab(file, runtime), sessionId).also { runtime.view = it; Disposer.register(this, it) }
    }

    /** Shows what the transcript holds before the process is there; the host returned has none yet. */
    private suspend fun showThread(file: ClaudeSessionVirtualFile, runtime: Runtime, sessionId: String): SessionHost? {
        val view = viewOf(file, runtime, sessionId)
        val host = SessionHost(view, view::problem)
        val known = ClaudeSessionsService.getInstance().sessions.firstOrNull { it.id == sessionId }?.transcript
        val begun = withContext(Dispatchers.IO) {
            val own = known ?: transcriptOf(sessionId, file.profile.dir)
            val fork = if (own == null) SessionForkStore.getInstance().read(sessionId) else null
            if (own != null) host.load(own)
            if (fork != null) host.load(checkNotNull(transcriptOf(fork.source, file.profile.dir)) { "The session this one begins with has no transcript any more: ${fork.source}" }, fork.upTo)
            fork == null
        }
        if (runtimes[file] !== runtime) return null
        view.attach(host, sessionId, begun)
        runtime.owner?.show(view)
        return host
    }

    private suspend fun startHosted(file: ClaudeSessionVirtualFile, runtime: Runtime, host: SessionHost, prepared: Prepared, thread: ThreadSession?) {
        val launch = checkNotNull(prepared.launch)
        val command = listOf(prepared.claude.path) + streamArgs(launch.start, prepared.flags + launch.flags)
        val env = streamEnv(file.profile) + ("CLAUDE_CODE_IDE_SKIP_AUTO_INSTALL" to "true") +
            // claude keeps what it changes only when asked, so that a rewind can bring the files back too.
            ("CLAUDE_CODE_ENABLE_SDK_FILE_CHECKPOINTING" to "true")
        file.launched = true
        fun start() = host.start(command, file.cwd, env)
        val answered = withContext(Dispatchers.IO) { if (thread == null) start() else thread.alone(launch.start.sessionId, { registry(file) }, { host.process.ended.isDone }, ::start) }
        if (answered == null) {
            log.info("session ${file.sessionId} is not started: its thread is being woken")
            if (runtimes[file] === runtime) restart(file, runtime)
            return
        }
        val process = Hosted(host)
        // Closed while it started: close() could not see this process yet.
        if (runtimes[file] !== runtime) return end(launch.start.sessionId, process)
        runtime.process = process
        file.pid = host.process.pid
        log.info("claude for session ${file.sessionId} runs hosted as pid ${file.pid}")
        val view = checkNotNull(runtime.view)
        // Sent at once: claude reads it when it is ready.
        launch.prompt?.let(host::send)
        // One by one: what a failure leaves is put back, and nothing sent already.
        while (runtime.held.isNotEmpty()) {
            host.send(runtime.held.first())
            runtime.held.removeFirst()
        }
        changed()
        fun later(run: () -> Unit) = ApplicationManager.getApplication().invokeLater { if (runtimes[file] === runtime && runtime.process === process) run() }
        answered.orTimeout(ANSWER_LIMIT_SECONDS, TimeUnit.SECONDS).whenComplete { capabilities, e ->
            when {
                e == null -> view.started(capabilities, prepared.settings)
                e is TimeoutException -> later { view.failed("Claude (pid ${file.pid}) did not answer within $ANSWER_LIMIT_SECONDS s.") }
                // One that ended says so itself.
                else -> later { if (!runtime.ended) view.failed("Claude did not take My Air's first request: ${e.message}") }
            }
        }
        host.process.ended.thenRun { later { ended(file, runtime) } }
    }

    private fun registry(file: ClaudeSessionVirtualFile) = LiveSessionRegistry(file.profile.dir.resolve("sessions")).read()

    /**
     * What runs session [sessionId], once a process that is about to exit has done so ([SessionProcesses.free]), and whether a
     * job that nothing shows yet is about to because its [thread] was just started or woken. With [waits] it returns only
     * when that job is there or did not come.
     */
    private suspend fun liveOrStarting(file: ClaudeSessionVirtualFile, sessionId: String, thread: ThreadSession?, waits: Boolean): Pair<LiveSession?, Boolean> {
        while (true) {
            // In this order: a job that registers between the two is seen by the second.
            val starting = thread?.starting() == true
            val live = SessionProcesses.shared.free(sessionId) { registry(file)[sessionId] }
            if (live != null || !starting || !waits) return live to (starting && live == null)
            delay(FOLLOW_EVERY)
        }
    }

    /** [file] is the manager of a folder, shown in that folder's tab. */
    private fun isManager(file: ClaudeSessionVirtualFile) = tabFileOf(file) !== file

    /** Shows the session a background job runs, [live] once it is in the registry: the thread as the job writes it, and what it waits for. No claude starts. */
    private fun follow(file: ClaudeSessionVirtualFile, runtime: Runtime, sessionId: String, live: LiveSession?, thread: ThreadSession?) {
        val view = viewOf(file, runtime, sessionId)
        val host = SessionHost(view, view::problem)
        file.job = live?.job
        file.launched = true
        file.openAnyway = false
        view.follow(host, sessionId, JobState(live?.status, live?.takeIf { it.status == SessionStatus.NEEDS_INPUT }?.let { jobAsks(it.waitingFor, null, "") }))
        runtime.owner?.show(view)
        val watch = scope.launch(Dispatchers.IO) { watch(file, runtime, host, JobWatch(sessionId, live?.job), sessionId, thread) }
        runtime.process = Followed(watch)
        giveBack(file, runtime)
        log.info("session ${file.sessionId} shows its background job ${live?.job ?: "that starts"}")
        changed()
        // The job writes nothing because a tab shows it, so no file event brings the tab its status back.
        ClaudeSessionsService.getInstance().refresh()
    }

    private suspend fun watch(file: ClaudeSessionVirtualFile, runtime: Runtime, host: SessionHost, watch: JobWatch, sessionId: String, thread: ThreadSession?) {
        val view = checkNotNull(runtime.view)
        var transcript: Path? = null
        var problem: String? = null
        // Not within this coroutine, which a restart cancels.
        val own = currentCoroutineContext().job
        fun later(run: () -> Unit) = scope.launch(Dispatchers.EDT) { if (runtimes[file] === runtime && (runtime.process as? Followed)?.watch === own) run() }
        while (true) {
            try {
                val sight = watch.look(registry(file), { thread?.starting() == true }, { runtime.takesOver || thread?.stopped() == true }, Instant.now())
                if (transcript == null) transcript = transcriptOf(sessionId, file.profile.dir)
                transcript?.let { host.follow(it, idle = sight !is JobSight.Runs || sight.live.status == SessionStatus.IDLE) }
                when (sight) {
                    JobSight.Ended -> {
                        val stopped = thread?.stopped() == true
                        later { jobEnded(file, runtime, stopped && !runtime.takesOver) }
                        return
                    }
                    is JobSight.Moved -> {
                        later { runtime.sessionId = sight.session; restart(file, runtime) }
                        return
                    }
                    JobSight.Starting -> later { view.jobDoes(JobState(null)) }
                    is JobSight.Runs -> {
                        val open = host.turns.lastOrNull()?.items.orEmpty().filterIsInstance<ToolItem>().filter { it.state == ToolState.RUNNING }.singleOrNull()
                        val asks = if (sight.live.status == SessionStatus.NEEDS_INPUT) jobAsks(sight.live.waitingFor, open?.name, open?.summary.orEmpty()) else null
                        later {
                            file.job = sight.live.job
                            view.jobDoes(JobState(sight.live.status, asks, runtime.takesOver))
                        }
                    }
                }
                problem = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Whether the job runs is not known, so nothing may start; it is looked at again.
                if (e.toString() != problem) view.problem("cannot follow the background job: ${e.message}", e)
                problem = e.toString()
            }
            delay(FOLLOW_EVERY)
        }
    }

    /** The background job [file]'s tab followed is gone, so the session may go on here; not by itself when somebody else [stopped] it. */
    private fun jobEnded(file: ClaudeSessionVirtualFile, runtime: Runtime, stopped: Boolean) {
        log.info("the background job ${file.job} of session ${file.sessionId} ended${if (stopped) ", stopped" else ""}")
        // Nobody looks at it, so no claude is needed until a tab opens.
        if (runtime.owner == null) return close(file)
        if (!stopped) return restart(file, runtime)
        file.job = null
        file.status = null
        runtime.ended = true
        checkNotNull(runtime.view).jobStopped()
        changed()
    }

    /** Ends the background job [file]'s tab follows, as the user asked there, so that the session goes on in the view. */
    private fun stopJob(file: ClaudeSessionVirtualFile, runtime: Runtime) {
        val job = file.job ?: return
        val status = ClaudeSessionsService.getInstance().live.shownBy(null, job)?.value?.status
        if (status != SessionStatus.IDLE && Messages.showOkCancelDialog(
                runtime.project, "'${file.title}' has not finished. Stopping its background job interrupts what Claude does; the conversation goes on in this view.",
                "Stop Job and Write Here", "Stop and Write Here", "Cancel", Messages.getWarningIcon(),
            ) != Messages.OK
        ) return
        // The dialog let other events in.
        if (runtimes[file] !== runtime || runtime.process !is Followed || file.job != job || runtime.takesOver) return
        runtime.takesOver = true
        val thread = ProjectsService.getInstance().threadOf(runtime.sessionId ?: file.sessionId)
        scope.launch(Dispatchers.EDT) {
            try {
                if (thread != null) ProjectsService.getInstance().stop(thread)
                else withContext(Dispatchers.IO) { runClaude(listOf(claudeExecutable().path, "stop", job), Homes.myAir, "", STOP_LIMIT, profileEnv(file.profile)) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log.warn("the background job $job was not stopped", e)
                if (runtimes[file] !== runtime || runtime.process !is Followed) return@launch
                runtime.takesOver = false
                Messages.showErrorDialog(runtime.project, "The background job was not stopped: ${e.message}", "Stop Job and Write Here")
            }
        }
    }

    /**
     * Gives up the idle claude of [sessionId] in the session view, so that a background job can take the session over; null
     * when no view here runs it, or when it is at something that would be lost. What is returned lets the tab go on once
     * that job was started or refused: it follows the job, or starts its own claude again.
     */
    suspend fun handOver(sessionId: String): (() -> Unit)? {
        ThreadingAssertions.assertEventDispatchThread()
        val (file, runtime) = runtimes.entries.firstOrNull { (file, runtime) ->
            (runtime.sessionId ?: file.sessionId) == sessionId && (runtime.process is Hosted || runtime.process is Followed && runtime.ended)
        } ?: return null
        val view = checkNotNull(runtime.view)
        if (view.engaged || runtime.held.isNotEmpty()) return null
        log.info("session $sessionId (pid ${file.pid}) is given up for its background job")
        if (runtime.owner == null) close(file) else {
            endProcess(file, runtime)
            runtime.ended = false
            file.pid = null
            file.status = null
            view.jobDoes(JobState(null))
            changed()
        }
        val goOn = { if (runtimes[file] === runtime && runtime.process == null) restart(file, runtime) }
        try {
            awaitEnd(sessionId)
        } catch (e: Exception) {
            goOn()
            throw e
        }
        return goOn
    }

    /** [created] is told of the session at once, so a failure further on can end it. */
    private suspend fun startTerminal(file: ClaudeSessionVirtualFile, runtime: Runtime, prepared: Prepared, job: String?, created: (TabProcess) -> Unit) {
        val project = runtime.project
        check(prepared.launch?.start !is SessionStart.Fork) { "The conversation this session begins with can be shown in the terminal only after its first message. Open it in the session view." }
        val command = if (job != null) listOf(prepared.claude.path, "attach", job)
        else listOf(prepared.claude.path) + prepared.flags + withMessages(checkNotNull(prepared.launch), runtime.held).args.also { runtime.held.clear() }
        // The job has a prompt of its own, which takes none.
        giveBack(file, runtime)
        if (job != null) log.info("claude for session ${file.sessionId} attaches to its background job $job")
        val options = ShellStartupOptions.Builder()
            .workingDirectory(file.cwd.toString())
            .shellCommand(command)
            // Fullscreen renderer: no flicker, mouse support; otherwise claude asks on every start whether to try it.
            // Skip auto-install of claude's own JetBrains plugin into this IDE, as Air does.
            .envVariables(mapOf("CLAUDE_CODE_NO_FLICKER" to "1", "CLAUDE_CODE_IDE_SKIP_AUTO_INSTALL" to "true") + addedProfileEnv(file.profile))
            .processType(TerminalProcessType.NON_SHELL)
            .emulatorType(TerminalEmulatorType.Ghostty)
            .build()
        suspend fun create(deferred: Boolean) = TransferableTerminalSessionFactory.getInstance().create(project, options, null, deferSessionStartUntilUiShown = deferred)
            .let { InTerminal(it) { file.pid } }.also(created)
        file.launched = true
        val deferred = runtime.owner != null && !file.startImmediately
        var process = create(deferred)
        // Closed while starting: nobody wants this process any more.
        if (runtimes[file] !== runtime) return endSafely(file.sessionId, process)
        // Detached while create() was suspended: a deferred session would never start without a view, hanging processId().
        if (deferred && runtime.owner == null) {
            endSafely(file.sessionId, process)
            process = create(deferred = false)
            if (runtimes[file] !== runtime) return endSafely(file.sessionId, process)
        }
        val session = process.session
        runtime.process = process
        // A view exists from the start, in the project the process started for; one bound elsewhere meanwhile needs a new one.
        runtime.owner?.show(if (runtime.project == project) session.view else session.bind(runtime.project))
        runtime.watch = scope.launch {
            session.sessionState.first { it == TerminalViewSessionState.Terminated }
            ApplicationManager.getApplication().invokeLater { if (runtimes[file] === runtime && runtime.process === process) ended(file, runtime) }
        }
        val pid = session.processId()
        // Switched or closed before the process had an id: the file may have another process by now.
        if (runtime.process !== process) return
        file.pid = pid
        log.info("claude for session ${file.sessionId} runs as pid $pid")
        changed()
    }

    private inner class ViewTab(private val file: ClaudeSessionVirtualFile, private val runtime: Runtime) : SessionViewTab {
        override val project get() = runtime.project
        override val dir get() = file.cwd
        override fun transcripts() = shownTranscripts(runtime.sessionId ?: file.sessionId, file.profile.dir) { SessionForkStore.getInstance().read(it)?.source }
        override val profile get() = file.profile
        override fun startAgain() = startAgain(file)
        override fun trust() = trust(file, runtime)
        override fun stopJob() = stopJob(file, runtime)
        override fun openInTerminal() = switch(file, SessionLook.TERMINAL)
        override fun modelChanged() {
            runtime.owner?.modelChanged()
        }
        override fun transcript() = transcriptOf(runtime.sessionId ?: file.sessionId, file.profile.dir)
        override fun startFrom(point: NewSessionPoint) {
            // A folder's prompt went into the conversation with its first request, whoever has the folder now.
            forkSession(runtime.project, file, runtime.sessionId ?: file.sessionId, folderPrompt(file, MyAirSettings.getInstance().briefs) != null, point, scope)
        }
        override fun sessionChanged(id: String) {
            if (runtime.sessionId == id) return
            runtime.sessionId = id
            if (file.sessionId != id) ClaudeSessionsService.getInstance().refresh()
        }
    }

    /**
     * The prompt [file]'s session gets for the folder it works in, null for none: a review's, canvas's or bot's manager (and
     * any session running inside a bot folder) gets its folder's prompt, else the session its plan's. claude reads the file
     * holding it again after a compaction, so that file lives with the process. EDT.
     */
    private fun folderPrompt(file: ClaudeSessionVirtualFile, briefs: Boolean): String? {
        val service = ClaudeSessionsService.getInstance()
        val folders = service.folders
        val managed = PlanFiles.getInstance().planOf(file)?.folderId
        return ReviewTabs.getInstance().managerPrompt(file)
            ?: CanvasTabs.getInstance().managerPrompt(file)
            ?: BotTabs.getInstance().managerPrompt(file)
            ?: BotService.getInstance().sessionPrompt(file.sessionId)
            ?: sessionPlan(folders, file.sessionId, service.sessions.firstOrNull { it.id == file.sessionId }, file.planStart, managed)
                ?.let { (folder, task) -> planPrompt(folders, folder, task, briefs, manager = managed != null) + managed?.let(ProjectsService.getInstance()::coordinatorPrompt).orEmpty() }
    }

    private fun endSafely(sessionId: String, process: TabProcess?) {
        // A host that never started has no process to end.
        if (process != null) runCatching { end(sessionId, process) }.onFailure { log.warn("Failed to end the process of session $sessionId", it) }
    }

    private suspend fun deletePromptFileOffEdt(promptFile: Path?) {
        if (promptFile != null) withContext(NonCancellable + Dispatchers.IO) {
            runCatching { promptFile.deleteIfExists() }.onFailure { log.warn("Failed to delete prompt file $promptFile", it) }
        }
    }

    /** The process ended by itself (`/exit`, a crash): a tab showing it keeps the ended terminal or the thread; a detached one goes. */
    private fun ended(file: ClaudeSessionVirtualFile, runtime: Runtime) {
        log.info("claude for session ${file.sessionId} (pid ${file.pid}) ended by itself")
        if (runtime.owner == null) return close(file)
        runtime.ended = true
        runtime.promptFile?.deleteIfExists()
    }

    /** Ends the processes of a project that closes; [projectClosed] covers a close that skipped [projectClosing]. */
    class ProjectClose : ProjectCloseListener {
        override fun projectClosing(project: Project) = getInstance().closeAll(project)
        override fun projectClosed(project: Project) = getInstance().closeAll(project)
    }

    /** The IDE exits: a hosted `claude` still working is waited for a moment, so that it is interrupted or killed rather than left to finish. */
    override fun dispose() {
        val left = ending.values.toList()
        if (left.isEmpty()) return
        runCatching { CompletableFuture.allOf(*left.toTypedArray()).get(EXIT_LIMIT_SECONDS, TimeUnit.SECONDS) }
            .onFailure { log.warn("Not every claude ended before the IDE: $it") }
    }

    companion object {
        fun getInstance(): SessionTerminals = ApplicationManager.getApplication().getService(SessionTerminals::class.java)
    }
}

/** For a session that begins with the conversation of one that had a folder's prompt. */
private const val COPIED_PROMPT = "This conversation was copied from another session, which goes on by itself. Whatever that session " +
    "managed or was handed (a plan, a review, a canvas, a bot, a task of a project) is still its own, not yours: act only on what the user asks you here."

fun claudeExecutable(): File = checkNotNull(PathEnvironmentVariableUtil.findExecutableInPathOnAnyOS("claude")) { "claude executable not found on PATH" }
