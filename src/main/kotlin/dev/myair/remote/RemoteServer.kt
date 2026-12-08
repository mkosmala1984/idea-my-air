package dev.myair.remote

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.myair.http.API_TOKEN_HEADER
import dev.myair.store.Homes
import java.io.Closeable
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.io.path.isRegularFile

/**
 * Operations exposed by [RemoteServer]. Kept as an interface so [RemoteServer] and its HTTP/SSE contract
 * are tested in plain JUnit 5 without IntelliJ platform services.
 */
interface RemoteBackend {
    fun state(): RemoteStateResponse
    fun messages(sessionId: String, afterOffset: Long): TranscriptFeedResponse
    fun screen(sessionId: String): ScreenSnapshotResponse
    fun openSession(sessionId: String): RemoteActionResponse
    fun reply(sessionId: String, text: String): RemoteActionResponse
    fun sendKeys(sessionId: String, sequence: String): RemoteActionResponse
    fun markSeen(sessionId: String): RemoteActionResponse
    fun settle(sessionId: String): RemoteActionResponse
    fun setPinned(sessionId: String, pinned: Boolean): RemoteActionResponse
    fun startSession(request: StartRemoteSessionRequest): RemoteActionResponse
    fun branches(projectDir: String): ProjectBranchesResponse
    fun uploadImage(request: UploadImageRequest): UploadImageResponse
    fun gitStatus(sessionId: String): RemoteGitStatusResponse
    fun gitDiff(sessionId: String, relativePath: String, scope: String): RemoteGitDiffResponse
    fun folderPlan(folderId: String): RemotePlanResponse
    fun answerPlanQuestions(folderId: String, request: AnswerPlanQuestionsRequest): RemoteActionResponse
}

/**
 * Embedded HTTP + SSE server for Android remote control.
 * Serves the bundled PWA from [staticLoader] and exposes `/api/remote/...` endpoints backed by [backend].
 */
