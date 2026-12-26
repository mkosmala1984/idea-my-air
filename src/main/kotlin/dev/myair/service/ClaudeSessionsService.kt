package dev.myair.service

import dev.myair.store.PlanManagers
import dev.myair.planview.FolderMarks
import dev.myair.schedule.ScheduledRuns
import dev.myair.store.Homes
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.util.Disposer
import dev.myair.MyAirSettings
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.ProjectManager
import dev.myair.actions.Git
import dev.myair.planview.PlanFiles
import dev.myair.projects.ProjectsService
import dev.myair.planview.shownSessionFiles
import dev.myair.bots.BotService
import dev.myair.review.ReviewService
import dev.myair.canvas.CanvasService
import dev.myair.folders.refuseKindPlacement
import dev.myair.editor.SessionTerminals
import java.time.Instant
import dev.myair.editor.projectBase
import com.intellij.util.concurrency.AppExecutorUtil
import dev.myair.claude.ClaudeSession
import dev.myair.claude.ClaudeSessionScanner
import dev.myair.claude.DesktopSessionReader
import dev.myair.claude.LiveSession
import dev.myair.folders.ChangeSource
import dev.myair.folders.SessionFolders
import dev.myair.folders.StructureHistory
import dev.myair.folders.StructureStore
import dev.myair.search.SessionIndex
import dev.myair.store.OnProblem
import dev.myair.store.PinStore
import dev.myair.store.Pins
import dev.myair.store.ProfileStore
import dev.myair.store.SessionSettingsStore
import dev.myair.store.isDefault
import dev.myair.store.pinnedSessions
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.isRegularFile
import kotlin.io.path.nameWithoutExtension

/**
 * The one watcher over every profile's directory ([ProfileStore]) and `~/.my-air`, shared by every project: session
 * list, live statuses, the session each tab shows, and the user's folders. [sessions], [live], [folders] and the listeners are touched on the EDT only.
 */
@Service(Service.Level.APP)
class ClaudeSessionsService : Disposable {
    private val structure = StructureStore(Homes.myAir.resolve("structure.json"))
    private val desktop = DesktopSessionReader(Path.of(checkNotNull(System.getenv("LOCALAPPDATA")) { "LOCALAPPDATA is not set" }, "Claude-Data"), ::report)
    private val pinStore = PinStore(structure.file.resolveSibling("pins.json"))
    private val boardExecutor = AppExecutorUtil.createBoundedApplicationPoolExecutor("My Air taskbar board", 1)
    private val board = BoardWriter(structure.file.parent, ::report) { work ->
        if (disposed) return@BoardWriter
        boardExecutor.execute {
            if (disposed) return@execute
            try {
                work()
            } catch (e: Throwable) {
                thisLogger().error("Taskbar board write failed", e)
            }
        }
    }

    /** When the user last looked at each session (`~/.my-air/seen`). */
    val seenStore get() = board.seenStore

    /** Opened on first use, off the EDT: creating the file loads sqlite's native library. */
    private val index by lazy { SessionIndex(structure.file.parent.resolve("search.db"), ::report) }

    /** False until the first refresh lands; without a saved scan the first one reads every transcript and takes seconds. */
    var loaded = false
        private set

    /** Why the last refresh failed, while everything here is as the one before it read; null when it did not. */
    var refreshError: String? = null
        private set

    /** When the refresh shown now began to read: what happened later, [sessions] and [live] may not say yet. */
    var readAt: Instant = Instant.EPOCH
        private set

    /** What the last refresh read, compared whole to tell whether it changed. */
    private data class State(
        val sessions: List<ClaudeSession> = emptyList(), val live: Map<String, LiveSession> = emptyMap(), val pins: Pins = Pins(),
        val folders: SessionFolders = SessionFolders(), val foldersError: String? = null,
        val heads: Map<Path, Git.Head?> = emptyMap(), val unscanned: List<ClaudeSession> = emptyList(),
        val broken: Map<Path, String> = emptyMap(), val planManagers: PlanManagers = PlanManagers(),
    )

    private var state = State()

    val sessions get() = state.sessions

    /** [sessions] and the running ones without a transcript yet ([unscannedSessions]), newest first, for the session lists. */
    val listed get() = withUnscanned(state.sessions, state.unscanned)

