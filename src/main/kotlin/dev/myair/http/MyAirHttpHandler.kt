package dev.myair.http

import com.intellij.ide.impl.ProjectUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import dev.myair.MyAirSettings
import dev.myair.actions.Git
import dev.myair.actions.GitFailure
import dev.myair.actions.MODELS
import dev.myair.actions.createWorktree
import dev.myair.actions.rememberBase
import dev.myair.actions.runningDirs
import dev.myair.canvas.CANVAS_MANAGER_FIRST_MESSAGE
import dev.myair.canvas.CanvasService
import dev.myair.canvasview.CanvasOpener
import dev.myair.canvasview.CanvasTabs
import dev.myair.canvasview.canvasFolderName
import dev.myair.editor.ClaudeSessionOpener
import dev.myair.editor.projectBase
import dev.myair.folders.ChangeSource
import dev.myair.mcp.firstMessage
import dev.myair.mcp.sessionStartPreset
import dev.myair.review.REVIEW_MANAGER_FIRST_MESSAGE
import dev.myair.review.ReviewService
import dev.myair.review.buildQuickReviewPreflight
import dev.myair.review.quickReviewClaudeArgs
import dev.myair.review.quickReviewTabTitle
import dev.myair.reviewview.ReviewOpener
import dev.myair.reviewview.ReviewTabs
import dev.myair.reviewview.reviewFolderName
import dev.myair.service.ClaudeSessionsService
import dev.myair.store.BranchReview
import dev.myair.store.Canvas
import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.EFFORTS
import dev.myair.store.Homes
import dev.myair.store.PlanManager
import dev.myair.store.Preset
import dev.myair.store.PresetStore
import dev.myair.store.Profile
import dev.myair.store.ProfileStore
import dev.myair.store.QuickReviewConfigStore
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelFutureListener
import io.netty.channel.ChannelHandlerContext
import io.netty.handler.codec.http.DefaultFullHttpResponse
import io.netty.handler.codec.http.FullHttpRequest
import io.netty.handler.codec.http.HttpHeaderNames
import io.netty.handler.codec.http.HttpHeaderValues
import io.netty.handler.codec.http.HttpMethod
import io.netty.handler.codec.http.HttpRequest
import io.netty.handler.codec.http.HttpResponseStatus
import io.netty.handler.codec.http.HttpUtil
import io.netty.handler.codec.http.HttpVersion
import io.netty.handler.codec.http.QueryStringDecoder
import org.jetbrains.ide.BuiltInServerManager
import org.jetbrains.ide.HttpRequestHandler
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.io.path.isDirectory

private const val PREFIX = "/api/my-air/"

/**
 * Local loopback HTTP endpoint (`/api/my-air/...`) on IntelliJ's built-in server for browser extensions.
 * Requires `httpApiEnabled` and a matching [API_TOKEN_HEADER] from [MyAirSettings].
 */
class MyAirHttpHandler : HttpRequestHandler() {
    override fun isSupported(request: FullHttpRequest): Boolean {
        val method = request.method()
        if (method != HttpMethod.GET && method != HttpMethod.POST) return false
        return QueryStringDecoder(request.uri()).path().startsWith(PREFIX)
    }

    override fun isAccessible(request: HttpRequest): Boolean {
        if (super.isAccessible(request)) return true
        // Browser extensions always send an `Origin: chrome-extension://...` header on POST requests,
        // which IntelliJ's default `isLocalOrigin` check rejects with a 404 before `process()` runs.
        val host = request.headers().get(HttpHeaderNames.HOST)
        val origin = request.headers().get(HttpHeaderNames.ORIGIN)
        return isLoopbackHost(host) && isBrowserExtensionOrigin(origin)
    }

