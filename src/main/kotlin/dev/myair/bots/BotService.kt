package dev.myair.bots

import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.util.Disposer
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.concurrency.ThreadingAssertions
import dev.myair.actions.Git
import dev.myair.actions.createWorktree
import dev.myair.actions.ownBranch
import dev.myair.actions.rememberBase
import dev.myair.botview.BotOpener
import dev.myair.claude.ClaudeHomeWatcher
import dev.myair.MyAirSettings
import dev.myair.editor.ClaudeSessionVirtualFile
import dev.myair.editor.SessionTerminals
import dev.myair.editor.projectBase
import dev.myair.folders.ChangeSource
import dev.myair.schedule.Verdict
import dev.myair.schedule.ideAlive
import dev.myair.schedule.pickProject
import dev.myair.service.ClaudeSessionsService
import dev.myair.store.BotConfig
import dev.myair.store.BotFiles
import dev.myair.store.BotTrigger
import dev.myair.store.Homes
import dev.myair.store.ProfileStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.isDirectory
import kotlin.time.Duration.Companion.seconds

/** Result of starting a manual bot run via [BotService.runNow]; [skippedReason] is non-null when gated out. */
data class StartedBotRun(
    val session: String?,
    val cwd: Path?,
    val project: Path?,
    val branch: String? = null,
    val skippedReason: String? = null,
)

/**
 * Every bot of `~/.my-air/bots/<folderId>/` (`bot.json`, `SOUL.md`, `MEMORY.md`, `runs/`):
 * - Owns reads and writes of `bot.json`, `SOUL.md`, and `MEMORY.md`, notifying listeners on the EDT.
 * - Runs a 30 s scheduler loop (mirroring `ScheduledRuns`) that evaluates enabled triggers, claims slots atomically
 *   across open IDEs, optionally creates an isolated git worktree off the EDT, and starts a detached interactive
 *   `claude` session with `SOUL.md` + `MEMORY.md` injected via `--append-system-prompt-file`.
 */
@Service(Service.Level.APP)
class BotService(private val scope: CoroutineScope) : Disposable {
    private val files = BotFiles(Homes.myAir.resolve("bots"))
    private val records = BotRunRecords(files.root, ZoneId.systemDefault())
    private val sessions = ClaudeSessionsService.getInstance()
    private val pid = ProcessHandle.current().pid()
    private val ideStart = ProcessHandle.current().info().startInstant().get()

    private var all: Map<String, Result<BotConfig>> = emptyMap()

    /** By folder id, only folders in the structure; a `bot.json` that cannot be read is a failure. */
    val bots: Map<String, Result<BotConfig>> get() = botsInStructure(all, sessions.folders)

    /** Folder ids of every `bot.json` on disk, readable or not: what `refuseKindPlacement` knows as bot folders. */
    val onDiskIds: Set<String> get() = all.keys

    private val listeners = ArrayList<() -> Unit>()
    private val reader = AppExecutorUtil.createBoundedApplicationPoolExecutor("My Air bots refresh", 1)
    @Volatile private var requested = 0

    /** This IDE's active bot-run virtual files by session id, while their process runs. */
    private val runFiles = ConcurrentHashMap<String, ClaudeSessionVirtualFile>()

    /** This IDE's bot-run sessions that have not written their first message yet. */
    private val pending = ConcurrentHashMap.newKeySet<String>()

    /** When a run here was last seen waiting for the user to trust its folder, which stops the time it has to start. */
    private val waited = ConcurrentHashMap<String, Instant>()

    /** Trigger context remembered per run session id so `SessionTerminals` includes it in `botRunPrompt`. */
    private val runContext = ConcurrentHashMap<String, Pair<String, BotTrigger?>>()

    /** Broken run files already notified once. */
    private val told = ConcurrentHashMap.newKeySet<String>()
    private var pruned: LocalDate? = null

    private val watcher: ClaudeHomeWatcher

    init {
        ThreadingAssertions.assertEventDispatchThread()
        files.root.createDirectories()
        all = files.readAll()
        watcher = ClaudeHomeWatcher(emptyList(), listOf(files.root)) { refresh() }
        sessions.subscribe(this) { refresh() }
        refresh()
        scope.launch {
            while (true) {
                try {
                    tick(Instant.now())
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    thisLogger().error("Bots scheduler tick failed", e)
                }
                delay(TICK)
            }
        }
    }

    /** The bot config of [folderId]; throws when missing or unreadable. */
    fun bot(folderId: String): BotConfig = requireNotNull(bots[folderId]) { "folder $folderId has no bot" }.getOrThrow()

