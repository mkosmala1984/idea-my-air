package dev.myair.editor

import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.openapi.Disposable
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
import com.intellij.util.concurrency.ThreadingAssertions
import dev.myair.MyAirSettings
import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.claude.LiveSessionRegistry
import dev.myair.claude.SessionStatus
import dev.myair.claude.shownBy
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import dev.myair.service.ClaudeSessionsService
import dev.myair.planview.PlanFiles
import dev.myair.projects.ProjectsService
import dev.myair.bots.BotService
import dev.myair.botview.BotTabs
import dev.myair.reviewview.ReviewTabs
import dev.myair.canvasview.CanvasTabs
import dev.myair.store.Homes
import dev.myair.store.ProfileStore
import dev.myair.store.addedProfileEnv
import dev.myair.store.PromptFiles
import dev.myair.tabs.TabsSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.plugins.terminal.ShellStartupOptions
import org.jetbrains.plugins.terminal.TerminalEmulatorType
import org.jetbrains.plugins.terminal.startup.TerminalProcessType
import java.io.File
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.deleteIfExists
import kotlin.jvm.optionals.getOrNull
import kotlin.time.toKotlinDuration

/**
 * The `claude` process of every session tab, apart from the tab, as Air 263 keeps them: a tab binds a view of the process
 * ([attach]) and lets go of it when it closes ([release]). With [MyAirSettings.keepDetached] the process then runs on,
 * detached, until [retireIdle] finds it idle ([retires]); reopening the session binds the same process again. Touched on
 * the EDT only.
 */
@Service(Service.Level.APP)
class SessionTerminals(private val scope: CoroutineScope) : Disposable {
    // Every process lives here, so an exit cannot miss one: before this service there is none.
    init {
        ApplicationManager.getApplication().addApplicationListener(ExitConfirmation(), this)
    }

    /**
     * [session] is null while the process starts; [owner] the pane showing it, null while detached since [detachedAt].
     * [ended]: the process exited by itself while a tab showed it, which keeps showing the ended terminal until it closes.
     */
    private class Runtime(@Volatile var project: Project, @Volatile var owner: SessionPane?) {
        var promptFile: Path? = null
        var session: TransferableTerminalSession? = null
        @Volatile
        var detachedAt: Instant? = null
        var watch: Job? = null
        var ended = false
    }