    override fun process(urlDecoder: QueryStringDecoder, request: FullHttpRequest, context: ChannelHandlerContext): Boolean {
        val path = urlDecoder.path().removePrefix(PREFIX)
        val method = request.method()
        val keepAlive = HttpUtil.isKeepAlive(request)
        val token = request.headers().get(API_TOKEN_HEADER)
        val body = if (method == HttpMethod.POST) request.content().toString(Charsets.UTF_8) else ""

        val settings = MyAirSettings.getInstance()
        if (!settings.httpApiEnabled) {
            sendJson(context, keepAlive, HttpResponseStatus.FORBIDDEN, ApiErrorResponse("api_disabled", "My Air local HTTP API is disabled in Settings › Tools › My Air."))
            return true
        }
        if (!isValidApiToken(settings.httpApiToken, token)) {
            sendJson(context, keepAlive, HttpResponseStatus.UNAUTHORIZED, ApiErrorResponse("unauthorized", "Invalid or missing $API_TOKEN_HEADER header."))
            return true
        }

        when {
            method == HttpMethod.GET && path == "health" -> {
                ApplicationManager.getApplication().executeOnPooledThread {
                    handleHealth(context, keepAlive)
                }
            }
            method == HttpMethod.POST && path == "sessions/start" -> {
                ApplicationManager.getApplication().executeOnPooledThread {
                    handleStartSession(body, context, keepAlive)
                }
            }
            method == HttpMethod.POST && path == "quick-review" -> {
                ApplicationManager.getApplication().executeOnPooledThread {
                    handleStartSession(body, context, keepAlive, defaultKind = "quick-review")
                }
            }
            else -> {
                sendJson(context, keepAlive, HttpResponseStatus.NOT_FOUND, ApiErrorResponse("not_found", "Unknown endpoint: $method $PREFIX$path"))
            }
        }
        return true
    }

    private fun handleHealth(context: ChannelHandlerContext, keepAlive: Boolean) {
        try {
            val openProjects = ProjectManager.getInstance().openProjects
                .filter { !it.isDisposed && it.basePath != null }
                .map { project ->
                    val base = projectBase(project)
                    OpenProjectInfo(project.name, base.toString(), runCatching { Git.remoteUrl(base) }.getOrNull())
                }
            val presets = PresetStore.INSTANCE.read().getOrNull().orEmpty().map { it.name }
            val port = BuiltInServerManager.getInstance().port
            sendJson(context, keepAlive, HttpResponseStatus.OK, HealthResponse(true, port, openProjects, presets, MODELS, EFFORTS))
        } catch (e: Exception) {
            thisLogger().warn("My Air HTTP health check failed", e)
            sendJson(context, keepAlive, HttpResponseStatus.INTERNAL_SERVER_ERROR, ApiErrorResponse("internal_error", e.message ?: "Health check failed"))
        }
    }

