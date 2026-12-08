package dev.myair.remote

import dev.myair.http.generateApiToken
import dev.myair.http.isValidApiToken
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory store of paired browser session cookies for [RemoteServer].
 * Tokens are checked in constant time; regenerating the remote token calls [revokeAll] so paired devices must re-pair.
 */
class RemoteAuth(
    private val tokenProvider: () -> String?,
    private val random: SecureRandom = SecureRandom(),
) {
    private val sessions = ConcurrentHashMap.newKeySet<String>()

    /** True when [provided] matches the configured remote token. */
    fun isValidToken(provided: String?): Boolean = isValidApiToken(tokenProvider(), provided)

    /** Issues a new session cookie id after verifying [providedToken], or returns null on mismatch. */
    fun pair(providedToken: String?): String? {
        if (!isValidToken(providedToken)) return null
        val id = generateApiToken(random)
        sessions.add(id)
        return id
    }

    /** True when the request carries either a valid `X-My-Air-Token` header or a paired session cookie. */
    fun isAuthorized(headerToken: String?, cookieHeader: String?): Boolean {
        if (isValidToken(headerToken)) return true
        val cookieId = extractCookie(cookieHeader, REMOTE_SESSION_COOKIE) ?: return false
        return cookieId in sessions
    }

    /** Invalidates every paired device session cookie. */
    fun revokeAll() {
        sessions.clear()
    }

    companion object {
        /** Extracts [name]'s value from an HTTP `Cookie` header. */
        fun extractCookie(cookieHeader: String?, name: String): String? {
            if (cookieHeader.isNullOrBlank()) return null
            for (part in cookieHeader.split(';')) {
                val trimmed = part.trim()
                val eq = trimmed.indexOf('=')
                if (eq <= 0) continue
                if (trimmed.substring(0, eq).trim() == name) {
                    return trimmed.substring(eq + 1).trim().ifEmpty { null }
                }
            }
            return null
        }

        /** Builds the QR/link URL that auto-pairs the Android PWA on first open. */
        fun pairingUrl(host: String, port: Int, token: String): String {
            val encoded = URLEncoder.encode(token, Charsets.UTF_8)
            return "http://$host:$port/#pair=$encoded"
        }

        /** Builds a pairing URL from an explicit base URL (e.g. `https://my-pc.tail1234.ts.net`). */
        fun pairingUrlFromBase(baseUrl: String, token: String): String {
            val clean = baseUrl.trim().trimEnd('/')
            val encoded = URLEncoder.encode(token, Charsets.UTF_8)
            return "$clean/#pair=$encoded"
        }
    }
}
