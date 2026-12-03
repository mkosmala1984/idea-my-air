package dev.myair.remote

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RemoteProtocolTest {
    @Test
    fun `parseReplyRequest validates text and rejects unknown keys`() {
        assertEquals("hello\nworld", parseReplyRequest("""{"text":"hello\nworld"}""").text)
        assertThrows(IllegalArgumentException::class.java) { parseReplyRequest("""{"text":"   "}""") }
        assertThrows(IllegalArgumentException::class.java) { parseReplyRequest("""{"text":"ok","extra":1}""") }
    }

    @Test
    fun `parseKeysRequest and resolveKeySequence handle named keys and literal text`() {
        assertEquals("\r", resolveKeySequence(parseKeysRequest("""{"key":"enter"}""")))
        assertEquals("\u001b", resolveKeySequence(parseKeysRequest("""{"key":"esc"}""")))
        assertEquals("\u001b[A", resolveKeySequence(parseKeysRequest("""{"key":"up"}""")))
        assertEquals("\u001b[B", resolveKeySequence(parseKeysRequest("""{"key":"down"}""")))
        assertEquals("\u0003", resolveKeySequence(parseKeysRequest("""{"key":"ctrl_c"}""")))
        assertEquals("2", resolveKeySequence(parseKeysRequest("""{"key":"2"}""")))
        assertEquals("custom", resolveKeySequence(parseKeysRequest("""{"text":"custom"}""")))

        assertThrows(IllegalArgumentException::class.java) { parseKeysRequest("""{}""") }
        assertThrows(IllegalArgumentException::class.java) { parseKeysRequest("""{"key":"enter","text":"a"}""") }
        assertThrows(IllegalArgumentException::class.java) { resolveKeySequence(KeysRequest(key = "f99")) }
    }

    @Test
    fun `parseStartRemoteSessionRequest validates worktree baseBranch and rejects flag injection`() {
        val plain = parseStartRemoteSessionRequest("""{"projectDir":"E:/repo","prompt":"Check status"}""")
        assertEquals("E:/repo", plain.projectDir)
        assertEquals("Check status", plain.prompt)
        assertFalse(plain.worktree)

        val wt = parseStartRemoteSessionRequest("""{"projectDir":"E:/repo","worktree":true,"baseBranch":"main","preset":"fast"}""")
        assertTrue(wt.worktree)
        assertEquals("main", wt.baseBranch)
        assertEquals("fast", wt.preset)

        assertThrows(IllegalArgumentException::class.java) {
            parseStartRemoteSessionRequest("""{"projectDir":"E:/repo","worktree":true}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseStartRemoteSessionRequest("""{"projectDir":"E:/repo","worktree":true,"baseBranch":"--evil"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseStartRemoteSessionRequest("""{"projectDir":"E:/repo","unknown":true}""")
        }
    }

    @Test
    fun `RemoteAuth pairs with token, validates cookie, and revokes all`() {
        var currentToken = "secret-token-123"
        val auth = RemoteAuth({ currentToken })

        assertNull(auth.pair("wrong"))
        val cookie = auth.pair("secret-token-123")
        assertNotNull(cookie)
        assertTrue(auth.isAuthorized(null, "$REMOTE_SESSION_COOKIE=$cookie"))
        assertTrue(auth.isAuthorized("secret-token-123", null))
        assertFalse(auth.isAuthorized("wrong", null))
        assertFalse(auth.isAuthorized(null, "$REMOTE_SESSION_COOKIE=other"))

        auth.revokeAll()
        assertFalse(auth.isAuthorized(null, "$REMOTE_SESSION_COOKIE=$cookie"))
    }
}