    private fun handleStartSession(body: String, context: ChannelHandlerContext, keepAlive: Boolean, defaultKind: String = "session") {
        val req = try {
            parseStartSessionRequest(body, defaultKind = defaultKind)
        } catch (e: IllegalArgumentException) {
            sendJson(context, keepAlive, HttpResponseStatus.BAD_REQUEST, ApiErrorResponse("invalid_request", e.message ?: "Invalid request"))
            return
        }

        val target = resolveProject(req)
        if (target == null) {
            val hint = req.dir ?: req.repo ?: "target repository"
            sendJson(context, keepAlive, HttpResponseStatus.NOT_FOUND, ApiErrorResponse("project_not_open", "No open IntelliJ project matches $hint."))
            return
        }
        val (project, sessionProject) = target

        try {
            if (!sessionProject.isDirectory()) {
                sendJson(context, keepAlive, HttpResponseStatus.BAD_REQUEST, ApiErrorResponse("invalid_dir", "Directory does not exist: $sessionProject"))
                return
            }

            val mainRoot = Git.mainRoot(sessionProject)
            if (!Git.isValidBranchName(mainRoot, req.branch)) {
                sendJson(context, keepAlive, HttpResponseStatus.BAD_REQUEST, ApiErrorResponse("invalid_branch", "Invalid git branch name: ${req.branch}"))
                return
            }

            if (req.fetch && "origin" in Git.remotes(mainRoot)) {
                Git.fetchBranch(mainRoot, req.branch)
            }

            val repo = Git.repo(sessionProject)
            val pickRef = resolveBranchRef(req.branch, repo.branches)
            if (pickRef == null) {
                sendJson(context, keepAlive, HttpResponseStatus.NOT_FOUND, ApiErrorResponse("branch_not_found", "Branch '${req.branch}' was not found in ${repo.mainRoot}."))
                return
            }

            if (pickRef == "origin/${req.branch}") {
                Git.fastForwardIfUnused(repo.mainRoot, req.branch, pickRef)
            }

            val saved = runOnEdt {
                if (req.preset == null) emptyList()
                else PresetStore.INSTANCE.read().getOrElse { throw IllegalArgumentException("Cannot read ${PresetStore.INSTANCE.file}: ${it.message}") }
            }
            val destRef = resolveDestRef(req.dest, repo.branches)
            val variants = req.launchVariants()
            val results = mutableListOf<StartSessionResponse>()
            val createdRunning = mutableListOf<Path>()

            for (variant in variants) {
                val prepared = runOnEdt {
                    val start = sessionStartPreset(
                        saved = saved,
                        preset = req.preset,
                        dir = sessionProject.toString(),
                        model = variant?.model,
                        effort = variant?.effort,
                        addDirs = null,
                        worktree = true,
                        base = pickRef,
                        profile = req.profile,
                    )
                    val defaultMessage = when (req.kind) {
                        "canvas" -> CANVAS_MANAGER_FIRST_MESSAGE
                        "review" -> REVIEW_MANAGER_FIRST_MESSAGE
                        else -> null
                    }
                    val combinedPrompt = when {
                        req.kind == "session" -> firstMessage(start, req.prompt)
                        else -> listOfNotNull(start.prompt, req.prompt).joinToString(" ").ifEmpty { defaultMessage }
                    }
                    val args = start.claudeArgs(combinedPrompt)
                    val profile = ProfileStore.getInstance().byName(start.profile ?: DEFAULT_PROFILE)
                    PreparedStart(start, args, profile, runningDirs() + createdRunning)
                }

                val id = UUID.randomUUID().toString()
                val cwd = createWorktree(repo, pickRef, null, id, prepared.running)
                createdRunning.add(cwd)
                val checkedOutBranch = Git.headBranch(cwd) ?: req.branch

                if (destRef != null && destRef != checkedOutBranch) {
                    runCatching { Git.setBase(repo.mainRoot, checkedOutBranch, destRef) }
                        .onFailure { thisLogger().warn("Could not set myAirBase for $checkedOutBranch to $destRef", it) }
                }

                val folderId = when (req.kind) {
                    "canvas" -> {
                        val fId = UUID.randomUUID().toString()
                        val displayName = req.prNumber?.let { "PR #$it $checkedOutBranch" } ?: checkedOutBranch
                        runOnEdt {
                            rememberBase(repo, pickRef)
                            val manager = PlanManager(id, cwd, sessionProject, prepared.profile.name)
                            CanvasService.getInstance().create(fId, Canvas(manager, 1, emptyList()))
                            ClaudeSessionsService.getInstance().updateFolders(ChangeSource.UI) { structure ->
                                structure.createFolder(null, fId, canvasFolderName(structure, null, displayName))
                                    .assign(manager.session, fId)
                            }
                            if (prepared.args.isNotEmpty()) {
                                CanvasTabs.getInstance().tabs.adopt(fId, manager, null, prepared.args)
                            }
                            CanvasOpener.open(project, fId)
                            ProjectUtil.focusProjectWindow(project, true)
                        }
                        fId
                    }
                    "review" -> {
                        val fId = UUID.randomUUID().toString()
                        val reviewBase = destRef ?: Git.baseOf(cwd)
                        runOnEdt {
                            rememberBase(repo, pickRef)
                            val manager = PlanManager(id, cwd, sessionProject, prepared.profile.name)
                            val review = BranchReview(
                                checkedOutBranch, reviewBase, cwd, req.prNumber, null, manager,
                                null, emptyList(), emptyList(), emptyList(), emptyList(), emptyMap(),
                            )
                            ReviewService.getInstance().create(fId, review)
                            ClaudeSessionsService.getInstance().updateFolders(ChangeSource.UI) { structure ->
                                structure.createFolder(null, fId, reviewFolderName(structure, null, checkedOutBranch))
                                    .assign(manager.session, fId)
                            }
                            if (prepared.args.isNotEmpty()) {
                                ReviewTabs.getInstance().tabs.adopt(fId, manager, null, prepared.args)
                            }
                            ReviewOpener.open(project, fId)
                            ProjectUtil.focusProjectWindow(project, true)
                        }
                        fId
                    }
                    "quick-review" -> {
                        val reviewBase = destRef ?: Git.baseOf(cwd)
                        val config = QuickReviewConfigStore.INSTANCE.read()
                            .getOrElse { throw IllegalArgumentException("Cannot read ${QuickReviewConfigStore.INSTANCE.file}: ${it.message}") }
                        val preflight = buildQuickReviewPreflight(
                            dir = cwd,
                            branch = checkedOutBranch,
                            base = reviewBase,
                            prNumber = req.prNumber,
                            context = req.prompt,
                            filterNoise = config.filterNoise,
                        )
                        val quickArgs = quickReviewClaudeArgs(
                            config = config,
                            preflight = preflight,
                            promptDir = Homes.myAir.resolve("prompts"),
                            modelOverride = prepared.start.model,
                            effortOverride = prepared.start.effort,
                        )
                        val tabTitle = quickReviewTabTitle(checkedOutBranch, req.prNumber)
                        runOnEdt {
                            rememberBase(repo, pickRef)
                            ClaudeSessionOpener.startNew(
                                project = project,
                                sessionProject = sessionProject,
                                cwd = cwd,
                                id = id,
                                args = quickArgs,
                                profile = prepared.profile,
                                title = tabTitle,
                            )
                            ProjectUtil.focusProjectWindow(project, true)
                        }
                        null
                    }
                    else -> {
                        runOnEdt {
                            rememberBase(repo, pickRef)
                            ClaudeSessionOpener.startNew(
                                project = project,
                                sessionProject = sessionProject,
                                cwd = cwd,
                                id = id,
                                args = prepared.args,
                                profile = prepared.profile,
                            )
                            ProjectUtil.focusProjectWindow(project, true)
                        }
                        null
                    }
                }

                results += StartSessionResponse(id, cwd.toString(), sessionProject.toString(), checkedOutBranch, folderId, req.kind)
            }

            val response = if (results.size == 1) results.single() else results.first().copy(sessions = results)
            sendJson(context, keepAlive, HttpResponseStatus.OK, response)
        } catch (e: IllegalArgumentException) {
            sendJson(context, keepAlive, HttpResponseStatus.BAD_REQUEST, ApiErrorResponse("invalid_request", e.message ?: "Invalid request"))
        } catch (e: GitFailure) {
            thisLogger().warn("My Air HTTP start failed in git", e)
            sendJson(context, keepAlive, HttpResponseStatus.UNPROCESSABLE_ENTITY, ApiErrorResponse("git_error", e.message ?: "Git command failed"))
        } catch (e: Exception) {
            thisLogger().warn("My Air HTTP start failed", e)
            sendJson(context, keepAlive, HttpResponseStatus.INTERNAL_SERVER_ERROR, ApiErrorResponse("internal_error", e.message ?: "Failed to start session"))
        }
    }

