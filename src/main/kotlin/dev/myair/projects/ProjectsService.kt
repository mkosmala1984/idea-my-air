package dev.myair.projects

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.util.Disposer
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.concurrency.ThreadingAssertions
import dev.myair.MyAirSettings
import dev.myair.actions.Git
import dev.myair.actions.createWorktree
import dev.myair.actions.runClaude
import dev.myair.claude.ClaudeHomeWatcher
import dev.myair.claude.LiveSession
import dev.myair.claude.LiveSessionRegistry
import dev.myair.claude.SessionProcesses
import dev.myair.editor.SessionHook
import dev.myair.editor.SessionTerminals
import dev.myair.editor.appendedSystemPrompt
import dev.myair.editor.claudeExecutable
import dev.myair.editor.planPrompt
import dev.myair.editor.sessionSettingsJson
import dev.myair.folders.ChangeSource
import dev.myair.folders.Folder
import dev.myair.folders.Plan
import dev.myair.folders.PlanStatus
import dev.myair.folders.PlanTask
import dev.myair.planview.PlanFiles
import dev.myair.review.Reviewers
import dev.myair.review.jobSessions
import dev.myair.service.ClaudeSessionsService
import dev.myair.store.ClaudeProject
import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.Homes
import dev.myair.store.Profile
import dev.myair.store.ProfileStore
import dev.myair.store.ProjectFiles
import dev.myair.store.ProjectNote
import dev.myair.store.ProjectSnapshot
import dev.myair.store.ReportKind
import dev.myair.store.ThreadRecord
import dev.myair.store.ThreadReport
import dev.myair.store.profileEnv
import dev.myair.store.writeAtomically
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.isDirectory

/** The threads of [snapshot] as they stand at [now] beside [plan]; [changed] tells whether a thread's branch differs from its base. */
fun threadViews(snapshot: ProjectSnapshot, plan: Plan, live: Map<String, LiveSession>, now: Instant, changed: (ThreadRecord) -> Boolean = { false }): List<ThreadView> {
    val tasks = plan.tasks().associateBy { it.id }
    return snapshot.threads.map { threadView(it, tasks[it.task]?.status, live.ofThread(it)?.status, snapshot.reports[it.task], changed(it), now) }
}

/** [view] ended with nobody told: [settleThreads] has yet to report it. */
private fun ProjectSnapshot.unreported(view: ThreadView) =
    view.state == ThreadState.FAILED && view.live == null && view.record.error == null && reports[view.record.task] == null

/**
 * Whether the coordinator of [project] is to keep running without a tab: its answer is [unread], so that it stays in sight
 * until seen, or it still [hears] of a thread in [threads] that works or of a report that waits or is about to. A paused
 * project wakes nobody.
 */
fun holdsCoordinator(project: ProjectSnapshot, threads: List<ThreadView>, unread: Boolean, hears: Boolean = true): Boolean =
    unread || hears && !project.project.paused && (project.waiting > 0 || threads.any { it.state.works || project.unreported(it) })

/**
 * The sessions of [live] whose end of a turn is no news for the user: the threads of [projects], whose coordinator hears of it
 * and tells them. By job too, as a thread learns its session only after the registry was read.
 */
fun quietSessions(projects: Collection<ProjectSnapshot>, live: Map<String, LiveSession>): Set<String> {
    val threads = projects.flatMap { it.threads }
    val jobs = threads.mapNotNull { it.job }.toSet()
    return threads.mapNotNull { it.session }.toSet() + live.filterValues { it.job != null && it.job in jobs }.keys
}

/** Whether a thread's branch differed from its base when git was asked [at]; asked again for another [turn] and after [BRANCH_READ_LIMIT]. */
data class BranchRead(val turn: Instant, val at: Instant, val changed: Boolean) {
    fun due(turn: Instant, now: Instant) = turn != this.turn || Duration.between(at, now) >= BRANCH_READ_LIMIT

    companion object {
        /** The user may commit in the worktree or merge the branch, of which no file tells. */
        val BRANCH_READ_LIMIT: Duration = Duration.ofSeconds(30)
    }
}

/**
 * Brings the project of [folderId] on disk up to [live], the registry as read at [readAt]: a thread gets the session its job
 * runs, and one that ended or never started without a report gets a failed one, so the coordinator hears of it. Returns the
 * sessions learned. Off the EDT.
 */
