package dev.myair.remote

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.startup.ProjectActivity
import dev.myair.MyAirSettings
import dev.myair.actions.FileChange
import dev.myair.actions.Git
import dev.myair.actions.GitFailure
import dev.myair.actions.createWorktree
import dev.myair.actions.lineCount
import dev.myair.actions.rememberBase
import dev.myair.actions.runningDirs
import dev.myair.claude.ClaudeSession
import dev.myair.claude.SessionStatus
import dev.myair.claude.contextMeter
import dev.myair.claude.isAtOrUnder
import dev.myair.editor.ClaudeSessionOpener
import dev.myair.editor.ClaudeSessionVirtualFile
import dev.myair.editor.SessionPane
import dev.myair.editor.SessionPaneHost
import dev.myair.editor.SessionTerminals
import dev.myair.editor.projectBase
import dev.myair.mcp.firstMessage
import dev.myair.mcp.sessionStartPreset
import dev.myair.planview.QuestionDraft
import dev.myair.planview.formatQuestionAnswers
import dev.myair.planview.newestFirst
import dev.myair.planview.openFirst
import dev.myair.prompt.IMAGES_KEPT
import dev.myair.prompt.PASTED_IMAGES
import dev.myair.prompt.pruneImages
import dev.myair.service.ClaudeSessionsService
import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.Homes
import dev.myair.store.PlanManagerStore
import dev.myair.store.Preset
import dev.myair.store.PresetStore
import dev.myair.store.Profile
import dev.myair.store.ProfileStore
import dev.myair.tabs.SessionHosts
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/** Starts [RemoteService] when a project opens if Remote Control is enabled in settings. */
class RemoteStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        ApplicationManager.getApplication().invokeLater {
            RemoteService.getInstance().reconfigure()
        }
    }
}

/**
 * Application service owning the embedded [RemoteServer] and bridging remote HTTP/SSE calls
 * to [ClaudeSessionsService], [ClaudeSessionOpener], [SessionHosts] and [SessionPane].
 */
@Service(Service.Level.APP)
class RemoteService : Disposable, RemoteBackend {
    private val auth = RemoteAuth({ MyAirSettings.getInstance().remoteToken })
    private val feedCache = ConcurrentHashMap<String, TranscriptFeed>()

    @Volatile
    private var server: RemoteServer? = null

    @Volatile
    private var activeConfig: Config? = null

    @Volatile
    private var lastError: String? = null

    private var subscribed = false

    private data class Config(val bindHost: String, val port: Int, val token: String?)

    /** Applies the current [MyAirSettings] remote configuration, starting/restarting/stopping [RemoteServer]. */
    @Synchronized
    fun reconfigure() {
        ensureSubscribed()
        val settings = MyAirSettings.getInstance()
        if (!settings.remoteEnabled) {
            stopServer()
            lastError = null
            return
        }
        val token = settings.ensureRemoteToken()
        val bindHost = if (settings.remoteBindLan) "0.0.0.0" else "127.0.0.1"
        val port = settings.remotePort
        val wanted = Config(bindHost, port, token)
        if (activeConfig != null && activeConfig?.token != token) {
            auth.revokeAll()
        }
        if (server != null && activeConfig?.bindHost == bindHost && activeConfig?.port == port) {
            activeConfig = wanted
            return
        }
        stopServer()
        try {
            server = RemoteServer(bindHost = bindHost, port = port, auth = auth, backend = this)
            activeConfig = wanted
            lastError = null
            thisLogger().info("My Air Remote Control listening on $bindHost:$port")
        } catch (e: Exception) {
            lastError = e.message ?: "Failed to bind $bindHost:$port"
            thisLogger().warn("My Air Remote Control failed to start on $bindHost:$port", e)
        }
    }

    /** Invalidates every paired Android browser session cookie. */
    fun revokeAllDevices() {
        auth.revokeAll()
    }

    /** Human-readable server status for Settings › Tools › My Air. */
    fun statusText(): String {
        lastError?.let { return "Error: $it" }
        val cfg = activeConfig ?: return "Stopped"
        val s = server ?: return "Stopped"
        return "Running on ${cfg.bindHost}:${s.actualPort}"
    }

    private fun ensureSubscribed() {
        if (subscribed) return
        subscribed = true
        ApplicationManager.getApplication().invokeLater {
            ClaudeSessionsService.getInstance().subscribe(this) {
                broadcastStateChanged()
            }
            SessionTerminals.getInstance().subscribe(this) {
                broadcastStateChanged()
            }
        }
    }