    fun file(folderId: String): Path = files.file(folderId)
    fun soulFile(folderId: String): Path = files.soulFile(folderId)
    fun memoryFile(folderId: String): Path = files.memoryFile(folderId)

    fun readSoul(folderId: String): String = files.readSoul(folderId)
    fun readMemory(folderId: String): String = files.readMemory(folderId)

    fun writeSoul(folderId: String, content: String) {
        ThreadingAssertions.assertEventDispatchThread()
        require(folderId in bots) { "folder $folderId has no bot" }
        files.writeSoul(folderId, content)
        changed()
    }

    fun writeMemory(folderId: String, content: String) {
        ThreadingAssertions.assertEventDispatchThread()
        require(folderId in bots) { "folder $folderId has no bot" }
        files.writeMemory(folderId, content)
        changed()
    }

    fun runsOf(folderId: String): List<BotRunRecord> = records.ofBot(folderId)

    fun subscribe(parent: Disposable, listener: () -> Unit) {
        listeners += listener
        Disposer.register(parent) { listeners -= listener }
    }

    /** Applies [op] to the on-disk `bot.json` of [folderId], writes when changed, and notifies listeners. */
    fun update(folderId: String, op: (BotConfig) -> BotConfig): BotConfig {
        ThreadingAssertions.assertEventDispatchThread()
        require(folderId in bots) { "folder $folderId has no bot" }
        val before = files.read(folderId)
        val after = op(before)
        if (after == before) return before
        val stored = store(folderId, after)
        changed()
        return stored
    }

    /** Creates a new bot directory (`bot.json`, `SOUL.md`, `MEMORY.md`) for [folderId]; refuses if `bot.json` exists. */
    fun create(folderId: String, bot: BotConfig, soul: String, memory: String) {
        ThreadingAssertions.assertEventDispatchThread()
        require(!files.exists(folderId)) { "folder $folderId has a bot already" }
        files.writeSoul(folderId, soul)
        files.writeMemory(folderId, memory)
        store(folderId, bot)
        changed()
    }

    /** `/clear` and `/resume` give a process a new session id: follow bot manager switches. */
    fun moveManagers(switched: List<Pair<String, String>>) = switched.forEach { (from, to) ->
        managedBotFolder(bots, from)?.let { id ->
            update(id) { it.copy(manager = checkNotNull(it.manager).copy(session = to)) }
        }
    }

    /**
     * Held bot-run sessions that `SessionTerminals.retireIdle` must keep alive until seen (unread) or until the
     * 5-minute start deadline expires (pending).
     */
    fun held(unread: Set<String>): Set<String> = runFiles.keys.filterTo(HashSet()) { it in unread || it in pending }

    /**
     * Registers [sessionId] as a worker/run belonging to bot [folderId] (with optional [trigger]) before its process starts,
     * so [sessionPrompt] injects `SOUL.md` and `MEMORY.md`.
     */
    fun registerRunSession(sessionId: String, folderId: String, trigger: BotTrigger? = null) {
        runContext[sessionId] = folderId to trigger
    }

    /**
     * System prompt for a non-manager session running inside a bot folder (triggered run, worker, or ordinary session filed
     * in a bot folder); null for sessions outside bots or unreadable bots.
     */
    fun sessionPrompt(sessionId: String): String? {
        ThreadingAssertions.assertEventDispatchThread()
        val explicit = runContext[sessionId]
        val folderId = explicit?.first ?: run {
            val folders = sessions.folders
            val scanned = sessions.sessions.firstOrNull { it.id == sessionId }
            val place = scanned?.let(folders::placeOf) ?: folders.folderOf(sessionId)
            place?.takeIf { it in bots }
        } ?: return null
        val bot = bots[folderId]?.getOrNull() ?: return null
        if (bot.manager?.session == sessionId) return null
        val path = sessions.folders.pathOf(folderId)
        return botRunPrompt(folderId, path, explicit?.second, files.readSoul(folderId), files.readMemory(folderId))
    }

    /** Reads every `bot.json` off the EDT; callable from any thread. */
    fun refresh() = ApplicationManager.getApplication().invokeLater {
        val generation = ++requested
        reader.execute {
            if (generation != requested) return@execute
            val read = try {
                files.readAll()
            } catch (e: Throwable) {
                thisLogger().error("Bot refresh failed", e)
                return@execute
            }
            ApplicationManager.getApplication().invokeLater {
                if (generation != requested) return@invokeLater
                all = read
                changed()
            }
        }
    }

