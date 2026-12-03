package dev.myair.remote

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import java.net.Inet4Address
import java.net.NetworkInterface

/** Default TCP port for the My Air Remote Control server. */
const val DEFAULT_REMOTE_PORT = 7890

/** Cookie name holding an authenticated remote session id. */
const val REMOTE_SESSION_COOKIE = "myair_remote_session"

/** Attention counts shown in the remote app header/tabs. */
data class RemoteCountsDto(
    val needsInput: Int,
    val unread: Int,
    val working: Int,
)

/** Summary of a single Claude Code session for the Android PWA. */
data class RemoteSessionDto(
    val id: String,
    val title: String,
    val project: String,
    val projectName: String,
    val cwd: String,
    val branch: String?,
    val profile: String,
    val status: String,
    val unread: Boolean,
    val pinned: Boolean,
    val settled: Boolean,
    val asks: Boolean,
    val openInIde: Boolean,
    val runningOutside: Boolean,
    val lastMessageEpochMs: Long,
    val briefGoal: String? = null,
    val briefCurrentTask: String? = null,
    val briefDone: Int = 0,
    val briefTotal: Int = 0,
    val folderId: String? = null,
)

/** Summary of a folder from `structure.json`. */
data class RemoteFolderDto(
    val id: String,
    val name: String,
    val parentId: String?,
    val boundDirs: List<String>,
)

/** Open IDE project available as a target for new sessions. */
data class RemoteProjectDto(
    val name: String,
    val path: String,
)

/** Saved session configuration from `presets.json`. */
data class RemotePresetDto(
    val name: String,
    val model: String? = null,
    val effort: String? = null,
    val worktree: Boolean = false,
    val profile: String? = null,
    val dir: String? = null,
)

/** Full state snapshot returned by `GET /api/remote/state`. */
data class RemoteStateResponse(
    val generatedAtEpochMs: Long,
    val counts: RemoteCountsDto,
    val sessions: List<RemoteSessionDto>,
    val folders: List<RemoteFolderDto>,
    val projects: List<RemoteProjectDto>,
    val presets: List<RemotePresetDto>,
    val profiles: List<String>,
)

/** Conversation turns returned by `GET /api/remote/sessions/{id}/messages`. */
data class TranscriptFeedResponse(
    val sessionId: String,
    val offset: Long,
    val turns: List<FeedTurn>,
    val pendingPrompt: String? = null,
    val pendingPromptTimestamp: String? = null,
)

/** Terminal TUI text snapshot returned by `GET /api/remote/sessions/{id}/screen`. */
data class ScreenSnapshotResponse(
    val available: Boolean,
    val lines: List<String>,
    val status: String,
    val reason: String? = null,
)

/** Response for `GET /api/remote/projects/branches`. */
data class ProjectBranchesResponse(
    val projectDir: String,
    val current: String?,
    val branches: List<String>,
)

/** Generic action acknowledgement for `POST` endpoints. */
data class RemoteActionResponse(
    val ok: Boolean,
    val sessionId: String? = null,
    val message: String? = null,
)

/** Error payload returned on 4xx/5xx responses. */
data class RemoteErrorResponse(
    val code: String,
    val message: String,
)

/** Body of `POST /api/remote/pair`. */
data class PairRequest(val token: String)

/** Body of `POST /api/remote/sessions/{id}/reply`. */
data class ReplyRequest(val text: String)

/** Body of `POST /api/remote/sessions/{id}/keys`. */
data class KeysRequest(val key: String? = null, val text: String? = null)

/** Body of `POST /api/remote/sessions/start`. */
data class StartRemoteSessionRequest(
    val projectDir: String,
    val folderId: String? = null,
    val preset: String? = null,
    val prompt: String? = null,
    val worktree: Boolean = false,
    val baseBranch: String? = null,
    val profile: String? = null,
)

/** Exception thrown by [RemoteBackend] implementations to map cleanly to HTTP error responses. */
class RemoteApiException(
    val status: Int,
    val code: String,
    override val message: String,
) : RuntimeException(message)

private val remoteGson: Gson = GsonBuilder().disableHtmlEscaping().create()

private val PAIR_KEYS = setOf("token")
private val REPLY_KEYS = setOf("text")
private val KEYS_KEYS = setOf("key", "text")
private val START_REMOTE_KEYS = setOf("projectDir", "folderId", "preset", "prompt", "worktree", "baseBranch", "profile")

fun remoteToJson(value: Any): String = remoteGson.toJson(value)

private fun parseObject(body: String, allowedKeys: Set<String>): com.google.gson.JsonObject {
    val root = try {
        JsonParser.parseString(body)
    } catch (e: JsonParseException) {
        throw IllegalArgumentException("Invalid JSON body: ${e.message}", e)
    }
    require(root.isJsonObject) { "Request body must be a JSON object." }
    val obj = root.asJsonObject
    val unknown = obj.keySet() - allowedKeys
    require(unknown.isEmpty()) { "Unexpected fields: ${unknown.sorted().joinToString()}" }
    return obj
}