fun settleThreads(files: ProjectFiles, folderId: String, snapshot: ProjectSnapshot, plan: Plan, live: Map<String, LiveSession>, readAt: Instant): List<String> {
    val jobs = jobSessions(live)
    val learned = snapshot.threads.mapNotNull { thread ->
        // A `/clear` inside the thread gives its job another session.
        val session = thread.job?.let(jobs::get)?.takeIf { it != thread.session } ?: return@mapNotNull null
        files.updateThread(folderId, thread.task) { if (it.job == thread.job) it.copy(session = session) else it }
        session
    }
    for (view in threadViews(snapshot, plan, live, readAt)) {
        if (!snapshot.unreported(view)) continue
        // Named after the start, so whichever IDE notices first writes the only one.
        val at = view.record.started.toEpochMilli() + 1
        files.addReport(folderId, ThreadReport(view.record.task, ReportKind.FAILED, checkNotNull(view.problem), Instant.ofEpochMilli(at)), at)
    }
    return learned
}

/**
 * Every Claude project of `~/.my-air/projects` ([ProjectFiles]), read off the EDT on every [ClaudeSessionsService] change and
 * file event there. [projects] and the listeners are touched on the EDT only. It starts, wakes and stops the threads, which
 * are background jobs of `claude` and outlive the IDE; what happens to them meanwhile it reads from the registry.
 */
@Service(Service.Level.APP)
class ProjectsService(private val scope: CoroutineScope) : Disposable {
    private val files = ProjectFiles(Homes.myAir.resolve("projects"))
    private val sessions = ClaudeSessionsService.getInstance()
    private var all: Map<String, Result<ProjectSnapshot>> = emptyMap()

    /** By the id of the plan folder; one that cannot be read is a failure. Those of folders gone stay on disk, for a restored folder. */
    val projects: Map<String, Result<ProjectSnapshot>> get() = all.filterKeys { sessions.folders.find(it)?.plan != null }

    /** The folder ids of every project on disk, readable or not. */
    val onDiskIds: Set<String> get() = all.keys

    private val listeners = ArrayList<() -> Unit>()

    /** One read at a time; [requested] counts the reads asked for, so an older one is dropped. Changed on the EDT only. */
    private val reader = AppExecutorUtil.createBoundedApplicationPoolExecutor("My Air projects refresh", 1)
    @Volatile private var requested = 0

    private val watcher: ClaudeHomeWatcher

    /** The projects an open plan tab shows, once per tab, and what git said of their threads' branches, by folder and task. */
    private val watched = ArrayList<String>()
    private var branches: Map<Pair<String, String>, BranchRead> = emptyMap()

    init {
        ThreadingAssertions.assertEventDispatchThread()
        files.root.createDirectories()
        // At once: the tab of a coordinator may be restored before the first refresh.
        all = files.readAll()
        watcher = ClaudeHomeWatcher(emptyList(), listOf(files.root), onError = { thisLogger().warn("Projects watcher error", it) }) { refresh() }
        sessions.subscribe(this) { refresh() }
        refresh()
        // A branch changes with no event here: a merge, a commit of the user's.
        scope.launch {
            while (true) {
                delay(BranchRead.BRANCH_READ_LIMIT.toMillis())
                withContext(Dispatchers.EDT) { if (watched.isNotEmpty()) refresh() }
            }
        }
    }

    /** Reads with git whether the branches of the threads of [folderId] differ from their bases, until [parent] is disposed ([view]). */
    fun watchBranches(folderId: String, parent: Disposable) {
        ThreadingAssertions.assertEventDispatchThread()
        watched += folderId
        Disposer.register(parent) { watched -= folderId }
        refresh()
    }

    /** The project of the plan of [folderId] as its tab shows it; null for a plan that is no project, a failure when it cannot be read. */
    fun view(folderId: String): Result<ProjectView>? = projects[folderId]?.mapCatching { snapshot ->
        val threads = threadViews(snapshot, plan(folderId), sessions.live, Instant.now()) { branches[folderId to it.task]?.changed == true }
        projectViewOf(snapshot, plan(folderId), threads, sessions.live, sessions.sessions.associateBy { it.id })
    }