    private fun resolveProject(req: StartSessionRequest): Pair<Project, Path>? {
        val openProjects = ProjectManager.getInstance().openProjects.filter { !it.isDisposed && it.basePath != null }
        if (openProjects.isEmpty()) return null

        if (req.dir != null) {
            val wanted = Path.of(req.dir).normalize()
            val matching = openProjects.firstOrNull { projectBase(it).normalize() == wanted }
            return (matching ?: openProjects.first()) to wanted
        }

        if (req.repo != null) {
            for (project in openProjects) {
                val base = projectBase(project)
                val remote = runCatching { Git.remoteUrl(base) }.getOrNull()
                if (remoteMatchesRepo(remote, req.repo)) return project to base
            }
            return null
        }

        val first = openProjects.first()
        return first to projectBase(first)
    }

    private fun <T> runOnEdt(block: () -> T): T {
        val future = CompletableFuture<T>()
        ApplicationManager.getApplication().invokeLater {
            try {
                future.complete(block())
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            }
        }
        return try {
            future.get()
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        }
    }

    private fun sendJson(context: ChannelHandlerContext, keepAlive: Boolean, status: HttpResponseStatus, payload: Any) {
        val bytes = toJson(payload).toByteArray(Charsets.UTF_8)
        val response = DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(bytes))
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=UTF-8")
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, bytes.size)
        if (keepAlive) {
            response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE)
            context.writeAndFlush(response)
        } else {
            response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE)
            context.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE)
        }
    }

    private data class PreparedStart(val start: Preset, val args: List<String>, val profile: Profile, val running: List<Path>)
}