    // ConcurrentHashMap so [detached] can be read safely from the refresh thread while mutations happen on the EDT.
    private val runtimes = ConcurrentHashMap<ClaudeSessionVirtualFile, Runtime>()
    private val listeners = ArrayList<() -> Unit>()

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
        val session = runtime.session ?: return
        pane.show(session.bind(project))
    }

    /** [pane] closes: its process ends, runs on detached or is left to the pane now showing it ([releaseOf]). */
    fun release(file: ClaudeSessionVirtualFile, pane: SessionPane) {
        val runtime = runtimes[file] ?: return
        val started = runtime.session.let { it != null && it.sessionState.value != TerminalViewSessionState.NotStarted }
        val reopening = file.getUserData(FileEditorManagerKeys.CLOSING_TO_REOPEN) == true
        val job = jobOf(file) != null
        when (releaseOf(runtime.owner == pane, started, runtime.ended, MyAirSettings.getInstance().keepDetached, reopening, job)) {
            Release.IGNORE -> return
            Release.CLOSE -> return close(file)
            Release.DETACH -> {}
        }
        runtime.owner = null
        runtime.detachedAt = Instant.now()
        thisLogger().info("claude for session ${file.sessionId} (pid ${file.pid}) runs on without a tab")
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
        thisLogger().info("claude for session ${file.sessionId} (pid ${file.pid}) detached by a manager replacement")
        // Other IDEs open a detached session here.
        TabsSync.getInstance().publish()
        changed()
    }

    /** [file]'s process is still starting: no view of it exists yet. */
    fun starting(file: ClaudeSessionVirtualFile): Boolean {
        ThreadingAssertions.assertEventDispatchThread()
        return checkNotNull(runtimes[file]) { "no process of session ${file.sessionId}" }.session == null
    }

    /** Ends [file]'s process now; nothing when it has none. */
    fun close(file: ClaudeSessionVirtualFile) {
        val runtime = runtimes.remove(file) ?: return
        runtime.watch?.cancel()
        runtime.session?.close()
        runtime.promptFile?.deleteIfExists()
        changed()
    }

    /** [file] has a process here, running, detached or ended in the tab that shows it. */
    fun runs(file: ClaudeSessionVirtualFile): Boolean {
        ThreadingAssertions.assertEventDispatchThread()
        return runtimes.containsKey(file)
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
            thisLogger().info("claude for session ${file.sessionId} (pid ${file.pid}) ends: idle without a tab since $detachedAt in ${project.name}")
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
        return status to runningTasks(sessions[file.sessionId]?.background.orEmpty(), started)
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

    /**
     * [pane] null: no view yet, so the terminal must not wait for one to start the process. Files are read and written off
     * the EDT, so the process starts a moment later; a start that fails then shows its message in the pane.
     */
    private fun start(file: ClaudeSessionVirtualFile, pane: SessionPane?, project: Project) {
        // Checked before anything is written or registered: a profile removed since the tab opened has no directory to run in.
        check(file.profile in ProfileStore.getInstance().all()) { "Profile ${file.profile.name} is gone" }
        val profileEnv = addedProfileEnv(file.profile)
        val settings = MyAirSettings.getInstance()
        val briefs = settings.briefs
        val fileSessions = settings.fileSessions
        val runtime = Runtime(project, pane)
        if (pane == null) runtime.detachedAt = Instant.now()
        // Seed from the last refresh so Close and Settle sees a known background job even while IO preparation runs.
        if (file.job == null) file.job = ClaudeSessionsService.getInstance().live[file.sessionId]?.job
        runtimes[file] = runtime
        scope.launch(Dispatchers.EDT) {
            var promptFile: Path? = null
            var createdSession: TransferableTerminalSession? = null
            try {
                val (claude, job) = withContext(Dispatchers.IO) {
                    // Read now: a tab restored on startup opens before the service's first refresh.
                    claudeExecutable() to LiveSessionRegistry(file.profile.dir.resolve("sessions")).read()[file.sessionId]?.job
                }
                // claude refuses or forks a `--resume` of a session a job runs; `attach` opens the job itself, with its own prompt.
                val prompt = if (job != null) null else folderPrompt(file, briefs)
                val plan = PlanFiles.getInstance().planOf(file)
                val hook = when {
                    job != null -> null
                    plan != null -> ProjectsService.getInstance().coordinatorHook(plan.folderId)
                    else -> ProjectsService.getInstance().threadHook(file.sessionId)
                }
                file.coordinates = plan?.folderId.takeIf { hook != null }
                val settingsFile = withContext(Dispatchers.IO) {
                    promptFile = prompt?.let { PromptFiles.write(Homes.myAir.resolve("prompts"), it) }
                    if (job != null) null else writeSessionSettings(Homes.myAir.resolve("hooks"), briefs, file.disabledMcpServers, hook)
                }
                // Closed while preparing (Close and Settle, its project closed): clean up any prompt file we wrote and stop.
                if (runtimes[file] !== runtime) {
                    deletePromptFileOffEdt(promptFile)
                    return@launch
                }
                val currentProject = runtime.project
                if (currentProject.isDisposed) {
                    runtimes.remove(file, runtime)
                    deletePromptFileOffEdt(promptFile)
                    if (runtime.owner == null) TabsSync.getInstance().publish()
                    changed()
                    return@launch
                }
                runtime.promptFile = promptFile
                file.job = job
                val command = if (job != null) listOf(claude.path, "attach", job)
                else listOf(claude.path, "--append-system-prompt", appendedSystemPrompt(briefs, fileSessions)) +
                    (if (settingsFile != null) listOf("--settings", settingsFile.toString()) else emptyList()) +
                    (if (promptFile != null) listOf("--append-system-prompt-file", promptFile.toString()) else emptyList()) + file.claudeArgs
                if (job != null) thisLogger().info("claude for session ${file.sessionId} attaches to its background job $job")
                val options = ShellStartupOptions.Builder()
                    .workingDirectory(file.cwd.toString())
                    .shellCommand(command)
                    // Fullscreen renderer: no flicker, mouse support; otherwise claude asks on every start whether to try it.
                    // Skip auto-install of claude's own JetBrains plugin into this IDE, as Air does.
                    .envVariables(mapOf("CLAUDE_CODE_NO_FLICKER" to "1", "CLAUDE_CODE_IDE_SKIP_AUTO_INSTALL" to "true") + profileEnv)
                    .processType(TerminalProcessType.NON_SHELL)
                    .emulatorType(TerminalEmulatorType.Ghostty)
                    .build()
                val deferred = runtime.owner != null && !file.startImmediately
                var session = TransferableTerminalSessionFactory.getInstance().create(currentProject, options, null, deferSessionStartUntilUiShown = deferred)
                createdSession = session
                // Closed while starting (Close and Settle, its project closed): nobody wants this process any more.
                if (runtimes[file] !== runtime) {
                    closeSafely(session)
                    deletePromptFileOffEdt(promptFile)
                    return@launch
                }
                // Detached while create() was suspended: a deferred session would never start without a view, hanging processId().
                if (deferred && runtime.owner == null) {
                    closeSafely(session)
                    session = TransferableTerminalSessionFactory.getInstance().create(currentProject, options, null, deferSessionStartUntilUiShown = false)
                    createdSession = session
                    if (runtimes[file] !== runtime) {
                        closeSafely(session)
                        deletePromptFileOffEdt(promptFile)
                        return@launch
                    }
                }
                runtime.session = session
                // A view exists from the start, in the project the process started for; one bound elsewhere meanwhile needs a new one.
                runtime.owner?.show(if (runtime.project == currentProject) session.view else session.bind(runtime.project))
                runtime.watch = scope.launch {
                    session.sessionState.first { it == TerminalViewSessionState.Terminated }
                    ApplicationManager.getApplication().invokeLater { if (runtimes[file] === runtime) ended(file, runtime) }
                }
                file.pid = session.processId()
                thisLogger().info("claude for session ${file.sessionId} runs as pid ${file.pid}")
            } catch (e: Throwable) {
                val stillCurrent = runtimes.remove(file, runtime)
                if (stillCurrent) {
                    runtime.watch?.cancel()
                    closeSafely(createdSession)
                    if (e !is CancellationException) {
                        thisLogger().error("Failed to start claude for session ${file.sessionId}", e)
                        val owner = runtime.owner
                        owner?.showError("Failed to start Claude:\n${e.message ?: e.javaClass.simpleName}")
                        if (owner == null) TabsSync.getInstance().publish()
                        changed()
                    }
                    deletePromptFileOffEdt(promptFile)
                } else {
                    // Already closed or replaced while suspended: clean up only resources close() could not see yet.
                    if (runtime.session == null) closeSafely(createdSession)
                    if (runtime.promptFile == null) deletePromptFileOffEdt(promptFile)
                }
                if (e is CancellationException) throw e
            }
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

    private fun closeSafely(session: TransferableTerminalSession?) {
        if (session != null) runCatching { session.close() }.onFailure { thisLogger().warn("Failed to close terminal session", it) }
    }

    private suspend fun deletePromptFileOffEdt(promptFile: Path?) {
        if (promptFile != null) withContext(NonCancellable + Dispatchers.IO) {
            runCatching { promptFile.deleteIfExists() }.onFailure { thisLogger().warn("Failed to delete prompt file $promptFile", it) }
        }
    }

    /** The process ended by itself (`/exit`, a crash): a tab showing it keeps the ended terminal, as before; a detached one goes. */
    private fun ended(file: ClaudeSessionVirtualFile, runtime: Runtime) {
        thisLogger().info("claude for session ${file.sessionId} (pid ${file.pid}) ended by itself")
        if (runtime.owner == null) return close(file)
        runtime.ended = true
        runtime.promptFile?.deleteIfExists()
    }

    /** Ends the processes of a project that closes; [projectClosed] covers a close that skipped [projectClosing]. */
    class ProjectClose : ProjectCloseListener {
        override fun projectClosing(project: Project) = getInstance().closeAll(project)
        override fun projectClosed(project: Project) = getInstance().closeAll(project)
    }

    override fun dispose() {}

    companion object {
        fun getInstance(): SessionTerminals = ApplicationManager.getApplication().getService(SessionTerminals::class.java)
    }
}

fun claudeExecutable(): File = checkNotNull(PathEnvironmentVariableUtil.findExecutableInPathOnAnyOS("claude")) { "claude executable not found on PATH" }