    /** Makes the plan of [folderId] a Claude project with [settings]; it must not be one. Its manager is the coordinator from its next start. */
    fun create(folderId: String, settings: ClaudeProject) {
        ThreadingAssertions.assertEventDispatchThread()
        check(!files.exists(folderId)) { "folder $folderId has a project already: ${files.file(folderId)}" }
        files.write(folderId, settings)
        all = all + (folderId to runCatching { files.snapshot(folderId) })
        changed()
        refresh()
    }

    /** The sessions whose finished turns do not count as unread ([quietSessions]). */
    fun quiet(live: Map<String, LiveSession>): Set<String> = quietSessions(all.values.mapNotNull { it.getOrNull() }, live)

    /** The thread whose session is [sessionId], null for a session that is none. EDT. */
    fun threadOf(sessionId: String): ThreadSession? = projects.entries.firstNotNullOfOrNull { (folderId, read) ->
        read.getOrNull()?.let { project -> project.threads.firstOrNull { it.runs(sessionId) }?.let { ThreadSession(files, folderId, it, project.project) } }
    }

    /** Ends the running job of [thread], as [stop] of its task does. */
    suspend fun stop(thread: ThreadSession) = stop(thread.folderId, thread.record.task)

    /** The project of the plan of [folderId]; throws when it is none or cannot be read. */
    fun project(folderId: String): ProjectSnapshot = requireNotNull(projects[folderId]) { "the plan of folder $folderId is not a Claude project" }.getOrThrow()

    /** Calls [listener] on the EDT after every change, until [parent] is disposed. */
    fun subscribe(parent: Disposable, listener: () -> Unit) {
        listeners += listener
        Disposer.register(parent) { listeners -= listener }
    }

    /** The threads of the project of [folderId] now, with no look at git: none is [ThreadState.READY]. */
    fun threads(folderId: String): List<ThreadView> = threadViews(project(folderId), plan(folderId), sessions.live, Instant.now())

    fun notes(folderId: String): List<ProjectNote> = files.notes(folderId)

    fun noteFile(folderId: String, fileName: String): Path = files.memoryDir(folderId).resolve(fileName)

    fun memoryDir(folderId: String): Path = files.memoryDir(folderId)

    /** The sessions of the coordinators running here to keep running without a tab ([holdsCoordinator]). */
    fun held(unread: Set<String>): Set<String> = projects.entries.mapNotNullTo(HashSet()) { (id, read) ->
        val session = PlanFiles.getInstance().tabs.running(id)?.sessionId ?: return@mapNotNullTo null
        val project = read.getOrNull() ?: return@mapNotNullTo null
        session.takeIf { holdsCoordinator(project, threads(id), session in unread, hears = !deaf(id)) }
    }

    /**
     * Whether the coordinator of the project of [folderId] runs here without the hook that brings it reports: it became the
     * plan's manager while it ran. It gets them once started again.
     */
    fun deaf(folderId: String): Boolean = PlanFiles.getInstance().tabs.running(folderId)?.let { it.pid != null && it.coordinates != folderId } == true

    /** The hook that wakes the manager of the plan of [folderId] with thread reports, its script written anew; null for a plan that is no project. */
    fun coordinatorHook(folderId: String): SessionHook? {
        all[folderId]?.getOrThrow() ?: return null
        val name = checkNotNull(sessions.folders.find(folderId)) { "no folder $folderId" }.name
        val script = files.dir(folderId).resolve("waiter.ps1")
        writeAtomically(script, waiterScript(files.dir(folderId), folderId, name, PlanFiles.getInstance().store.file))
        return waiterHook(script)
    }

    /** What the manager of the plan of [folderId] is told as the coordinator; null for a plan that is no project. */
    fun coordinatorPrompt(folderId: String): String? {
        val project = all[folderId]?.getOrThrow()?.project ?: return null
        return coordinatorPrompt(sessions.folders.pathOf(folderId), project, files.notes(folderId), files.memoryDir(folderId))
    }

