package dev.myair.http

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import java.security.MessageDigest
import java.security.SecureRandom

/** HTTP header carrying the shared secret configured in Settings › Tools › My Air. */
const val API_TOKEN_HEADER = "X-My-Air-Token"

/** Request body of `POST /api/my-air/sessions/start`. */
data class StartSessionRequest(
    val branch: String,
    val dest: String? = null,
    val prompt: String? = null,
    val repo: String? = null,
    val dir: String? = null,
    val preset: String? = null,
    val profile: String? = null,
    val fetch: Boolean = true,
)

/** Success response of `POST /api/my-air/sessions/start`. */
data class StartSessionResponse(
    val sessionId: String,
    val cwd: String,
    val project: String,
    val branch: String,
)

/** Summary of an open IDE project returned by `GET /api/my-air/health`. */
data class OpenProjectInfo(
    val name: String,
    val path: String,
    val remote: String? = null,
)

/** Response of `GET /api/my-air/health`. */
data class HealthResponse(
    val ok: Boolean,
    val port: Int,
    val projects: List<OpenProjectInfo>,
    val presets: List<String>,
)

/** Error payload returned on 4xx/5xx responses. */
data class ApiErrorResponse(
    val code: String,
    val message: String,
)

private val gson: Gson = GsonBuilder().disableHtmlEscaping().create()
private val START_KEYS = setOf("branch", "dest", "prompt", "repo", "dir", "preset", "profile", "fetch")

/** Generates a random 32-byte hex token for [API_TOKEN_HEADER]. */
fun generateApiToken(random: SecureRandom = SecureRandom()): String {
    val bytes = ByteArray(32)
    random.nextBytes(bytes)
    return bytes.joinToString("") { "%02x".format(it) }
}

/** Constant-time comparison of a request token against the configured token; blank tokens never match. */
fun isValidApiToken(expected: String?, provided: String?): Boolean {
    if (expected.isNullOrBlank() || provided.isNullOrBlank()) return false
    return MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), provided.toByteArray(Charsets.UTF_8))
}

/** Parses and validates the JSON body of `POST /api/my-air/sessions/start`. */
fun parseStartSessionRequest(body: String): StartSessionRequest {
    val root = try {
        JsonParser.parseString(body)
    } catch (e: JsonParseException) {
        throw IllegalArgumentException("Invalid JSON body: ${e.message}", e)
    }
    require(root.isJsonObject) { "Request body must be a JSON object." }
    val obj = root.asJsonObject
    val unknown = obj.keySet() - START_KEYS
    require(unknown.isEmpty()) { "Unexpected fields: ${unknown.sorted().joinToString()}" }

    fun optString(key: String): String? {
        val el = obj.get(key) ?: return null
        if (el.isJsonNull) return null
        require(el.isJsonPrimitive && el.asJsonPrimitive.isString) { "'$key' must be a string." }
        return el.asString.trim().ifEmpty { null }
    }

    fun optBool(key: String, default: Boolean): Boolean {
        val el = obj.get(key) ?: return default
        if (el.isJsonNull) return default
        require(el.isJsonPrimitive && el.asJsonPrimitive.isBoolean) { "'$key' must be a boolean." }
        return el.asBoolean
    }

    val branch = requireNotNull(optString("branch")) { "'branch' is required." }
    require(!branch.startsWith("-")) { "Invalid branch name '$branch'." }
    val dest = optString("dest")
    require(dest == null || !dest.startsWith("-")) { "Invalid dest branch name '$dest'." }
    val prompt = optString("prompt")
    val preset = optString("preset")
    require(prompt != null || preset != null) { "Either 'prompt' or 'preset' is required." }

    return StartSessionRequest(
        branch = branch,
        dest = dest,
        prompt = prompt,
        repo = optString("repo"),
        dir = optString("dir"),
        preset = preset,
        profile = optString("profile"),
        fetch = optBool("fetch", true),
    )
}

fun toJson(value: Any): String = gson.toJson(value)

/**
 * Matches a remote URL (HTTPS or SSH, with or without `.git`) against a repository slug such as `deviniti/rtm-cloud`.
 */
fun remoteMatchesRepo(remoteUrl: String?, repo: String): Boolean {
    if (remoteUrl.isNullOrBlank()) return false
    val slug = repo.trim().trim('/').removeSuffix(".git").lowercase()
    if (slug.isEmpty()) return false
    val normalized = remoteUrl.trim().replace('\\', '/').removeSuffix(".git").lowercase()
    return normalized.endsWith("/$slug") || normalized.endsWith(":$slug")
}

/**
 * Picks the ref in [branches] to check out for [branch]: prefers `origin/<branch>` when present (so a fresh
 * remote-tracking local branch is created or fast-forwarded), else local `<branch>`.
 */
fun resolveBranchRef(branch: String, branches: List<String>, remote: String = "origin"): String? {
    val remoteRef = "$remote/$branch"
    return when {
        remoteRef in branches -> remoteRef
        branch in branches -> branch
        else -> null
    }
}

/** Picks the ref in [branches] for a PR target branch [dest]: prefers `origin/<dest>`, else `<dest>`. */
fun resolveDestRef(dest: String?, branches: List<String>, remote: String = "origin"): String? {
    if (dest.isNullOrBlank()) return null
    val remoteRef = "$remote/$dest"
    return when {
        remoteRef in branches -> remoteRef
        dest in branches -> dest
        else -> null
    }
}