    private fun broadcastStateChanged() {
        server?.broadcast("state", mapOf("ts" to System.currentTimeMillis()))
    }

    @Synchronized
    private fun stopServer() {
        server?.let { runCatching { it.close() } }
        server = null
        activeConfig = null
    }

    override fun state(): RemoteStateResponse = runOnEdt {
        val service = ClaudeSessionsService.getInstance()
        val live = service.live
        val unread = service.unread
        val pins = service.pins
        val folders = service.folders
        val openSessionIds = SessionHosts.openTabs().flatMapTo(HashSet<String>()) { it.sessionIds }

        val folderDtos = mutableListOf<RemoteFolderDto>()
        val sessionToFolder = HashMap<String, String>()
        fun collectFolders(list: List<dev.myair.folders.Folder>, parentId: String?) {
            for (f in list) {
                val plan = f.plan
                folderDtos.add(
                    RemoteFolderDto(
                        id = f.id,
                        name = f.name,
                        parentId = parentId,
                        boundDirs = f.dirs,
                        hasPlan = plan != null,
                        openQuestions = plan?.questions?.count { !it.resolved } ?: 0,
                    ),
                )
                for (item in f.items) sessionToFolder[item.id] = f.id
                collectFolders(f.folders, f.id)
            }
        }
        collectFolders(folders.folders, null)

        var needsInput = 0
        var unreadCount = 0
        var working = 0

        val sessions = service.listed.map { s ->
            val liveEntry = live[s.id]
            val statusStr = when (liveEntry?.status) {
                SessionStatus.NEEDS_INPUT -> {
                    needsInput++
                    "NEEDS_INPUT"
                }
                SessionStatus.WORKING -> {
                    working++
                    "WORKING"
                }
                SessionStatus.IDLE -> "IDLE"
                null -> "OFFLINE"
            }
            val isUnread = s.id in unread
            if (isUnread && statusStr != "NEEDS_INPUT") unreadCount++
            val openInIde = s.id in openSessionIds
            val runningOutside = liveEntry != null && liveEntry.job == null && !openInIde
            val brief = s.brief
            val bgTasks = s.background.map { t ->
                val bgStatus = when {
                    t.end != null -> t.end.status.name
                    liveEntry != null -> "RUNNING"
                    else -> "STOPPED"
                }
                RemoteBackgroundTaskDto(
                    id = t.id,
                    kind = t.kind.name,
                    description = t.description,
                    status = bgStatus,
                    summary = t.end?.summary,
                    model = t.model,
                )
            }.sortedBy { if (it.status == "RUNNING") 0 else 1 }
            val meter = contextMeter(s)
            RemoteSessionDto(
                id = s.id,
                title = s.title,
                project = s.project.toString(),
                projectName = s.project.fileName?.toString() ?: s.project.toString(),
                cwd = s.cwd.toString(),
                branch = service.branchOf(s),
                profile = s.profile,
                status = statusStr,
                unread = isUnread,
                pinned = s.id in pins.sessions,
                settled = s.id in pins.settled,
                asks = s.asks,
                openInIde = openInIde,
                runningOutside = runningOutside,
                lastMessageEpochMs = s.lastMessage.toEpochMilli(),
                briefGoal = brief?.goal,
                briefCurrentTask = brief?.current?.content,
                briefDone = brief?.done ?: 0,
                briefTotal = brief?.tasks?.size ?: 0,
                folderId = sessionToFolder[s.id],
                backgroundTasks = bgTasks,
                contextTokens = meter?.contextTokens,
                contextWindow = meter?.window?.capacity,
                contextPercent = meter?.percent,
                contextLevel = meter?.level?.name,
                cacheHitPercent = meter?.cacheHitPercent,
                estimatedCostUsd = meter?.estimatedCostUsd,
            )
        }

        val projects = ProjectManager.getInstance().openProjects
            .filter { !it.isDisposed && it.basePath != null }
            .map { p -> RemoteProjectDto(p.name, projectBase(p).toString()) }

        val presets = PresetStore.INSTANCE.read().getOrNull().orEmpty().map { p ->
            RemotePresetDto(
                name = p.name,
                model = p.model,
                effort = p.effort,
                worktree = p.worktree,
                profile = p.profile,
                dir = null,
            )
        }

        val profiles = ProfileStore.getInstance().all().map { it.name }

        RemoteStateResponse(
            generatedAtEpochMs = System.currentTimeMillis(),
            counts = RemoteCountsDto(needsInput = needsInput, unread = unreadCount, working = working),
            sessions = sessions,
            folders = folderDtos,
            projects = projects,
            presets = presets,
            profiles = profiles,
        )
    }