    /** Reads every project and settles its threads ([settleThreads]) off the EDT; callable from any thread. */
    fun refresh() = ApplicationManager.getApplication().invokeLater {
        // Before the registry is read every thread would look ended.
        if (!sessions.loaded) return@invokeLater
        val generation = ++requested
        val (live, readAt) = sessions.live to sessions.readAt
        val plans = sessions.folders.all().mapNotNull { f -> f.plan?.let { f.id to it } }.toMap()
        val (shown, known) = watched.toSet() to branches
        reader.execute {
            if (generation != requested) return@execute
            val learned = LinkedHashMap<String, List<String>>()
            // Nobody reads the Future, so an exception would vanish with it; log it as an IDE error instead.
            val read = try {
                for ((id, result) in files.readAll()) {
                    files.indexNotes(id)
                    learned[id] = settleThreads(files, id, result.getOrNull() ?: continue, plans[id] ?: continue, live, readAt)
                }
                files.readAll()
            } catch (e: Throwable) {
                thisLogger().error("Projects refresh failed", e)
                return@execute
            }
            // After the projects land, as git takes longer.
            val git = shown.associateWith { id -> read[id]?.getOrNull() to plans[id] }
            ApplicationManager.getApplication().invokeLater {
                val filed = learned.filterValues { it.isNotEmpty() }
                if (filed.isNotEmpty()) sessions.updateFolders(ChangeSource.AUTO) { folders ->
                    filed.entries.fold(folders) { f, (folder, ids) -> ids.fold(f) { g, session -> if (g.find(folder) == null) g else g.assign(session, folder) } }
                }
                if (generation == requested && read != all) {
                    all = read
                    changed()
                }
            }
            val now = Instant.now()
            val asked = git.flatMap { (id, project) ->
                val (snapshot, plan) = project
                if (snapshot == null || plan == null) return@flatMap emptyList()
                threadViews(snapshot, plan, live, now).filter { it.state == ThreadState.IDLE }.mapNotNull { view ->
                    val key = id to view.record.task
                    val turn = snapshot.reports[view.record.task]?.at ?: view.record.started
                    if (known[key]?.due(turn, now) == false) null else key to BranchRead(turn, now, changedOrFalse(view.record))
                }
            }
            if (asked.isNotEmpty()) ApplicationManager.getApplication().invokeLater {
                val before = branches.mapValues { it.value.changed }
                branches = branches + asked
                if (branches.mapValues { it.value.changed } != before) changed()
            }
        }
    }

    /** [changed]; a worktree git cannot read shows no changes, and the reason is an IDE error. */
    private fun changedOrFalse(thread: ThreadRecord): Boolean = try {
        changed(thread)
    } catch (e: Exception) {
        thisLogger().error("Cannot read the changes of thread ${thread.task} in ${thread.cwd}", e)
        false
    }

    private class Prepared(
        val path: String, val folder: Folder, val task: PlanTask, val profile: Profile, val dir: Path, val live: Map<String, LiveSession>, val planPrompt: String, val briefs: Boolean,
    )

    /**
     * Starts the thread of [taskId] of the project of [folderId], or wakes the one that ended, as [threadStart] decides under
     * the project's lock; a refusal throws [IllegalArgumentException]. A start that fails is kept in the thread's record and
     * thrown; nothing retries it. Runs on when the caller gives up, so no job starts that the record does not know.
     */
    suspend fun start(folderId: String, taskId: String, request: ThreadRequest): ThreadRecord {
        val prepared = withContext(Dispatchers.EDT) { prepare(folderId, taskId, request) }
        return scope.async(Dispatchers.IO) {
            val goOn = handOver(folderId, request, prepared)
            try {
                // Before the lock, for which others wait only 5 s.
                files.thread(folderId, taskId)?.session?.let { session -> SessionProcesses.shared.free(session) { registry(prepared.profile)[session] } }
                startLocked(folderId, taskId, request, prepared)
            } finally {
                // Shows the job, or goes on by itself when none started.
                if (goOn != null) withContext(NonCancellable + Dispatchers.EDT) { goOn() }
            }
        }.await()
    }

