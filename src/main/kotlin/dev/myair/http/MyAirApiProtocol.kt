package dev.myair.http

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import dev.myair.store.EFFORTS
import dev.myair.store.Variant
import java.security.MessageDigest
import java.security.SecureRandom

/** HTTP header carrying the shared secret configured in Settings › Tools › My Air. */
const val API_TOKEN_HEADER = "X-My-Air-Token"

/** Supported session kinds for `POST /api/my-air/sessions/start`. */
val SESSION_KINDS = setOf("session", "canvas", "review", "quick-review")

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
    val kind: String = "session",
    val prNumber: Int? = null,
    val model: String? = null,
    val effort: String? = null,
    val variants: List<Variant> = emptyList(),
) {
    /** The model/effort pairs to launch: one session per returned [Variant] (or a single default session). */
    fun launchVariants(): List<Variant?> =
        if (variants.isNotEmpty()) variants
        else if (model != null || effort != null) listOf(Variant(model, effort))
        else listOf(null)
}

/** Success response of `POST /api/my-air/sessions/start`. */
data class StartSessionResponse(
    val sessionId: String,
    val cwd: String,
    val project: String,
    val branch: String,
    val folderId: String? = null,
    val kind: String = "session",
    val sessions: List<StartSessionResponse>? = null,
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
    val models: List<String> = emptyList(),
    val efforts: List<String> = EFFORTS,
    val kinds: List<String> = SESSION_KINDS.sorted(),
)

/** Error payload returned on 4xx/5xx responses. */
data class ApiErrorResponse(
    val code: String,
    val message: String,
)

private val gson: Gson = GsonBuilder().disableHtmlEscaping().create()
private val START_KEYS = setOf(
    "branch", "dest", "prompt", "repo", "dir", "preset", "profile", "fetch",
    "kind", "prNumber", "model", "effort", "variants",
)
private val VARIANT_KEYS = setOf("model", "effort")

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

/** Parses and validates the JSON body of `POST /api/my-air/sessions/start` (or `/quick-review` with [defaultKind]). */
fun parseStartSessionRequest(body: String, defaultKind: String = "session"): StartSessionRequest {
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

    fun optPositiveInt(key: String): Int? {
        val el = obj.get(key) ?: return null
        if (el.isJsonNull) return null
        require(el.isJsonPrimitive && el.asJsonPrimitive.isNumber) { "'$key' must be a positive integer." }
        val num = el.asJsonPrimitive.asDouble
        require(num % 1.0 == 0.0 && num > 0 && num <= Int.MAX_VALUE) { "'$key' must be a positive integer." }
        return num.toInt()
    }

    fun optVariants(): List<Variant> {
        val el = obj.get("variants") ?: return emptyList()
        if (el.isJsonNull) return emptyList()
        require(el.isJsonArray) { "'variants' must be a JSON array." }
        val result = el.asJsonArray.mapIndexed { idx, item ->
            require(item.isJsonObject) { "'variants[$idx]' must be a JSON object." }
            val vObj = item.asJsonObject
            val vUnknown = vObj.keySet() - VARIANT_KEYS
            require(vUnknown.isEmpty()) { "Unexpected fields in 'variants[$idx]': ${vUnknown.sorted().joinToString()}" }
            fun vOptString(k: String): String? {
                val vel = vObj.get(k) ?: return null
                if (vel.isJsonNull) return null
                require(vel.isJsonPrimitive && vel.asJsonPrimitive.isString) { "'variants[$idx].$k' must be a string." }
                return vel.asString.trim().ifEmpty { null }
            }
            val model = vOptString("model")
            val effort = vOptString("effort")
            require(model != null || effort != null) { "'variants[$idx]' must specify 'model' or 'effort'." }
            require(effort == null || effort in EFFORTS) { "'variants[$idx].effort' must be one of: ${EFFORTS.joinToString()}." }
            Variant(model, effort)
        }
        require(result.toSet().size == result.size) { "'variants' contains duplicate model/effort pairs." }
        return result
    }

    val branch = requireNotNull(optString("branch")) { "'branch' is required." }
    require(!branch.startsWith("-")) { "Invalid branch name '$branch'." }
    val dest = optString("dest")
    require(dest == null || !dest.startsWith("-")) { "Invalid dest branch name '$dest'." }
    val kind = optString("kind") ?: defaultKind
    require(kind in SESSION_KINDS) { "'kind' must be one of: ${SESSION_KINDS.sorted().joinToString()}." }
    val prompt = optString("prompt")
    val preset = optString("preset")
    if (kind == "session") {
        require(prompt != null || preset != null) { "Either 'prompt' or 'preset' is required." }
    }
    val model = optString("model")
    val effort = optString("effort")
    require(effort == null || effort in EFFORTS) { "'effort' must be one of: ${EFFORTS.joinToString()}." }
    val variants = optVariants()
    require(variants.isEmpty() || (model == null && effort == null)) {
        "Specify either 'variants' or 'model'/'effort', not both."
    }

    return StartSessionRequest(
        branch = branch,
        dest = dest,
        prompt = prompt,
        repo = optString("repo"),
        dir = optString("dir"),
        preset = preset,
        profile = optString("profile"),
        fetch = optBool("fetch", true),
        kind = kind,
        prNumber = optPositiveInt("prNumber"),
        model = model,
        effort = effort,
        variants = variants,
    )
}

fun toJson(value: Any): String = gson.toJson(value)

/**
 * Matches a remote URL (HTTPS or SSH, with or without `.git`) against a repository slug such as `acme/shop-cloud`.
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

/** True when an HTTP `Host` header targets the local loopback interface (`127.0.0.1`, `localhost`, or `[::1]`). */
fun isLoopbackHost(hostHeader: String?): Boolean {
    val raw = hostHeader?.trim()?.lowercase()?.ifEmpty { return false } ?: return false
    val host = if (raw.startsWith("[")) {
        val end = raw.indexOf(']')
        if (end < 0) return false
        val rest = raw.substring(end + 1)
        if (rest.isNotEmpty() && (!rest.startsWith(":") || rest.drop(1).any { !it.isDigit() })) return false
        raw.substring(1, end)
    } else {
        val colon = raw.indexOf(':')
        if (colon >= 0) {
            val port = raw.substring(colon + 1)
            if (port.isEmpty() || port.any { !it.isDigit() }) return false
            raw.substring(0, colon)
        } else {
            raw
        }
    }
    return host == "127.0.0.1" || host == "localhost" || host == "::1"
}

/** True when an HTTP `Origin` header comes from a Chromium or Firefox browser extension. */
fun isBrowserExtensionOrigin(origin: String?): Boolean {
    val raw = origin?.trim()?.lowercase() ?: return false
    val prefix = when {
        raw.startsWith("chrome-extension://") -> "chrome-extension://"
        raw.startsWith("moz-extension://") -> "moz-extension://"
        else -> return false
    }
    val id = raw.removePrefix(prefix)
    return id.isNotEmpty() && '/' !in id
}