    override fun messages(sessionId: String, afterOffset: Long): TranscriptFeedResponse {
        val transcript = runOnEdt {
            val session = findSessionOrThrow(sessionId)
            session.transcript
        } ?: return TranscriptFeedResponse(sessionId = sessionId, offset = 0L, turns = emptyList())
        val prev = feedCache[sessionId] ?: TranscriptFeed.EMPTY
        val feed = TranscriptFeed.read(transcript, prev)
        feedCache[sessionId] = feed
        return TranscriptFeedResponse(
            sessionId = sessionId,
            offset = feed.offset,
            turns = feed.turns,
            pendingPrompt = feed.pendingPrompt,
            pendingPromptTimestamp = feed.pendingPromptTimestamp,
        )
    }

    override fun screen(sessionId: String): ScreenSnapshotResponse = runOnEdt {
        val service = ClaudeSessionsService.getInstance()
        val status = service.live[sessionId]?.status?.name ?: "OFFLINE"
        val pane = findOpenPane(sessionId)
        if (pane == null) {
            return@runOnEdt ScreenSnapshotResponse(
                available = false,
                lines = emptyList(),
                status = status,
                reason = "Session has no open tab in this IDE. Tap IDE or send a reply to open it.",
            )
        }
        val lines = pane.screenLines(40)
            ?: return@runOnEdt ScreenSnapshotResponse(
                available = false,
                lines = emptyList(),
                status = status,
                reason = "The session is still starting…",
            )
        ScreenSnapshotResponse(available = true, lines = lines, status = status)
    }

    override fun openSession(sessionId: String): RemoteActionResponse = runOnEdt {
        val session = findSessionOrThrow(sessionId)
        val project = pickProjectFor(session.cwd)
        assertNotRunningOutside(sessionId)
        ClaudeSessionOpener.open(project, session)
        RemoteActionResponse(ok = true, sessionId = sessionId, message = "Opened in IntelliJ IDEA")
    }

    override fun reply(sessionId: String, text: String): RemoteActionResponse {
        val alreadyOpen = runOnEdt {
            val session = findSessionOrThrow(sessionId)
            assertNotRunningOutside(sessionId)
            val existing = findOpenPane(sessionId)
            if (existing == null) {
                val project = pickProjectFor(session.cwd)
                ClaudeSessionOpener.open(project, session)
                false
            } else {
                true
            }
        }

        // Wait for the terminal view to attach (and if freshly opened, give Claude a moment to boot).
        val deadline = System.currentTimeMillis() + REPLY_READY_TIMEOUT_MS
        var readySince: Long? = null
        while (System.currentTimeMillis() < deadline) {
            val readyState = runOnEdt {
                val pane = findOpenPane(sessionId)
                val live = ClaudeSessionsService.getInstance().live[sessionId]
                (pane?.isReady == true || pane?.waitsForTrust == true || pane?.followsJob == true) to (live != null)
            }
            val (paneReady, isLive) = readyState
            if (paneReady) {
                if (alreadyOpen || isLive) break
                val now = System.currentTimeMillis()
                if (readySince == null) readySince = now
                if (now - readySince >= FRESH_OPEN_GRACE_MS) break
            }
            Thread.sleep(200)
        }

        val sent = runOnEdt {
            val pane = findOpenPane(sessionId)
                ?: throw RemoteApiException(504, "session_not_ready", "Session tab did not become ready in time.")
            if (pane.waitsForTrust) throw RemoteApiException(409, "needs_trust", "The session waits for you to trust its folder. Answer it in the session's tab in the IDE.")
            if (pane.followsJob) throw RemoteApiException(409, "background_job", "The session runs in the background and shows in the session view, which only follows it. Open it in the terminal in the IDE to write to it.")
            pane.send(text)
        }
        if (!sent) {
            throw RemoteApiException(504, "session_not_ready", "The session does not take input: its Claude is still starting or has ended.")
        }
        broadcastStateChanged()
        return RemoteActionResponse(ok = true, sessionId = sessionId, message = "Reply sent")
    }