    /**
     * A thread that ended may show in a session view here, whose idle claude would refuse the wake: it is given up first,
     * when nothing else stands in the way. Returns what lets the tab go on afterwards, null when there is nothing to give up.
     */
    private suspend fun handOver(folderId: String, request: ThreadRequest, prepared: Prepared): (() -> Unit)? {
        val snapshot = files.snapshot(folderId)
        val session = snapshot.threads.firstOrNull { it.task == prepared.task.id }?.session ?: return null
        val views = threadViews(snapshot, checkNotNull(prepared.folder.plan), prepared.live - session, Instant.now())
        if (threadStart(prepared.path, snapshot.project, prepared.task, views, request) !is ThreadStart.Wake) return null
        return withContext(Dispatchers.EDT) { SessionTerminals.getInstance().handOver(session) }
    }

    private fun registry(profile: Profile) = LiveSessionRegistry(profile.dir.resolve("sessions")).read()

    private suspend fun startLocked(folderId: String, taskId: String, request: ThreadRequest, prepared: Prepared): ThreadRecord {
        var wakes = false
        val record = files.locked(folderId) {
            val snapshot = files.snapshot(folderId)
            val now = Instant.now()
            // As it is now: a tab may have started a claude on the thread's session since the last refresh, or given it up.
            val live = prepared.live.filterValues { it.profile != prepared.profile.name } + registry(prepared.profile)
            val start = threadStart(prepared.path, snapshot.project, prepared.task, threadViews(snapshot, checkNotNull(prepared.folder.plan), live, now), request)
            when (start) {
                is ThreadStart.Refused -> throw IllegalArgumentException(start.reason)
                is ThreadStart.Wake -> start.thread.copy(started = now, stopped = false, error = null).also { wakes = true }
                is ThreadStart.New -> newRecord(prepared, start.failed, request, now)
            }.also { files.writeThread(folderId, it) }
        }
        return try {
            val job = if (wakes) wake(folderId, record, request, prepared) else launch(folderId, record, request, prepared)
            files.updateThread(folderId, taskId) { it.copy(job = job) }
        } catch (e: Exception) {
            files.updateThread(folderId, taskId) { it.copy(error = e.message?.ifBlank { null } ?: e.javaClass.name) }
            refresh()
            throw e
        }.also {
            thisLogger().info("Thread $taskId of project $folderId ${if (wakes) "woken" else "started"} as job ${it.job} in ${it.cwd}")
            withContext(Dispatchers.EDT) {
                sessions.updateFolders(ChangeSource.AUTO) { folders -> folders.editTask(taskId) { task -> task.copy(status = PlanStatus.IN_PROGRESS) } }
            }
            refresh()
        }
    }

    private fun prepare(folderId: String, taskId: String, request: ThreadRequest): Prepared {
        check(sessions.loaded) { "My Air is still reading the sessions; try again in a few seconds" }
        project(folderId)
        val folders = sessions.folders
        val folder = checkNotNull(folders.find(folderId))
        val task = requireNotNull(plan(folderId).tasks().firstOrNull { it.id == taskId }) { "no task '$taskId' in this plan" }
        val manager = PlanFiles.getInstance().store.read().byFolder[folderId]
        val dir = request.dir ?: folders.startFolder(folderId)?.startDir?.let(Path::of) ?: manager?.project
        requireNotNull(dir) { "neither the plan's folder nor one above it has a directory: give dir" }
        require(dir.isDirectory()) { "directory does not exist: $dir" }
        val briefs = MyAirSettings.getInstance().briefs
        val profile = ProfileStore.getInstance().byName(manager?.profile ?: DEFAULT_PROFILE)
        return Prepared(folders.pathOf(folderId), folder, task, profile, dir, sessions.live, planPrompt(folders, folder, task, briefs), briefs)
    }

    private fun newRecord(prepared: Prepared, failed: ThreadRecord?, request: ThreadRequest, now: Instant): ThreadRecord {
        val task = prepared.task
        if (failed?.worktree != null) {
            require(request.dir == null && request.base == null && request.branch == null) { "${task.id} has the worktree ${failed.worktree} already; dir, base and branch are for a new one" }
            return failed.copy(name = threadName(task), profile = prepared.profile.name, started = now, job = null, stopped = false, error = null)
        }
        return ThreadRecord(task.id, threadName(task), prepared.dir, now, profile = prepared.profile.name)
    }

