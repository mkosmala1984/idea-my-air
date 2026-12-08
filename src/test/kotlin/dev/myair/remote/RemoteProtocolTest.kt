package dev.myair.remote

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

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

    @Test
    fun `saveRemoteImage validates mime, decodes base64, writes file, and returns mention`(@TempDir tempDir: Path) {
        val raw = byteArrayOf(1, 2, 3, 4)
        val b64 = Base64.getEncoder().encodeToString(raw)
        val req = parseUploadImageRequest("""{"filename":"shot.png","mimeType":"image/png","dataBase64":"data:image/png;base64,$b64"}""")
        val res = saveRemoteImage(req, tempDir)
        assertTrue(res.ok)
        assertTrue(res.path.endsWith(".png"))
        assertTrue(res.mention.startsWith("@"))
        assertEquals(raw.toList(), Files.readAllBytes(Path.of(res.path)).toList())

        assertThrows(IllegalArgumentException::class.java) {
            parseUploadImageRequest("""{"mimeType":"application/pdf","dataBase64":"$b64"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            saveRemoteImage(UploadImageRequest(mimeType = "image/png", dataBase64 = "!!!not-base64!!!"), tempDir)
        }
    }

    @Test
    fun `parseAnswerPlanQuestionsRequest, validateRelativeRepoPath, and parseTailscaleDnsName`() {
        val answers = parseAnswerPlanQuestionsRequest("""{"answers":{"Q1":"Option A","Q2":"Custom"},"sessionId":"s-1"}""")
        assertEquals(mapOf("Q1" to "Option A", "Q2" to "Custom"), answers.answers)
        assertEquals("s-1", answers.sessionId)
        assertThrows(IllegalArgumentException::class.java) { parseAnswerPlanQuestionsRequest("""{"answers":{}}""") }
        assertThrows(IllegalArgumentException::class.java) { parseAnswerPlanQuestionsRequest("""{"answers":{"Q1":"  "}}""") }

        assertEquals("src/Main.kt", validateRelativeRepoPath("src\\Main.kt"))
        assertThrows(IllegalArgumentException::class.java) { validateRelativeRepoPath("../secret") }
        assertThrows(IllegalArgumentException::class.java) { validateRelativeRepoPath("--flag") }
        assertThrows(IllegalArgumentException::class.java) { validateRelativeRepoPath("C:/Windows/win.ini") }

        assertEquals(
            "my-pc.tail1234.ts.net",
            parseTailscaleDnsName("""{"Self":{"DNSName":"my-pc.tail1234.ts.net."}}"""),
        )
        assertNull(parseTailscaleDnsName("""{"Self":{}}"""))
        assertEquals("https://my-pc.tail1234.ts.net/#pair=abc", RemoteAuth.pairingUrlFromBase("https://my-pc.tail1234.ts.net/", "abc"))

        assertTrue(parsePinRequest("""{"pinned":true}""").pinned)
        assertFalse(parsePinRequest("""{"pinned":false}""").pinned)
        assertThrows(IllegalArgumentException::class.java) { parsePinRequest("""{}""") }
    }
}