    override fun sendKeys(sessionId: String, sequence: String): RemoteActionResponse = runOnEdt {
        val pane = findOpenPane(sessionId)
            ?: throw RemoteApiException(409, "session_not_open", "Session is not open in this IDE. Tap IDE first.")
        if (!pane.sendKeys(sequence)) {
            if (pane.showsThread) throw RemoteApiException(409, "session_view", "This session shows in the session view, which takes messages, and Esc or Ctrl+C while Claude works. Open it in the terminal to press other keys.")
            throw RemoteApiException(504, "session_not_ready", "Terminal view is not ready.")
        }
        RemoteActionResponse(ok = true, sessionId = sessionId, message = "Key sent")
    }

    override fun markSeen(sessionId: String): RemoteActionResponse = runOnEdt {
        val service = ClaudeSessionsService.getInstance()
        val session = findSessionOrThrow(sessionId)
        service.seenStore.mark(sessionId, session.lastMessage.toEpochMilli())
        service.refresh()
        RemoteActionResponse(ok = true, sessionId = sessionId)
    }

    override fun settle(sessionId: String): RemoteActionResponse = runOnEdt {
        val service = ClaudeSessionsService.getInstance()
        service.updatePins { it.settle(listOf(sessionId)) }
        val tab = SessionHosts.findTab(sessionId)
        if (tab != null) {
            val sessionFile = tab.file as? ClaudeSessionVirtualFile
            if (sessionFile != null) {
                SessionTerminals.getInstance().close(sessionFile)
            }
            FileEditorManager.getInstance(tab.project).closeFile(tab.file)
        }
        broadcastStateChanged()
        RemoteActionResponse(ok = true, sessionId = sessionId, message = "Settled")
    }

    override fun setPinned(sessionId: String, pinned: Boolean): RemoteActionResponse = runOnEdt {
        val service = ClaudeSessionsService.getInstance()
        service.updatePins { if (pinned) it.pin(listOf(sessionId)) else it.unpin(listOf(sessionId)) }
        broadcastStateChanged()
        RemoteActionResponse(ok = true, sessionId = sessionId, message = if (pinned) "Pinned" else "Unpinned")
    }

    override fun startSession(request: StartRemoteSessionRequest): RemoteActionResponse {
        val sessionProject = Path.of(request.projectDir).normalize()
        if (!sessionProject.isDirectory()) {
            throw RemoteApiException(400, "invalid_dir", "Directory does not exist: $sessionProject")
        }

        val project = runOnEdt { pickProjectFor(sessionProject) }

        val prepared = runOnEdt {
            val saved = if (request.preset == null) emptyList()
            else PresetStore.INSTANCE.read().getOrElse {
                throw RemoteApiException(500, "presets_error", "Cannot read presets: ${it.message}")
            }
            val start = sessionStartPreset(
                saved = saved,
                preset = request.preset,
                dir = sessionProject.toString(),
                model = null,
                effort = null,
                addDirs = null,
                worktree = request.worktree,
                base = request.baseBranch,
                profile = request.profile,
            )
            val firstMsg = if (start.prompt != null || request.prompt != null) firstMessage(start, request.prompt) else null
            val args = start.claudeArgs(firstMsg)
            val profile = ProfileStore.getInstance().byName(start.profile ?: DEFAULT_PROFILE)
            PreparedRemoteStart(start, args, profile, runningDirs())
        }

        val id = UUID.randomUUID().toString()
        val cwd = if (request.worktree) {
            val base = requireNotNull(request.baseBranch) { "'baseBranch' is required for worktree." }
            try {
                val repo = Git.repo(sessionProject)
                val wt = createWorktree(repo, base, null, id, prepared.running)
                runOnEdt { rememberBase(repo, base) }
                wt
            } catch (e: GitFailure) {
                throw RemoteApiException(422, "git_error", e.message ?: "Git worktree creation failed.")
            }
        } else {
            sessionProject
        }

        runOnEdt {
            ClaudeSessionOpener.startNew(
                project = project,
                sessionProject = sessionProject,
                cwd = cwd,
                id = id,
                args = prepared.args,
                folderId = request.folderId,
                profile = prepared.profile,
                disabledMcpServers = prepared.start.disabledMcpServers,
            )
        }
        broadcastStateChanged()
        return RemoteActionResponse(ok = true, sessionId = id, message = "Started")
    }