    /** Fires a manual run asynchronously (safe to call from Swing UI buttons); reports any error via notification. */
    fun launchRunNow(folderId: String, triggerId: String? = null, promptOverride: String? = null, checkGatekeeper: Boolean = false) {
        scope.launch {
            try {
                runNow(folderId, triggerId, promptOverride, checkGatekeeper)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.name
                withContext(Dispatchers.EDT) { notify("Bot run failed: $msg", folderId) }
            }
        }
    }

    /**
     * Runs [triggerId] (or an ad-hoc [promptOverride]) of bot [folderId] right now, creating a worktree off the EDT when
     * configured and launching a detached session in the bot's folder. By default manual runs bypass the trigger's
     * gatekeeper unless [checkGatekeeper] is true.
     */
    suspend fun runNow(
        folderId: String, triggerId: String? = null, promptOverride: String? = null, checkGatekeeper: Boolean = false,
    ): StartedBotRun {
        val (bot, trigger, prompt) = withContext(Dispatchers.EDT) {
            val b = bot(folderId)
            val t = triggerId?.let { b.trigger(it) }
            val p = promptOverride?.takeIf { it.isNotBlank() } ?: t?.prompt
                ?: throw IllegalArgumentException("provide either a trigger id or a non-blank prompt")
            Triple(b, t, p)
        }
        val now = Instant.now()
        return executeRun(
            folderId = folderId,
            bot = bot,
            triggerId = trigger?.id ?: "manual",
            triggerName = trigger?.name ?: "Manual run",
            trigger = trigger,
            prompt = prompt,
            slot = now,
            manual = true,
            now = now,
            checkGatekeeper = checkGatekeeper,
        ) ?: throw IllegalStateException("run was skipped or already claimed at this second; try again")
    }

    private suspend fun tick(now: Instant) {
        if (!withContext(Dispatchers.EDT) { sessions.loaded }) return
        val allRuns = withContext(Dispatchers.IO) { records.all() }
        withContext(Dispatchers.EDT) { checkActive(allRuns.filter { it.state == BotRunState.STARTED || it.state == BotRunState.STARTING && it.session !in begun }) }

        val currentBots = withContext(Dispatchers.EDT) { bots.mapNotNull { (id, r) -> r.getOrNull()?.let { id to it } } }
        if (withContext(Dispatchers.EDT) { openProjects().isNotEmpty() }) {
            val zoned = now.atZone(ZoneId.systemDefault())
            for ((folderId, bot) in currentBots) {
                if (!bot.enabled) continue
                for (trigger in bot.triggers) {
                    val slot = withContext(Dispatchers.IO) {
                        dueSlot(bot, trigger, zoned) { records.exists(folderId, trigger.id, it.toInstant()) }
                    } ?: continue
                    runCatching {
                        executeRun(
                            folderId = folderId,
                            bot = bot,
                            triggerId = trigger.id,
                            triggerName = trigger.name,
                            trigger = trigger,
                            prompt = trigger.prompt,
                            slot = slot.toInstant(),
                            manual = false,
                            now = now,
                        )
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        thisLogger().error("Bot $folderId trigger ${trigger.id} execution failed", e)
                    }
                }
            }
        }

        val failed = withContext(Dispatchers.IO) { records.all().filter { it.ide == pid && it.state == BotRunState.FAILED && !it.notified } }
        val broken = records.broken().map { (file, error) -> "Bot run record $file is broken: $error" }
        withContext(Dispatchers.EDT) {
            for (record in failed) {
                val botName = sessions.folders.find(record.botId)?.name ?: record.botId
                notify("Bot \"$botName\" (${record.triggerName}) failed: ${record.error}", record.botId)
                records.update(record.copy(notified = true))
            }
            broken.filter(told::add).forEach { notify(it, null) }
        }

        val today = now.atZone(ZoneId.systemDefault()).toLocalDate()
        if (pruned != today) withContext(Dispatchers.IO) { records.prune(now) }.also { pruned = today }
    }

