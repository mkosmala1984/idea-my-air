package dev.myair.service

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
import dev.myair.store.PinStore
import dev.myair.store.Pins
import dev.myair.store.ProfileStore
import dev.myair.store.isDefault
import dev.myair.store.pinnedSessions
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.isRegularFile

/**
 * The one watcher over every profile's directory ([ProfileStore]) and `~/.my-air`, shared by every project: session
 * list, live statuses, the session each tab shows, and the user's folders. [sessions], [live], [folders] and the listeners are touched on the EDT only.
 */
@Service(Service.Level.APP)
class ClaudeSessionsService : Disposable {
    private val structure = StructureStore(Homes.myAir.resolve("structure.json"))
    private val desktop = DesktopSessionReader(Path.of(checkNotNull(System.getenv("LOCALAPPDATA")) { "LOCALAPPDATA is not set" }, "Claude-Data"))
    private val pinStore = PinStore(structure.file.resolveSibling("pins.json"))
    private val boardExecutor = AppExecutorUtil.createBoundedApplicationPoolExecutor("My Air taskbar board", 1)
    private val board = BoardWriter(structure.file.parent) { work ->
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
    private val index by lazy { SessionIndex(structure.file.parent.resolve("search.db")) }

    /** False until the first refresh lands; without a saved scan the first one reads every transcript and takes seconds. */
    var loaded = false
        private set

    /** What the last refresh read, compared whole to tell whether it changed. */
    private data class State(
        val sessions: List<ClaudeSession> = emptyList(), val live: Map<String, LiveSession> = emptyMap(), val pins: Pins = Pins(),
        val folders: SessionFolders = SessionFolders(), val foldersError: String? = null,
        val heads: Map<Path, Git.Head?> = emptyMap(), val unscanned: List<ClaudeSession> = emptyList(),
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
        // Nobody reads the Future, so an exception would vanish with it and freeze the list; log it as an IDE error instead.
        refresher.execute {
            if (disposed) return@execute
            val (scanned, current, unscanned, heads, diskSeen) = try {
                // With briefs turned off nothing downstream sees them: rows, tree, tooltips and the board.
                val briefs = MyAirSettings.getInstance().briefs
                val readers = currentReaders() ?: return@execute
                // Claude Desktop runs its sessions in the default profile.
                val byProfile = readers.scanners.mapValues { (profile, scanner) -> if (profile.isDefault) scanner.scan(desktop.read()) else scanner.scan() }
                val read = mergeSessions(byProfile).map { if (briefs) it else it.copy(brief = null) }
                indexConversations(read.mapNotNull { it.transcript })
                val current = mergeLive(readers.registries.mapValues { it.value.read() })
                val ids = read.mapTo(HashSet()) { it.id }
                // Together, so a new session in a worktree finds its project among the directories the others ran in.
                val (scanned, unscanned) = inProjects(read + unscannedSessions(read, current)).partition { it.id in ids }
                Read(scanned, current, unscanned, tabHeads(scanned + unscanned), board.readSeen())
            } catch (e: Throwable) {
                thisLogger().error("Claude session refresh failed", e)
                return@execute
            }
            ApplicationManager.getApplication().invokeLater {
                if (disposed) return@invokeLater
                // Read on the EDT, where updateFolders writes, so a read from before a drop cannot undo it; on its own,
                // so a broken structure.json does not hide the sessions.
                val (read, failure) = try {
                    structure.read() to null
                } catch (e: Exception) {
                    SessionFolders() to e
                }
                val error = failure?.let { "${it.javaClass.simpleName}: ${it.message}" }
                // Also read where updatePins writes, taking the cross-IDE file lock only when dismissals actually need pruning;
                // a broken pins.json is logged and falls back to the last known pins instead of freezing the service.
                val (pinned, pinsFailure) = try {
                    val currentPins = pinStore.read()
                    val result = if (currentPins.prune(scanned, current) != currentPins) pinStore.update { it.prune(scanned, current) } else currentPins
                    result to null
                } catch (e: Exception) {
                    state.pins to e
                }
                val nextPinsError = pinsFailure?.let { "${it.javaClass.simpleName}: ${it.message}" }
                if (pinsFailure != null && nextPinsError != pinsError) thisLogger().error("Cannot read ${pinStore.file}", pinsFailure)
                pinsError = nextPinsError
                // Before the check below: a session the user looked at changes the board and nothing else.
                val unreadChanged = updateBoard(scanned, current, effectiveSettled(scanned, pinned.settled, read), diskSeen)
                // On every refresh, changed or not: an idle detached session changes nothing, yet its time runs out.
                SessionTerminals.getInstance().retireIdle(
                    current, scanned.associateBy { it.id }, Instant.now(),
                    ScheduledRuns.getInstance().held(unread) + BotService.getInstance().held(unread),
                )
                val next = State(scanned, current, pinned, read, error, heads, unscanned)
                if (loaded && !unreadChanged && next == state) return@invokeLater
                if (failure != null && error != foldersError) thisLogger().error("Cannot read ${structure.file}", failure)
                loaded = true
                state = next
                retargetTabs()
                changed()
            }
        }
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
        val watched = listOf(structure.file.parent, board.seenStore.dir)
        return ProfileReaders(
            profiles,
            structure.file.parent,
            pluginJar(),
            watched,
            onError = { thisLogger().warn("Claude home watcher error", it) },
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
        unread = board.update(sessions, live, settled, diskSeen)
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

    private fun changed() = listeners.toList().forEach { it() }

    private data class Read(
        val scanned: List<ClaudeSession>,
        val live: Map<String, LiveSession>,
        val unscanned: List<ClaudeSession>,
        val heads: Map<Path, Git.Head?>,
        val diskSeen: Map<String, Long>,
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
        fun getInstance(): ClaudeSessionsService = ApplicationManager.getApplication().getService(ClaudeSessionsService::class.java)
    }
}

/**
 * The work trees the tabs' marks ([dev.myair.editor.tabMark]), the tree's work tree filter and its search by branch
 * compare, read from HEAD files: where every session started and works and its project lies, where every open tab
 * started, and every open project's base.
 */
private fun tabHeads(sessions: List<ClaudeSession>): Map<Path, Git.Head?> {
    val projects = ProjectManager.getInstance().openProjects.toList()
    val tabs = projects.flatMap { shownSessionFiles(FileEditorManager.getInstance(it)) } +
        SessionTerminals.getInstance().detached().map { it.second }
    val dirs = sessions.flatMap { listOf(it.cwd, it.workDir, it.project) } + tabs.flatMap { listOf(it.cwd, it.project) } + projects.map(::projectBase)
    return dirs.distinct().associateWith(Git::head)
}

/** The jar the plugin's classes come from. */
private fun pluginJar(): Path {
    // The plugin class loader defines classes without a code source location.
    val jar = Path.of(checkNotNull(PathManager.getJarPathForClass(ClaudeSessionScanner::class.java)) { "no jar for ${ClaudeSessionScanner::class.java}" })
    check(jar.isRegularFile()) { "plugin classes are not loaded from a jar: $jar" }
    return jar
}