    /** Session id to its running `claude` process; a session absent here has no process. */
    val live get() = state.live

    val folders get() = state.folders

    /** The work tree of every session's cwd, work dir and project, of every open tab's and of every open project's base. */
    val heads get() = state.heads

    /** The branch checked out where [session] works now; null outside a repository, on a detached HEAD, or if [session] predates [heads]. */
    fun branchOf(session: ClaudeSession): String? = heads[session.workDir]?.branch

    /** Why `structure.json` could not be read; Folders mode shows it instead of the tree and allows no changes meanwhile. */
    val foldersError get() = state.foldersError

    /** The transcripts that cannot be read, with why; their sessions are as they were read before, or missing from [sessions]. */
    val broken get() = state.broken

    /** The ids of the sessions that wrote a transcript, readable or not. */
    fun withTranscript(): Set<String> = sessions.mapTo(HashSet()) { it.id }.apply { broken.keys.mapTo(this) { it.nameWithoutExtension } }

    /** Running idle sessions with a message the user has not seen, as the taskbar's "Unread" group lists them. */
    var unread = emptySet<String>()
        private set

    /** Pinned and dismissed sessions; see [pinnedSessions] for what the list shows. */
    val pins get() = state.pins

    val structureFile: Path get() = structure.file

    val history: StructureHistory get() = structure.history

    val planFiles: dev.myair.folders.PlanFilesStore get() = structure.plans

    /** Counts the times the conversation index changed, so a search over it can tell its result is out of date. */
    var indexGeneration = 0
        private set

    /** Counts the times linked worktrees were modified by plugin actions, so open views rescan them. */
    var worktreeGeneration = 0
        private set

    /** Called on the EDT after worktrees are created or removed so open views (e.g. Dashboard) rescan them. */
    fun notifyWorktreesChanged() {
        worktreeGeneration++
        changed()
    }

    private val listeners = ArrayList<() -> Unit>()

    /** One refresh at a time, so an older result never lands after a newer one. */
    private val refresher = AppExecutorUtil.createBoundedApplicationPoolExecutor("Claude sessions refresh", 1)

    /** A refresh waits for [refresher]; it reads all that changes until it begins, so asking again adds nothing. */
    private val asked = AtomicBoolean()

    /** The latest result waiting for the EDT; behind a modal dialog, which holds it up, each refresh replaces the one before. */
    private val landing = AtomicReference<Result<Read>?>()

    /** The problems already logged: a refresh meets the same ones every time. */
    private val reported = ConcurrentHashMap.newKeySet<String>()

    /** Indexing apart from refreshing: the first run reads every transcript. [toIndex] is the latest list, so refreshes during a run queue up as one. */
    private val indexer = AppExecutorUtil.createBoundedApplicationPoolExecutor("Claude sessions index", 1)
    private val toIndex = AtomicReference<List<Path>>()

    /** Last error reported for `pins.json`, so repeated refreshes do not spam the IDE error log. */
    private var pinsError: String? = null

    /** The readers of the profiles the last refresh read; guarded by [readersLock] across refresh and [dispose]. */
    private val readersLock = Any()
    @Volatile
    private var disposed = false
    @Volatile
    private var readers: ProfileReaders? = null

    // File events drive refreshes; the 60 s rescan covers events the OS dropped, as Air's REREAD_INTERVAL does.
    private val safetyNet = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay(::refresh, 60, 60, TimeUnit.SECONDS)

    init {
        refresh()
        // Scheduled tasks run while sessions are tracked.
        ScheduledRuns.getInstance()
    }

    /** Calls [listener] on the EDT after every change, until [parent] is disposed. */
    fun subscribe(parent: Disposable, listener: () -> Unit) {
        listeners += listener
        Disposer.register(parent) { listeners -= listener }
    }

    fun refresh() {
        if (!asked.compareAndSet(false, true)) return
        refresher.execute {
            // Before anything is read: what changes from here on asks for another.
            asked.set(false)
            if (disposed) return@execute
            // Nobody reads the Future, so an exception would vanish with it.
            val result = runCatching { read() ?: return@execute }.onFailure(::refreshFailed)
            if (landing.getAndSet(result) == null) ApplicationManager.getApplication().invokeLater {
                val latest = checkNotNull(landing.getAndSet(null)) { "nothing to land" }
                if (disposed) return@invokeLater
                latest.mapCatching(::land).onFailure { e ->
                    refreshFailed(e)
                    refused(e)
                }
            }
        }
    }