private fun com.google.gson.JsonObject.optString(key: String, trim: Boolean = true): String? {
    val el = get(key) ?: return null
    if (el.isJsonNull) return null
    require(el.isJsonPrimitive && el.asJsonPrimitive.isString) { "'$key' must be a string." }
    val raw = el.asString
    return if (trim) raw.trim().ifEmpty { null } else raw.ifEmpty { null }
}

private fun com.google.gson.JsonObject.optBool(key: String, default: Boolean): Boolean {
    val el = get(key) ?: return default
    if (el.isJsonNull) return default
    require(el.isJsonPrimitive && el.asJsonPrimitive.isBoolean) { "'$key' must be a boolean." }
    return el.asBoolean
}

fun parsePairRequest(body: String): PairRequest {
    val obj = parseObject(body, PAIR_KEYS)
    val token = requireNotNull(obj.optString("token")) { "'token' is required." }
    return PairRequest(token)
}

fun parseReplyRequest(body: String): ReplyRequest {
    val obj = parseObject(body, REPLY_KEYS)
    val text = requireNotNull(obj.optString("text", trim = false)) { "'text' is required." }
    require(text.isNotBlank()) { "'text' must not be blank." }
    return ReplyRequest(text)
}

fun parseKeysRequest(body: String): KeysRequest {
    val obj = parseObject(body, KEYS_KEYS)
    val key = obj.optString("key")
    val text = obj.optString("text", trim = false)
    require(key != null || text != null) { "Either 'key' or 'text' is required." }
    require(key == null || text == null) { "Specify only one of 'key' or 'text'." }
    return KeysRequest(key = key, text = text)
}

fun parseStartRemoteSessionRequest(body: String): StartRemoteSessionRequest {
    val obj = parseObject(body, START_REMOTE_KEYS)
    val projectDir = requireNotNull(obj.optString("projectDir")) { "'projectDir' is required." }
    val worktree = obj.optBool("worktree", false)
    val baseBranch = obj.optString("baseBranch")
    require(baseBranch == null || !baseBranch.startsWith("-")) { "Invalid branch name '$baseBranch'." }
    if (worktree) {
        requireNotNull(baseBranch) { "'baseBranch' is required when 'worktree' is true." }
    }
    return StartRemoteSessionRequest(
        projectDir = projectDir,
        folderId = obj.optString("folderId"),
        preset = obj.optString("preset"),
        prompt = obj.optString("prompt", trim = false)?.takeIf { it.isNotBlank() },
        worktree = worktree,
        baseBranch = baseBranch,
        profile = obj.optString("profile"),
    )
}

/** Maps a named remote TUI key (or literal text) to the VT escape sequence sent to Ghostty/Claude. */
fun resolveKeySequence(request: KeysRequest): String {
    if (request.text != null) return request.text
    return when (request.key?.lowercase()) {
        "enter" -> "\r"
        "esc", "escape" -> "\u001b"
        "up" -> "\u001b[A"
        "down" -> "\u001b[B"
        "right" -> "\u001b[C"
        "left" -> "\u001b[D"
        "tab" -> "\t"
        "shift_tab" -> "\u001b[Z"
        "space" -> " "
        "backspace" -> "\u007f"
        "ctrl_c" -> "\u0003"
        "ctrl_d" -> "\u0004"
        "1", "2", "3", "4", "5", "y", "n" -> request.key.lowercase()
        else -> throw IllegalArgumentException("Unknown key '${request.key}'.")
    }
}

/** Returns candidate non-loopback IPv4 addresses of this machine, preferring private LAN ranges first. */
fun detectLanAddresses(): List<String> {
    val result = mutableListOf<String>()
    val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return emptyList()
    while (interfaces.hasMoreElements()) {
        val iface = interfaces.nextElement()
        val up = runCatching { iface.isUp && !iface.isLoopback && !iface.isVirtual }.getOrDefault(false)
        if (!up) continue
        val name = iface.displayName.orEmpty().lowercase()
        if ("vethernet" in name || "wsl" in name || "docker" in name || "hyper-v" in name || "virtualbox" in name) continue
        val addrs = iface.inetAddresses
        while (addrs.hasMoreElements()) {
            val addr = addrs.nextElement()
            if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                result.add(addr.hostAddress)
            }
        }
    }
    return result.distinct().sortedBy { ip ->
        when {
            ip.startsWith("192.168.") -> 0
            ip.startsWith("10.") -> 1
            ip.startsWith("172.") -> 2
            ip.startsWith("100.") -> 3 // Tailscale CGNAT
            else -> 4
        }
    }
}