class RemoteServer(
    bindHost: String,
    port: Int,
    private val auth: RemoteAuth,
    private val backend: RemoteBackend,
    private val staticLoader: (String) -> ByteArray? = ::defaultResourceLoader,
    private val heartbeatSeconds: Long = 15L,
) : Closeable {
    private val server: HttpServer = HttpServer.create(InetSocketAddress(bindHost, port), 0)
    private val executor: ExecutorService = Executors.newVirtualThreadPerTaskExecutor()
    private val heartbeats: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "my-air-remote-sse-heartbeat").apply { isDaemon = true }
    }
    private val sseClients = CopyOnWriteArrayList<SseClient>()

    /** The actual bound port (useful when started with port 0 in tests). */
    val actualPort: Int get() = server.address.port

    private class SseClient(val out: OutputStream, val exchange: HttpExchange) {
        @Synchronized
        fun send(raw: String): Boolean = try {
            out.write(raw.toByteArray(Charsets.UTF_8))
            out.flush()
            true
        } catch (_: Exception) {
            false
        }

        fun close() {
            runCatching { out.close() }
            runCatching { exchange.close() }
        }
    }

    init {
        server.executor = executor
        server.createContext("/", ::handle)
        server.start()
        if (heartbeatSeconds > 0) {
            heartbeats.scheduleAtFixedRate(
                { broadcastRaw(": ping\n\n") },
                heartbeatSeconds,
                heartbeatSeconds,
                TimeUnit.SECONDS,
            )
        }
    }

    /** Pushes a Server-Sent Event to all connected Android PWA clients. */
    fun broadcast(event: String, payload: Any) {
        val json = remoteToJson(payload)
        broadcastRaw("event: $event\ndata: $json\n\n")
    }

    private fun broadcastRaw(frame: String) {
        for (client in sseClients) {
            if (!client.send(frame)) {
                sseClients.remove(client)
                client.close()
            }
        }
    }

    private fun handle(exchange: HttpExchange) {
        val method = exchange.requestMethod.uppercase()
        val path = exchange.requestURI.path.orEmpty()
        try {
            when {
                path == "/api/remote/health" && method == "GET" -> {
                    sendJson(exchange, 200, mapOf("ok" to true, "version" to 1))
                }
                path == "/api/remote/pair" && method == "POST" -> {
                    handlePair(exchange)
                }
                path == "/api/remote/auth" && method == "GET" -> {
                    val ok = isAuthorized(exchange)
                    sendJson(exchange, 200, mapOf("authenticated" to ok))
                }
                path == "/api/remote/logout" && method == "POST" -> {
                    exchange.responseHeaders.add(
                        "Set-Cookie",
                        "$REMOTE_SESSION_COOKIE=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0",
                    )
                    sendJson(exchange, 200, RemoteActionResponse(ok = true))
                }
                path.startsWith("/api/remote/") -> {
                    if (!isAuthorized(exchange)) {
                        sendJson(exchange, 401, RemoteErrorResponse("unauthorized", "Authentication required."))
                        return
                    }
                    handleApi(exchange, method, path.removePrefix("/api/remote/"))
                }
                method == "GET" || method == "HEAD" -> {
                    handleStatic(exchange, method, path)
                }
                else -> {
                    sendJson(exchange, 405, RemoteErrorResponse("method_not_allowed", "Method $method not allowed."))
                }
            }
        } catch (e: RemoteApiException) {
            sendJson(exchange, e.status, RemoteErrorResponse(e.code, e.message))
        } catch (e: IllegalArgumentException) {
            sendJson(exchange, 400, RemoteErrorResponse("invalid_request", e.message ?: "Invalid request"))
        } catch (e: Exception) {
            sendJson(exchange, 500, RemoteErrorResponse("internal_error", e.message ?: "Internal server error"))
        }
    }

    private fun handlePair(exchange: HttpExchange) {
        val body = readBody(exchange)
        val req = parsePairRequest(body)
        val cookieId = auth.pair(req.token)
            ?: throw RemoteApiException(401, "invalid_token", "Invalid pairing token.")
        val secureSuffix = if (exchange.requestHeaders.getFirst("X-Forwarded-Proto")?.equals("https", ignoreCase = true) == true) {
            "; Secure"
        } else {
            ""
        }
        exchange.responseHeaders.add(
            "Set-Cookie",
            "$REMOTE_SESSION_COOKIE=$cookieId; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000$secureSuffix",
        )
        sendJson(exchange, 200, RemoteActionResponse(ok = true, message = "Paired"))
    }

    private fun handleApi(exchange: HttpExchange, method: String, subPath: String) {
        when {
            method == "GET" && subPath == "state" -> {
                sendJson(exchange, 200, backend.state())
            }
            method == "GET" && subPath == "events" -> {
                handleSse(exchange)
            }
            method == "GET" && subPath == "projects/branches" -> {
                val query = parseQuery(exchange.requestURI.rawQuery)
                val dir = query["dir"]?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("Query parameter 'dir' is required.")
                sendJson(exchange, 200, backend.branches(dir))
            }
            method == "POST" && subPath == "sessions/start" -> {
                val req = parseStartRemoteSessionRequest(readBody(exchange))
                sendJson(exchange, 200, backend.startSession(req))
            }
            method == "POST" && subPath == "images" -> {
                val req = parseUploadImageRequest(readBody(exchange))
                sendJson(exchange, 200, backend.uploadImage(req))
            }
            subPath.startsWith("sessions/") -> {
                handleSessionApi(exchange, method, subPath.removePrefix("sessions/"))
            }
            subPath.startsWith("folders/") -> {
                handleFolderApi(exchange, method, subPath.removePrefix("folders/"))
            }
            else -> {
                sendJson(exchange, 404, RemoteErrorResponse("not_found", "Unknown endpoint: $method /api/remote/$subPath"))
            }
        }
    }

    private fun handleSessionApi(exchange: HttpExchange, method: String, rest: String) {
        val slash = rest.indexOf('/')
        if (slash <= 0) {
            sendJson(exchange, 404, RemoteErrorResponse("not_found", "Unknown session endpoint: /api/remote/sessions/$rest"))
            return
        }
        val sessionId = URLDecoder.decode(rest.substring(0, slash), Charsets.UTF_8)
        val action = rest.substring(slash + 1)
        if (sessionId.isBlank()) throw IllegalArgumentException("Session id is blank.")

        when {
            method == "GET" && action == "messages" -> {
                val query = parseQuery(exchange.requestURI.rawQuery)
                val after = query["after"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                sendJson(exchange, 200, backend.messages(sessionId, after))
            }
            method == "GET" && action == "screen" -> {
                sendJson(exchange, 200, backend.screen(sessionId))
            }
            method == "POST" && action == "open" -> {
                sendJson(exchange, 200, backend.openSession(sessionId))
            }
            method == "POST" && action == "reply" -> {
                val req = parseReplyRequest(readBody(exchange))
                sendJson(exchange, 200, backend.reply(sessionId, req.text))
            }
            method == "POST" && action == "keys" -> {
                val req = parseKeysRequest(readBody(exchange))
                val sequence = resolveKeySequence(req)
                sendJson(exchange, 200, backend.sendKeys(sessionId, sequence))
            }
            method == "POST" && action == "seen" -> {
                sendJson(exchange, 200, backend.markSeen(sessionId))
            }
            method == "POST" && action == "settle" -> {
                sendJson(exchange, 200, backend.settle(sessionId))
            }
            method == "POST" && action == "pin" -> {
                val req = parsePinRequest(readBody(exchange))
                sendJson(exchange, 200, backend.setPinned(sessionId, req.pinned))
            }
            method == "GET" && action == "git" -> {
                sendJson(exchange, 200, backend.gitStatus(sessionId))
            }
            method == "GET" && action == "git/diff" -> {
                val query = parseQuery(exchange.requestURI.rawQuery)
                val rawPath = query["path"]?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("Query parameter 'path' is required.")
                val cleanPath = validateRelativeRepoPath(rawPath)
                val scope = query["scope"]?.lowercase()?.takeIf { it in setOf("uncommitted", "branch") } ?: "branch"
                sendJson(exchange, 200, backend.gitDiff(sessionId, cleanPath, scope))
            }
            else -> {
                sendJson(exchange, 404, RemoteErrorResponse("not_found", "Unknown session action: $method $action"))
            }
        }
    }

    private fun handleFolderApi(exchange: HttpExchange, method: String, rest: String) {
        val slash = rest.indexOf('/')
        if (slash <= 0) {
            sendJson(exchange, 404, RemoteErrorResponse("not_found", "Unknown folder endpoint: /api/remote/folders/$rest"))
            return
        }
        val folderId = URLDecoder.decode(rest.substring(0, slash), Charsets.UTF_8)
        val action = rest.substring(slash + 1)
        if (folderId.isBlank()) throw IllegalArgumentException("Folder id is blank.")

        when {
            method == "GET" && action == "plan" -> {
                sendJson(exchange, 200, backend.folderPlan(folderId))
            }
            method == "POST" && action == "plan/answers" -> {
                val req = parseAnswerPlanQuestionsRequest(readBody(exchange))
                sendJson(exchange, 200, backend.answerPlanQuestions(folderId, req))
            }
            else -> {
                sendJson(exchange, 404, RemoteErrorResponse("not_found", "Unknown folder action: $method $action"))
            }
        }
    }

    private fun handleSse(exchange: HttpExchange) {
        exchange.responseHeaders.set("Content-Type", "text/event-stream; charset=UTF-8")
        exchange.responseHeaders.set("Cache-Control", "no-cache, no-transform")
        exchange.responseHeaders.set("Connection", "keep-alive")
        exchange.sendResponseHeaders(200, 0)
        val client = SseClient(exchange.responseBody, exchange)
        sseClients.add(client)
        if (!client.send("event: connected\ndata: {\"ok\":true}\n\n")) {
            sseClients.remove(client)
            client.close()
        }
    }

    private fun handleStatic(exchange: HttpExchange, method: String, rawPath: String) {
        val cleaned = rawPath.removePrefix("/").ifEmpty { "index.html" }
        if (".." in cleaned || '\\' in cleaned) {
            sendText(exchange, 400, "text/plain", "Bad path")
            return
        }
        val direct = staticLoader(cleaned)
        val (assetPath, bytes) = if (direct != null) {
            cleaned to direct
        } else if ('.' !in cleaned.substringAfterLast('/')) {
            val fallback = staticLoader("index.html")
            if (fallback != null) "index.html" to fallback else {
                sendText(exchange, 404, "text/plain", "Remote UI bundle not found.")
                return
            }
        } else {
            sendText(exchange, 404, "text/plain", "Not found: $cleaned")
            return
        }

        exchange.responseHeaders.set("Content-Type", contentTypeOf(assetPath))
        if (assetPath == "index.html" || assetPath == "manifest.webmanifest") {
            exchange.responseHeaders.set("Cache-Control", "no-cache")
        } else {
            exchange.responseHeaders.set("Cache-Control", "public, max-age=31536000, immutable")
        }
        if (method == "HEAD") {
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        } else {
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
    }

    private fun isAuthorized(exchange: HttpExchange): Boolean {
        val token = exchange.requestHeaders.getFirst(API_TOKEN_HEADER)
        val cookie = exchange.requestHeaders.getFirst("Cookie")
        return auth.isAuthorized(token, cookie)
    }

    private fun readBody(exchange: HttpExchange): String =
        exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }

    private fun sendJson(exchange: HttpExchange, status: Int, payload: Any) {
        val bytes = remoteToJson(payload).toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json; charset=UTF-8")
        exchange.responseHeaders.set("Cache-Control", "no-store")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun sendText(exchange: HttpExchange, status: Int, contentType: String, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "$contentType; charset=UTF-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    override fun close() {
        heartbeats.shutdownNow()
        for (client in sseClients) client.close()
        sseClients.clear()
        server.stop(0)
        executor.shutdownNow()
    }

    companion object {
        private fun defaultResourceLoader(relativePath: String): ByteArray? =
            loadWithDiskOverride(Homes.myAir.resolve("remote-web"), relativePath) { path ->
                RemoteServer::class.java.classLoader.getResourceAsStream("remote-web/$path")?.use { it.readBytes() }
            }

        /**
         * Serves [relativePath] from [overrideDir] when `<overrideDir>/index.html` exists (for live UI updates without
         * rebuilding/restarting the IDE plugin), otherwise delegates to [bundled].
         */
        internal fun loadWithDiskOverride(
            overrideDir: Path,
            relativePath: String,
            bundled: (String) -> ByteArray?,
        ): ByteArray? {
            val base = overrideDir.normalize()
            if (base.resolve("index.html").isRegularFile()) {
                val target = base.resolve(relativePath).normalize()
                if (!target.startsWith(base) || !target.isRegularFile()) return null
                return Files.readAllBytes(target)
            }
            return bundled(relativePath)
        }

        internal fun parseQuery(rawQuery: String?): Map<String, String> {
            if (rawQuery.isNullOrBlank()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            for (pair in rawQuery.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                if (eq < 0) {
                    out[URLDecoder.decode(pair, Charsets.UTF_8)] = ""
                } else {
                    val k = URLDecoder.decode(pair.substring(0, eq), Charsets.UTF_8)
                    val v = URLDecoder.decode(pair.substring(eq + 1), Charsets.UTF_8)
                    out[k] = v
                }
            }
            return out
        }

        internal fun contentTypeOf(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
            "html" -> "text/html; charset=UTF-8"
            "js", "mjs" -> "application/javascript; charset=UTF-8"
            "css" -> "text/css; charset=UTF-8"
            "json" -> "application/json; charset=UTF-8"
            "webmanifest" -> "application/manifest+json; charset=UTF-8"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "ico" -> "image/x-icon"
            else -> "application/octet-stream"
        }
    }
}