    /** Reads everything a refresh shows but folders and pins ([land]); null once disposed. */
    private fun read(): Read? {
        val began = Instant.now()
        // With briefs turned off nothing downstream sees them: rows, tree, tooltips and the board.
        val briefs = MyAirSettings.getInstance().briefs
        val readers = currentReaders() ?: return null
        // Claude Desktop runs its sessions in the default profile.
        val byProfile = readers.scanners.mapValues { (profile, scanner) -> if (profile.isDefault) scanner.scan(desktop.read()) else scanner.scan() }
        val sessions = mergeSessions(byProfile).map { if (briefs) it else it.copy(brief = null) }
        indexConversations(sessions.mapNotNull { it.transcript })
        // A process that has the session after all counts more than the question whether to start one.
        val live = ApplicationManager.getApplication().getServiceIfCreated(SessionTerminals::class.java)?.waitingForTrust().orEmpty() +
            mergeLive(readers.registries.mapValues { it.value.read() })
        val ids = sessions.mapTo(HashSet()) { it.id }
        // Together, so a new session in a worktree finds its project among the directories the others ran in.
        val (scanned, unscanned) = inProjects(sessions + unscannedSessions(sessions, live), ::report).partition { it.id in ids }
        val broken = readers.scanners.values.flatMap { it.broken.entries }.associate { it.key to it.value }
        // On its own, as structure.json: an unreadable one hides no session, it only leaves the managers' icons as they were.
        val planManagers = runCatching { PlanFiles.getInstance().store.read() }
            .onFailure { report("Cannot read ${PlanFiles.getInstance().store.file}: ${described(it)}", it) }.getOrNull()
        return Read(began, scanned, live, unscanned, tabHeads(scanned + unscanned, ::report), board.readSeen(), broken, planManagers)
    }

    /** Shows what a refresh read, on the EDT. */
    private fun land(result: Read) {
        val (began, scanned, current, unscanned, heads, diskSeen, broken, planManagers) = result
        // Read on the EDT, where updateFolders writes, so a read from before a drop cannot undo it; on its own,
        // so a broken structure.json does not hide the sessions.
        val (read, failure) = try {
            structure.read() to null
        } catch (e: Exception) {
            SessionFolders() to e
        }
        val error = failure?.let(::described)
        // Also read where updatePins writes, taking the cross-IDE file lock only when dismissals actually need pruning;
        // a broken pins.json is logged and falls back to the last known pins instead of freezing the service.
        val (pinned, pinsFailure) = try {
            val currentPins = pinStore.read()
            val pruned = if (currentPins.prune(scanned, current) != currentPins) pinStore.update { it.prune(scanned, current) } else currentPins
            pruned to null
        } catch (e: Exception) {
            state.pins to e
        }
        val nextPinsError = pinsFailure?.let(::described)
        if (pinsFailure != null && nextPinsError != pinsError) thisLogger().error("Cannot read ${pinStore.file}", pinsFailure)
        pinsError = nextPinsError
        // Before the check below: a session the user looked at changes the board and nothing else.
        val unreadChanged = updateBoard(scanned, current, effectiveSettled(scanned, pinned.settled, read), diskSeen)
        // On every refresh, changed or not: an idle detached session changes nothing, yet its time runs out.
        SessionTerminals.getInstance().retireIdle(
            current, scanned.associateBy { it.id }, Instant.now(),
            ScheduledRuns.getInstance().held(unread) + BotService.getInstance().held(unread) + ProjectsService.getInstance().held(unread),
        )
        val next = State(scanned, current, pinned, read, error, heads, unscanned, broken, planManagers ?: state.planManagers)
        val recovered = refreshError != null
        refreshError = null
        readAt = began
        if (loaded && !unreadChanged && !recovered && next == state) return
        if (failure != null && error != foldersError) thisLogger().error("Cannot read ${structure.file}", failure)
        loaded = true
        state = next
        retargetTabs()
        changed()
    }