    /**
     * The sessions [executeRun] took on here. It settles their start itself, which may take longer than a tick (a worktree,
     * a gatekeeper), so their records are not judged while they say [BotRunState.STARTING].
     */
    private val begun: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun checkActive(active: List<BotRunRecord>) {
        val terminals = SessionTerminals.getInstance()
        val written = sessions.withTranscript()
        runFiles.entries.removeIf { !terminals.runs(it.value) }
        var updatedAny = false
        for (record in active) {
            val own = record.ide == pid && record.ideStart == ideStart
            val file = runFiles[record.session]
            // Nothing starts before the user trusts the folder, so the time to start counts from the answer.
            if (file != null && terminals.waitsForTrust(file)) {
                waited[record.session] = Instant.now()
                continue
            }
            val since = waited[record.session]?.let { record.copy(startedAt = it) } ?: record
            val verdict = botVerdict(since, own, ideAlive(record.ide, record.ideStart), record.session in written, file != null, sessions.readAt) ?: continue
            pending.remove(record.session)
            waited.remove(record.session)
            when (verdict) {
                Verdict.Ran -> records.update(record.copy(state = BotRunState.RAN))
                is Verdict.Failed -> {
                    if (verdict.close && file != null) terminals.close(file)
                    records.update(record.copy(ide = pid, ideStart = ideStart, state = BotRunState.FAILED, error = verdict.reason))
                }
            }
            updatedAny = true
        }
        if (updatedAny) changed()
    }

    private suspend fun executeRun(
        folderId: String,
        bot: BotConfig,
        triggerId: String,
        triggerName: String,
        trigger: BotTrigger?,
        prompt: String,
        slot: Instant,
        manual: Boolean,
        now: Instant,
        checkGatekeeper: Boolean = !manual,
    ): StartedBotRun? {
        val sessionId = UUID.randomUUID().toString().also(begun::add)
        val initial = BotRunRecord(folderId, triggerId, triggerName, slot, manual, pid, ideStart, sessionId, BotRunState.STARTING, null, false, now)

        val blocked = !manual && withContext(Dispatchers.IO) {
            val prev = records.ofTrigger(folderId, triggerId).firstOrNull { it.state != BotRunState.SKIPPED && it.state != BotRunState.GATE_SKIPPED }
            prev?.let { p -> withContext(Dispatchers.EDT) { botRunBlocksNext(sessions.live[p.session]?.status) } } == true
        }
        if (blocked) {
            val skipped = initial.copy(state = BotRunState.SKIPPED, error = PREVIOUS_RUNNING)
            val claimed = withContext(Dispatchers.IO) { records.claim(skipped) }
            if (claimed) withContext(Dispatchers.EDT) { changed() }
            return null
        }

        val claimed = withContext(Dispatchers.IO) { records.claim(initial) }
        if (!claimed) return null

        return try {
            val prep = withContext(Dispatchers.EDT) {
                val projects = openProjects()
                val folderStart = sessions.folders.startFolder(folderId)?.startDir?.let(Path::of)
                val baseDir = bot.dir?.let(Path::of) ?: folderStart ?: projects.firstOrNull()?.let(::projectBase)
                val project = baseDir?.let { pickProject(it, projects.map(::projectBase)) }?.let(projects::get)
                val claude = PathEnvironmentVariableUtil.findExecutableInPathOnAnyOS("claude") != null
                val profile = ProfileStore.getInstance().find(bot.profile)
                val folderExists = sessions.folders.find(folderId) != null
                val folderName = sessions.folders.find(folderId)?.name ?: "Bot"
                val folderPath = if (folderExists) sessions.folders.pathOf(folderId) else folderName
                val error = when {
                    baseDir == null || project == null -> "no IDE project open"
                    !baseDir.isDirectory() -> "directory missing: $baseDir"
                    bot.addDirs.any { !Path.of(it).isDirectory() } -> "added directory missing: ${bot.addDirs.filterNot { Path.of(it).isDirectory() }.joinToString()}"
                    !folderExists -> "bot folder deleted"
                    !claude -> "claude not found on PATH"
                    profile == null -> "profile ${bot.profile} is no longer listed"
                    else -> null
                }
                Prep(project, baseDir, profile, folderName, folderPath, error)
            }
            if (prep.error != null) {
                withContext(Dispatchers.IO) { records.update(initial.copy(state = BotRunState.FAILED, error = prep.error)) }
                withContext(Dispatchers.EDT) { changed() }
                if (manual) throw IllegalStateException(prep.error)
                return null
            }

            val baseDir = checkNotNull(prep.baseDir)
            var effectivePrompt = prompt
            val gatekeeper = trigger?.gatekeeper
            if (checkGatekeeper && gatekeeper != null) {
                val decision = withContext(Dispatchers.IO) {
                    evaluateGatekeeper(gatekeeper, prep.folderPath, trigger, files.readMemory(folderId), baseDir, checkNotNull(prep.profile))
                }
                when (decision) {
                    is GateDecision.Skip -> {
                        withContext(Dispatchers.IO) { records.update(initial.copy(state = BotRunState.GATE_SKIPPED, error = decision.reason)) }
                        withContext(Dispatchers.EDT) { changed() }
                        thisLogger().info("Bot $folderId trigger $triggerId skipped by gatekeeper: ${decision.reason}")
                        return if (manual) StartedBotRun(null, null, null, skippedReason = decision.reason) else null
                    }
                    is GateDecision.Error -> {
                        val msg = "gatekeeper: ${decision.reason}"
                        withContext(Dispatchers.IO) { records.update(initial.copy(state = BotRunState.FAILED, error = msg)) }
                        withContext(Dispatchers.EDT) { changed() }
                        if (manual) throw IllegalStateException(msg)
                        return null
                    }
                    is GateDecision.Run -> {
                        effectivePrompt = promptWithGateContext(prompt, decision)
                    }
                }
            }

            val useWorktree = bot.usesWorktree(trigger)
            var cwd = baseDir
            var branch: String? = null
            if (useWorktree) {
                val (repo, chosenBase, wtPath) = withContext(Dispatchers.IO) {
                    val repo = Git.repo(baseDir)
                    val targetBase = bot.baseFor(trigger) ?: repo.default
                    // Its own branch whoever holds the base: a run nobody watches must not commit to the base itself.
                    val wt = createWorktree(repo, targetBase, ownBranch(targetBase, LocalDate.now(), sessionId), sessionId, emptyList())
                    Triple(repo, targetBase, wt)
                }
                cwd = wtPath
                branch = withContext(Dispatchers.IO) { Git.head(wtPath)?.branch }
                withContext(Dispatchers.EDT) { rememberBase(repo, chosenBase) }
            }

            withContext(Dispatchers.EDT) {
                registerRunSession(sessionId, folderId, trigger)
                sessions.seenStore.mark(sessionId, now.toEpochMilli())
                sessions.updateFolders(ChangeSource.AUTO) { it.assign(sessionId, folderId) }
                val title = "${prep.folderName}: $triggerName"
                val file = ClaudeSessionVirtualFile(
                    sessionId = sessionId,
                    cwd = cwd,
                    project = baseDir,
                    profile = checkNotNull(prep.profile),
                    title = title,
                    claudeArgs = bot.claudeArgs(sessionId, effectivePrompt),
                    disabledMcpServers = bot.disabledMcpServers,
                    look = MyAirSettings.getInstance().sessionLook,
                )
                SessionTerminals.getInstance().startDetached(file, checkNotNull(prep.project))
                runFiles[sessionId] = file
                pending.add(sessionId)
            }
            val started = initial.copy(
                state = BotRunState.STARTED,
                worktree = if (useWorktree) cwd.toString() else null,
                branch = branch,
            )
            withContext(Dispatchers.IO) { records.update(started) }
            withContext(Dispatchers.EDT) { changed() }
            thisLogger().info("Bot $folderId trigger $triggerId runs as session $sessionId in $cwd")
            StartedBotRun(sessionId, cwd, baseDir, branch)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            thisLogger().error("Bot $folderId trigger $triggerId did not start", e)
            withContext(Dispatchers.IO) {
                records.update(initial.copy(state = BotRunState.FAILED, error = e.message ?: e.javaClass.name))
            }
            withContext(Dispatchers.EDT) { changed() }
            if (manual) throw e
            null
        }
    }