    /** Makes the thread's worktree when it needs one, writes what its claude reads, and starts it; returns the job. */
    private fun launch(folderId: String, started: ThreadRecord, request: ThreadRequest, prepared: Prepared): String {
        val project = files.read(folderId)
        check(!project.paused) { "the project was paused meanwhile" }
        val thread = if (started.worktree != null) started else if (Git.root(started.dir) != null) {
            val repo = Git.repo(started.dir)
            val base = request.base ?: project.base ?: repo.default
            val branch = request.branch ?: threadBranch(prepared.task.id, prepared.task.title)
            val tree = createWorktree(repo, base, branch, started.task, emptyList())
            files.updateThread(folderId, started.task) { it.copy(worktree = tree, branch = branch, base = base) }
        } else {
            require(request.base == null && request.branch == null) { "${started.dir} is in no git repository, so a thread there has no base or branch" }
            started
        }
        val missing = project.addDirs.filterNot { Path.of(it).isDirectory() }
        require(missing.isEmpty()) { "added directories do not exist: ${missing.joinToString()}" }
        val dir = files.threadDir(folderId, thread.task)
        val prompt = dir.resolve("prompt.md")
        val settings = dir.resolve("settings.json")
        writeAtomically(prompt, appendedSystemPrompt(prepared.briefs, filing = false) + "\n\n" + prepared.planPrompt + threadPrompt(prepared.path, thread, files.notes(folderId), files.memoryDir(folderId)))
        writeAtomically(settings, checkNotNull(sessionSettingsJson(prepared.briefs, project.disabledMcpServers, reportHook(files.inbox(folderId), thread.task), acceptsMessages = true)))
        return Reviewers.start(thread.cwd, threadArgs(project, thread, request, prompt, settings), prepared.profile)
    }

    private fun wake(folderId: String, thread: ThreadRecord, request: ThreadRequest, prepared: Prepared): String {
        check(!files.read(folderId).paused) { "the project was paused meanwhile" }
        check(thread.cwd.isDirectory()) { "the directory of thread ${thread.task} is gone: ${thread.cwd}" }
        check(thread.profile == prepared.profile.name) { "thread ${thread.task} runs in profile ${thread.profile}, the coordinator in ${prepared.profile.name}" }
        val session = checkNotNull(thread.session)
        val job = Reviewers.start(thread.cwd, wakeArgs(session, request.prompt), prepared.profile)
        // A job is named after its session. Another name is a copy, which claude starts when the session runs already.
        if (!session.startsWith(job)) {
            stopJob(job, thread, prepared.profile)
            error("session $session of thread ${thread.task} runs already, unknown to My Air; the copy claude started was stopped")
        }
        return job
    }

    private fun stopJob(job: String, thread: ThreadRecord, profile: Profile) =
        runClaude(listOf(claudeExecutable().path, "stop", job), thread.cwd.takeIf { it.isDirectory() } ?: files.root, "", STOP_LIMIT, profileEnv(profile))

    /** Ends the thread of [taskId], which keeps its session, branch and worktree and can be woken. */
    suspend fun stop(folderId: String, taskId: String) {
        val (thread, job) = withContext(Dispatchers.EDT) { running(folderId, taskId) }
        end(folderId, thread, job)
    }

    /**
     * Ends the running threads [tasks] of the project of [folderId], whose folder may be deleted right after this returns: what
     * to end is read now. [failed] gets on the EDT what could not be ended.
     */
    fun stopNow(folderId: String, tasks: List<String>, failed: (String) -> Unit) {
        ThreadingAssertions.assertEventDispatchThread()
        val problems = ArrayList<String>()
        val found = tasks.mapNotNull { task -> try { running(folderId, task) } catch (e: IllegalArgumentException) { problems += "$task: ${e.message}"; null } }
        launch(failed) {
            for ((thread, job) in found) try {
                end(folderId, thread, job)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problems += "${thread.task}: ${e.message}"
            }
            check(problems.isEmpty()) { "Not every thread was stopped: ${problems.joinToString("; ")}" }
        }
    }