    /** Tells the panels that a refresh failed with [e], so what they show stays as the last one read it. */
    private fun refused(e: Throwable) {
        val error = described(e)
        if (error == refreshError) return
        refreshError = error
        changed()
    }

    private fun refreshFailed(e: Throwable) = report("Claude session refresh failed: ${described(e)}", e)

    private fun described(e: Throwable) = "${e.javaClass.simpleName}: ${e.message}"

    /** Logs [problem] once, as an IDE error; past the first few, as when a new `claude` writes another format everywhere, as a warning. */
    private fun report(problem: String, e: Throwable) {
        if (!reported.add(problem)) return
        if (reported.size <= REPORTED_AS_ERRORS) thisLogger().error(problem, e) else thisLogger().warn(problem, e)
    }

    /**
     * The readers of the profiles listed now, built again when the list changed: the old watcher closed and its scanners
     * saved first, so the new ones load what they read. `~/.my-air` is watched, so an edit of `profiles.json` refreshes.
     */
    private fun currentReaders(): ProfileReaders? = synchronized(readersLock) {
        if (disposed) return null
        val profiles = ProfileStore.getInstance().all()
        readers?.takeIf { it.profiles == profiles }?.let { return it }
        profiles.forEach(::requireProfileDirs)
        readers?.close()
        readers = null
        return ProfileReaders(
            profiles,
            structure.file.parent,
            pluginJar(),
            onError = { thisLogger().warn("Claude home watcher error", it) },
            onProblem = ::report,
        ) { refresh() }.also { readers = it }
    }

    /** The directory of the listed profile [name]; throws when no profile has that name. */
    fun profileHome(name: String): Path = ProfileStore.getInstance().byName(name).dir

    private fun indexConversations(transcripts: List<Path>) {
        if (disposed) return
        toIndex.set(transcripts)
        indexer.execute {
            if (disposed) return@execute
            val wanted = toIndex.getAndSet(null) ?: return@execute
            val wrote = try {
                index.update(wanted)
            } catch (e: Throwable) {
                thisLogger().error("Conversation index update failed", e)
                return@execute
            }
            if (wrote) ApplicationManager.getApplication().invokeLater {
                if (disposed) return@invokeLater
                indexGeneration++
                changed()
            }
        }
    }

    /**
     * The transcripts with a message holding every word of [query], each with the text around the match ([SessionIndex.search]).
     * Off the EDT. Covers what has been indexed so far; [indexGeneration] changes as more is.
     */
    fun searchContent(query: String): Map<Path, String> = index.search(query)

    /** Called on the EDT when the user may look at a session: a tab selected, the IDE window activated. */
    fun lookedAt() {
        if (!loaded) return
        if (!updateBoard(sessions, live, effectiveSettled(sessions, pins.settled, folders))) return
        retargetTabs()
        changed()
    }

    private fun effectiveSettled(sessions: List<ClaudeSession>, settled: Set<String>, folders: SessionFolders): Set<String> =
        settled + sessions.filter(folders::inSettledPlan).map { it.id }

    /** Writes the board ([BoardWriter.update]); returns whether [unread] changed. */
    private fun updateBoard(
        sessions: List<ClaudeSession>,
        live: Map<String, LiveSession>,
        settled: Set<String>,
        diskSeen: Map<String, Long>? = null,
    ): Boolean {
        val before = unread
        unread = board.update(sessions, live, settled, diskSeen, quiet = ProjectsService.getInstance().quiet(live))
        return unread != before
    }

    /**
     * Applies [op] to the folders as they are on disk now and shows the result in every panel of this IDE; a result that
     * puts a plan, review or canvas folder where the kind rules forbid it throws ([refuseKindPlacement], over the review and
     * canvas folders on disk), whoever wrote it.
     */
    fun updateFolders(source: ChangeSource, op: (SessionFolders) -> SessionFolders) {
        check(foldersError == null) { "folders cannot change while ${structure.file} is unreadable: $foldersError" }
        val reviews = ReviewService.getInstance().onDiskIds
        val canvases = CanvasService.getInstance().onDiskIds
        val bots = BotService.getInstance().onDiskIds
        state = state.copy(folders = structure.update(source) { before -> op(before).also { refuseKindPlacement(before, it, reviews, canvases, bots = bots) } })
        if (updateBoard(sessions, live, effectiveSettled(sessions, pins.settled, folders))) retargetTabs()
        changed()
    }

