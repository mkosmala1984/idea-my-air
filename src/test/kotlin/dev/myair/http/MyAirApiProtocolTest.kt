package dev.myair.http

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MyAirApiProtocolTest {
    @Test
    fun `generated api tokens are 64 hex chars and validate in constant time`() {
        val token = generateApiToken()
        assertEquals(64, token.length)
        assertTrue(token.all { it in '0'..'9' || it in 'a'..'f' })
        assertTrue(isValidApiToken(token, token))
        assertFalse(isValidApiToken(token, token.dropLast(1) + if (token.last() == 'a') 'b' else 'a'))
        assertFalse(isValidApiToken(token, ""))
        assertFalse(isValidApiToken("", token))
        assertFalse(isValidApiToken(null, token))
    }

    @Test
    fun `parseStartSessionRequest reads valid payload with defaults`() {
        val req = parseStartSessionRequest("""{"branch":"feature/RTM-123","dest":"master","prompt":"Review PR #42","repo":"deviniti/rtm-cloud"}""")
        assertEquals("feature/RTM-123", req.branch)
        assertEquals("master", req.dest)
        assertEquals("Review PR #42", req.prompt)
        assertEquals("deviniti/rtm-cloud", req.repo)
        assertNull(req.dir)
        assertNull(req.preset)
        assertTrue(req.fetch)
    }

    @Test
    fun `parseStartSessionRequest allows preset without prompt`() {
        val req = parseStartSessionRequest("""{"branch":"fix/ci","preset":"Code Review","fetch":false}""")
        assertEquals("fix/ci", req.branch)
        assertNull(req.prompt)
        assertEquals("Code Review", req.preset)
        assertFalse(req.fetch)
    }

    @Test
    fun `parseStartSessionRequest rejects flags, missing prompt and unknown fields`() {
        assertThrows<IllegalArgumentException> { parseStartSessionRequest("""{"branch":"--upload-pack=evil","prompt":"hi"}""") }
        assertThrows<IllegalArgumentException> { parseStartSessionRequest("""{"branch":"main","dest":"-bad","prompt":"hi"}""") }
        assertThrows<IllegalArgumentException> { parseStartSessionRequest("""{"branch":"main"}""") }
        assertThrows<IllegalArgumentException> { parseStartSessionRequest("""{"branch":"main","prompt":"hi","extra":1}""") }
    }

    @Test
    fun `remoteMatchesRepo handles https and ssh urls with or without dot git`() {
        assertTrue(remoteMatchesRepo("https://bitbucket.org/deviniti/rtm-cloud.git", "deviniti/rtm-cloud"))
        assertTrue(remoteMatchesRepo("https://user@bitbucket.org/deviniti/rtm-cloud", "deviniti/rtm-cloud"))
        assertTrue(remoteMatchesRepo("git@bitbucket.org:deviniti/rtm-cloud.git", "deviniti/rtm-cloud"))
        assertTrue(remoteMatchesRepo("git@bitbucket.org:Deviniti/RTM-Cloud.git", "deviniti/rtm-cloud"))
        assertFalse(remoteMatchesRepo("git@bitbucket.org:deviniti/other-repo.git", "deviniti/rtm-cloud"))
        assertFalse(remoteMatchesRepo(null, "deviniti/rtm-cloud"))
    }

    @Test
    fun `resolveBranchRef prefers origin branch over local branch`() {
        assertEquals("origin/feat", resolveBranchRef("feat", listOf("feat", "origin/feat", "main")))
        assertEquals("feat", resolveBranchRef("feat", listOf("feat", "main")))
        assertNull(resolveBranchRef("missing", listOf("feat", "main")))
    }

    @Test
    fun `resolveDestRef prefers origin dest and returns null when blank`() {
        assertEquals("origin/master", resolveDestRef("master", listOf("master", "origin/master")))
        assertEquals("master", resolveDestRef("master", listOf("master")))
        assertNull(resolveDestRef(null, listOf("master")))
        assertNull(resolveDestRef("   ", listOf("master")))
    }

    @Test
    fun `isLoopbackHost accepts localhost and loopback addresses with optional port`() {
        assertTrue(isLoopbackHost("127.0.0.1:63342"))
        assertTrue(isLoopbackHost("127.0.0.1"))
        assertTrue(isLoopbackHost("localhost:63342"))
        assertTrue(isLoopbackHost("LOCALHOST"))
        assertTrue(isLoopbackHost("[::1]:63342"))
        assertTrue(isLoopbackHost("[::1]"))
        assertFalse(isLoopbackHost("evil.com:63342"))
        assertFalse(isLoopbackHost("127.0.0.1.evil.com"))
        assertFalse(isLoopbackHost("127.0.0.1:abc"))
        assertFalse(isLoopbackHost(""))
        assertFalse(isLoopbackHost(null))
    }

    @Test
    fun `isBrowserExtensionOrigin accepts chrome and firefox extension origins only`() {
        assertTrue(isBrowserExtensionOrigin("chrome-extension://eghpdlediiekdpgengehlebiccjbkkik"))
        assertTrue(isBrowserExtensionOrigin("moz-extension://12345678-1234-1234-1234-123456789abc"))
        assertFalse(isBrowserExtensionOrigin("chrome-extension://"))
        assertFalse(isBrowserExtensionOrigin("chrome-extension://id/path"))
        assertFalse(isBrowserExtensionOrigin("https://bitbucket.org"))
        assertFalse(isBrowserExtensionOrigin("http://127.0.0.1:63342"))
        assertFalse(isBrowserExtensionOrigin(null))
    }
}