    private data class Prep(
        val project: Project?,
        val baseDir: Path?,
        val profile: dev.myair.store.Profile?,
        val folderName: String,
        val folderPath: String,
        val error: String?,
    )

    private fun openProjects() = ProjectManager.getInstance().openProjects.filterNot { it.isDefault }

    private fun store(folderId: String, bot: BotConfig): BotConfig {
        val stored = files.write(folderId, bot)
        requested++
        all = all + (folderId to Result.success(stored))
        return stored
    }

    private fun changed() = listeners.toList().forEach { it() }

    private fun notify(text: String, folderId: String?) {
        val notification = NotificationGroupManager.getInstance().getNotificationGroup("My Air Bots")
            .createNotification(text, NotificationType.ERROR)
        if (folderId != null && folderId in bots) {
            notification.addAction(NotificationAction.createSimpleExpiring("Open Bot") {
                openProjects().firstOrNull()?.let { BotOpener.open(it, folderId) }
            })
        }
        notification.notify(null)
    }

    override fun dispose() {
        watcher.close()
    }

    companion object {
        private val TICK = 30.seconds
        const val PREVIOUS_RUNNING = "previous run still running"
        fun getInstance(): BotService = ApplicationManager.getApplication().getService(BotService::class.java)
    }
}

/** Creates [BotService] when the first project opens so triggers run and structure writes know bot folders immediately. */
class BotServiceStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        ApplicationManager.getApplication().invokeLater { BotService.getInstance() }
    }
}