    /** Applies [op] to the pins as they are on disk now and shows the result in every panel of this IDE. */
    fun updatePins(op: (Pins) -> Pins) {
        state = state.copy(pins = pinStore.update(op))
        // Settling a session takes it out of the flyout's "Recent" group.
        if (updateBoard(sessions, live, effectiveSettled(sessions, pins.settled, folders))) retargetTabs()
        changed()
    }

    private fun changed() {
        FolderMarks.refresh(this, state.planManagers)
        listeners.toList().forEach { it() }
    }

    private data class Read(
        val began: Instant,
        val scanned: List<ClaudeSession>,
        val live: Map<String, LiveSession>,
        val unscanned: List<ClaudeSession>,
        val heads: Map<Path, Git.Head?>,
        val diskSeen: Map<String, Long>,
        val broken: Map<Path, String>,
        val planManagers: PlanManagers?,
    )

    private fun retargetTabs() {
        val titles = sessions.associate { it.id to it.title }
        val switched = retargetOpenTabs(live, titles, unread, sessions.associate { it.id to it.workDir }, state.heads)
        // A plan's manager follows its tab, so the next open resumes what the tab showed last.
        if (switched.isNotEmpty()) {
            PlanFiles.getInstance().store.update { switched.fold(it) { managers, (from, to) -> managers.moveSession(from, to) } }
        }
        if (switched.isNotEmpty() && foldersError == null) {
            updateFolders(ChangeSource.AUTO) { switched.fold(it) { folders, (from, to) -> folders.carryOver(from, to, titles.keys) } }
        }
        switched.forEach { (from, to) -> SessionSettingsStore.getInstance().carryOver(from, to) }
        // After carryOver, which a failing review write must not skip.
        if (switched.isNotEmpty()) ReviewService.getInstance().moveManagers(switched)
        if (switched.isNotEmpty()) CanvasService.getInstance().moveManagers(switched)
        if (switched.isNotEmpty()) BotService.getInstance().moveManagers(switched)
    }

    override fun dispose() {
        safetyNet.cancel(false)
        synchronized(readersLock) {
            disposed = true
            readers?.close()
            readers = null
        }
    }

    companion object {
        /** How many different problems of a run are IDE errors, which the status bar shows. */
        private const val REPORTED_AS_ERRORS = 10

        fun getInstance(): ClaudeSessionsService = ApplicationManager.getApplication().getService(ClaudeSessionsService::class.java)
    }
}

/**
 * The work trees the tabs' marks ([dev.myair.editor.tabMark]), the tree's work tree filter and its search by branch
 * compare, read from HEAD files: where every session started and works and its project lies, where every open tab
 * started, and every open project's base. A directory whose HEAD cannot be read has none ([onProblem] is told).
 */
private fun tabHeads(sessions: List<ClaudeSession>, onProblem: OnProblem): Map<Path, Git.Head?> {
    val projects = ProjectManager.getInstance().openProjects.toList()
    val tabs = projects.flatMap { shownSessionFiles(FileEditorManager.getInstance(it)) } +
        SessionTerminals.getInstance().detached().map { it.second }
    val dirs = sessions.flatMap { listOf(it.cwd, it.workDir, it.project) } + tabs.flatMap { listOf(it.cwd, it.project) } + projects.map(::projectBase)
    return dirs.distinct().associateWith { dir ->
        try {
            Git.head(dir)
        } catch (e: Exception) {
            onProblem("Cannot read the branch checked out in $dir", e)
            null
        }
    }
}

/** The jar the plugin's classes come from. */
private fun pluginJar(): Path {
    // The plugin class loader defines classes without a code source location.
    val jar = Path.of(checkNotNull(PathManager.getJarPathForClass(ClaudeSessionScanner::class.java)) { "no jar for ${ClaudeSessionScanner::class.java}" })
    check(jar.isRegularFile()) { "plugin classes are not loaded from a jar: $jar" }
    return jar
}