    override fun branches(projectDir: String): ProjectBranchesResponse {
        val dir = Path.of(projectDir).normalize()
        if (!dir.isDirectory()) {
            throw RemoteApiException(400, "invalid_dir", "Directory does not exist: $dir")
        }
        return try {
            val repo = Git.repo(dir)
            ProjectBranchesResponse(
                projectDir = dir.toString(),
                current = Git.headBranch(dir),
                branches = repo.branches,
            )
        } catch (e: GitFailure) {
            throw RemoteApiException(422, "git_error", e.message ?: "Not a git repository.")
        }
    }

    override fun uploadImage(request: UploadImageRequest): UploadImageResponse {
        val saved = saveRemoteImage(request, PASTED_IMAGES)
        ApplicationManager.getApplication().executeOnPooledThread {
            runCatching { pruneImages(PASTED_IMAGES, Instant.now() - IMAGES_KEPT) }
        }
        return saved
    }

    override fun gitStatus(sessionId: String): RemoteGitStatusResponse {
        val cwd = runOnEdt { findSessionOrThrow(sessionId).cwd }
        if (!cwd.isDirectory()) {
            return RemoteGitStatusResponse(available = false, problem = "Working directory no longer exists.")
        }
        val state = try {
            Git.state(cwd)
        } catch (e: GitFailure) {
            return RemoteGitStatusResponse(available = false, problem = e.message ?: "Git error.")
        } catch (e: Exception) {
            return RemoteGitStatusResponse(available = false, problem = e.message ?: "Failed to read git state.")
        } ?: return RemoteGitStatusResponse(available = false, problem = "Not a git repository.")

        val files = state.changes.orEmpty().map { fc ->
            RemoteGitFileDto(
                path = fc.path,
                kind = fc.kind.name,
                added = fc.added,
                removed = fc.removed,
                stage = fc.stage.name,
            )
        }
        return RemoteGitStatusResponse(
            available = true,
            branch = state.branch,
            base = state.base,
            files = files,
            uncommittedCount = state.uncommitted.orEmpty().size,
            added = state.added,
            removed = state.removed,
            problem = state.problem,
        )
    }

    override fun gitDiff(sessionId: String, relativePath: String, scope: String): RemoteGitDiffResponse {
        val cwd = runOnEdt { findSessionOrThrow(sessionId).cwd }
        val state = try {
            Git.state(cwd)
        } catch (e: GitFailure) {
            throw RemoteApiException(422, "git_error", e.message ?: "Git error.")
        } ?: throw RemoteApiException(422, "not_git_repo", "Directory is not a git repository.")

        val change = state.changes.orEmpty().firstOrNull { it.path == relativePath }
        val rawDiff = if (change?.kind == FileChange.Kind.UNTRACKED) {
            val file = state.root.resolve(relativePath).normalize()
            if (!file.startsWith(state.root.normalize()) || !file.isRegularFile()) {
                throw RemoteApiException(404, "file_not_found", "File '$relativePath' not found.")
            }
            val bytes = Files.readAllBytes(file)
            if (bytes.isNotEmpty() && lineCount(bytes) == 0) {
                "Binary file $relativePath (${bytes.size} bytes)"
            } else {
                val text = bytes.toString(Charsets.UTF_8)
                buildString {
                    append("--- /dev/null\n+++ b/$relativePath\n")
                    for (line in text.lines()) {
                        append('+').append(line).append('\n')
                    }
                }
            }
        } else {
            val baseRef = if (scope == "branch" && state.mergeBase != null) state.mergeBase else "HEAD"
            try {
                Git.run(state.root, "diff", "--no-color", baseRef, "--", relativePath)
            } catch (e: GitFailure) {
                throw RemoteApiException(422, "git_error", e.message ?: "git diff failed.")
            }
        }

        val truncated = rawDiff.length > MAX_DIFF_CHARS
        val body = if (truncated) rawDiff.substring(0, MAX_DIFF_CHARS) + "\n… (diff truncated)" else rawDiff
        return RemoteGitDiffResponse(path = relativePath, diff = body, truncated = truncated)
    }