    /** Runs [block], as a click does; its failure's message goes to [failed] on the EDT. */
    fun launch(failed: (String) -> Unit, block: suspend ProjectsService.() -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                thisLogger().warn("A project's action failed", e)
                withContext(Dispatchers.EDT) { failed(e.message ?: e.toString()) }
            }
        }
    }

    /** The running thread of [taskId] and its job. EDT. */
    private fun running(folderId: String, taskId: String): Pair<ThreadRecord, String> {
        val view = requireNotNull(threads(folderId).firstOrNull { it.record.task == taskId }) { "task $taskId has no thread" }
        stopProblem(view)?.let { throw IllegalArgumentException(it) }
        return view.record to (sessions.live.ofThread(view.record)?.job ?: checkNotNull(view.record.job))
    }

    /** Why the thread of [view] cannot be stopped from here: it does not run, or the user runs its session in a tab or terminal of their own. */
    fun stopProblem(view: ThreadView): String? {
        val live = sessions.live.ofThread(view.record)
        return when {
            !view.runs -> "thread ${view.record.task} is not running"
            live != null && live.job == null -> "session ${view.record.session} of thread ${view.record.task} runs outside the background, as pid ${live.pid}: end it there"
            else -> null
        }
    }

    private suspend fun end(folderId: String, thread: ThreadRecord, job: String) {
        val taskId = thread.task
        scope.async(Dispatchers.IO) {
            // First, so an end noticed before claude returns is not taken for a failure.
            files.updateThread(folderId, taskId) { it.copy(stopped = true) }
            try {
                stopJob(job, thread, ProfileStore.getInstance().byName(thread.profile))
            } catch (e: Exception) {
                files.updateThread(folderId, taskId) { it.copy(stopped = false) }
                throw e
            } finally {
                refresh()
            }
        }.await()
    }

    /**
     * Applies [changes] to the project of [folderId]. What they name is checked first, so a wrong one leaves the project as it
     * was; pausing stops the threads that run.
     */
    suspend fun apply(folderId: String, changes: List<ProjectChange>) {
        val (running, tasks) = withContext(Dispatchers.EDT) { threads(folderId).filter { it.runs }.map { it.record.task } to project(folderId).threads.map { it.task } }
        val stops = changes.filterIsInstance<ProjectChange.StopThread>().map { it.task }
        stops.forEach {
            require(it in tasks) { "task $it has no thread" }
            require(it in running) { "thread $it is not running" }
        }
        val paused = withContext(Dispatchers.IO) {
            files.locked(folderId) {
                val known = files.memory(folderId).notes.map { it.name }.toMutableSet()
                for (change in changes) when (change) {
                    is ProjectChange.Remember -> known += change.note.name
                    is ProjectChange.Forget -> require(known.remove(change.name)) { "no note '${change.name}'" }
                    else -> {}
                }
                val before = files.read(folderId)
                val after = changes.filterIsInstance<ProjectChange.Settings>().fold(before) { p, change -> change.edit(p) }
                if (after != before) files.write(folderId, after)
                for (change in changes) when (change) {
                    is ProjectChange.Remember -> files.remember(folderId, change.note)
                    is ProjectChange.Forget -> files.forget(folderId, change.name)
                    else -> {}
                }
                after.paused && !before.paused
            }
        }
        refresh()
        // Each on its own: one that cannot be stopped leaves no other running.
        val problems = (if (paused) running else stops).distinct().mapNotNull { task ->
            try {
                stop(folderId, task)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "$task: ${e.message}"
            }
        }
        check(problems.isEmpty()) { "everything else is done, but not every thread was stopped: ${problems.joinToString("; ")}" }
    }

    /** Whether the branch of [thread] differs from its base, uncommitted changes included; false outside git and for a worktree gone. Runs git: off the EDT. */
    fun changed(thread: ThreadRecord): Boolean =
        thread.worktree != null && thread.worktree.isDirectory() && Git.state(thread.worktree, thread.base)?.changes?.isNotEmpty() == true

    private fun plan(folderId: String): Plan = checkNotNull(sessions.folders.find(folderId)?.plan) { "folder $folderId has no plan" }

    // A copy: a listener may unsubscribe while being called.
    private fun changed() = listeners.toList().forEach { it() }

    override fun dispose() {
        watcher.close()
    }

    companion object {
        private val STOP_LIMIT = Duration.ofSeconds(30)

        fun getInstance(): ProjectsService = ApplicationManager.getApplication().getService(ProjectsService::class.java)
    }
}

/** Creates the service with the first project, so threads are followed before any plan is opened. */
class ProjectsServiceStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        ApplicationManager.getApplication().invokeLater { ProjectsService.getInstance() }
    }
}