    override fun folderPlan(folderId: String): RemotePlanResponse {
        val managerId = runCatching {
            PlanManagerStore(Homes.myAir.resolve("plan-managers.json")).read().byFolder[folderId]?.session
        }.getOrNull()
        return runOnEdt {
            val folder = ClaudeSessionsService.getInstance().folders.find(folderId)
                ?: throw RemoteApiException(404, "folder_not_found", "Folder '$folderId' not found.")
            val plan = folder.plan
                ?: throw RemoteApiException(404, "no_plan", "Folder '${folder.name}' does not have a plan.")
            RemotePlanResponse(
                folderId = folder.id,
                folderName = folder.name,
                description = plan.description,
                milestones = plan.milestones.map { m ->
                    RemotePlanMilestoneDto(
                        id = m.id,
                        title = m.title,
                        done = m.done,
                        tasks = m.tasks.map { t ->
                            RemotePlanTaskDto(id = t.id, title = t.title, status = t.status.label, next = t.next)
                        },
                    )
                },
                questions = openFirst(plan.questions).map { q ->
                    RemotePlanQuestionDto(
                        id = q.id,
                        date = q.date,
                        text = q.text,
                        resolved = q.resolved,
                        options = q.options,
                    )
                },
                decisions = newestFirst(plan.decisions).map { d ->
                    RemotePlanDecisionDto(id = d.id, date = d.date, text = d.text, status = d.status.label)
                },
                managerSessionId = managerId,
            )
        }
    }

    override fun answerPlanQuestions(folderId: String, request: AnswerPlanQuestionsRequest): RemoteActionResponse {
        val managerId = runCatching {
            PlanManagerStore(Homes.myAir.resolve("plan-managers.json")).read().byFolder[folderId]?.session
        }.getOrNull()
        val message = runOnEdt {
            val folder = ClaudeSessionsService.getInstance().folders.find(folderId)
                ?: throw RemoteApiException(404, "folder_not_found", "Folder '$folderId' not found.")
            val plan = folder.plan
                ?: throw RemoteApiException(404, "no_plan", "Folder '${folder.name}' does not have a plan.")
            val drafts = request.answers.mapValues { (_, v) -> QuestionDraft(customText = v) }
            formatQuestionAnswers(plan.questions, drafts)
                ?: throw RemoteApiException(400, "no_matching_questions", "None of the supplied question ids match open questions in this plan.")
        }
        val targetSessionId = request.sessionId ?: managerId
            ?: throw RemoteApiException(409, "no_target_session", "No plan manager or target session is available to receive answers.")
        return reply(targetSessionId, message)
    }

    private fun findSessionOrThrow(sessionId: String): ClaudeSession =
        ClaudeSessionsService.getInstance().listed.firstOrNull { it.id == sessionId }
            ?: throw RemoteApiException(404, "session_not_found", "Session '$sessionId' not found.")

    private fun assertNotRunningOutside(sessionId: String) {
        val live = ClaudeSessionsService.getInstance().live[sessionId] ?: return
        if (live.job != null) return
        if (SessionHosts.findTab(sessionId) != null) return
        throw RemoteApiException(
            409,
            "running_elsewhere",
            "Session is already running outside My Air (pid ${live.pid}, ${live.entrypoint}).",
        )
    }

    private fun pickProjectFor(cwd: Path): Project {
        val open = ProjectManager.getInstance().openProjects.filter { !it.isDisposed && it.basePath != null }
        if (open.isEmpty()) {
            throw RemoteApiException(409, "no_open_project", "No IntelliJ IDEA project is currently open.")
        }
        return open.firstOrNull { cwd.isAtOrUnder(projectBase(it).toString()) } ?: open.first()
    }

    private fun findOpenPane(sessionId: String): SessionPane? {
        val tab = SessionHosts.findTab(sessionId) ?: return null
        val editors = FileEditorManager.getInstance(tab.project).getEditors(tab.file)
        val panes = editors.filterIsInstance<SessionPaneHost>().mapNotNull { it.pane }
        // Of a split tab only one pane shows the session.
        return panes.firstOrNull { it.isReady } ?: panes.firstOrNull()
    }

    private fun <T> runOnEdt(block: () -> T): T {
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) return block()
        val future = CompletableFuture<T>()
        app.invokeLater {
            try {
                future.complete(block())
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            }
        }
        return try {
            future.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    override fun dispose() {
        stopServer()
    }

    private data class PreparedRemoteStart(
        val start: Preset,
        val args: List<String>,
        val profile: Profile,
        val running: List<Path>,
    )

    companion object {
        private const val REPLY_READY_TIMEOUT_MS = 15_000L
        private const val FRESH_OPEN_GRACE_MS = 3_500L
        private const val MAX_DIFF_CHARS = 64_000

        fun getInstance(): RemoteService = ApplicationManager.getApplication().getService(RemoteService::class.java)
    }
}
