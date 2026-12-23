package dev.myair.http

import dev.myair.store.Variant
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
        val req = parseStartSessionRequest("""{"branch":"feature/Shop-123","dest":"master","prompt":"Review PR #42","repo":"acme/shop-cloud"}""")
        assertEquals("feature/Shop-123", req.branch)
        assertEquals("master", req.dest)
        assertEquals("Review PR #42", req.prompt)
        assertEquals("acme/shop-cloud", req.repo)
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
    fun `parseStartSessionRequest supports canvas and review kinds without prompt`() {
        val canvas = parseStartSessionRequest("""{"branch":"feat/ui","kind":"canvas","model":"opus","effort":"high"}""")
        assertEquals("canvas", canvas.kind)
        assertNull(canvas.prompt)
        assertEquals("opus", canvas.model)
        assertEquals("high", canvas.effort)
        assertEquals(listOf(Variant("opus", "high")), canvas.launchVariants())

        val review = parseStartSessionRequest("""{"branch":"feat/api","kind":"review","prNumber":42}""")
        assertEquals("review", review.kind)
        assertEquals(42, review.prNumber)
        assertEquals(listOf<Variant?>(null), review.launchVariants())

        val quick = parseStartSessionRequest("""{"branch":"feat/retry","kind":"quick-review","dest":"main","prNumber":418,"model":"opus","effort":"high"}""")
        assertEquals("quick-review", quick.kind)
        assertEquals("main", quick.dest)
        assertEquals(418, quick.prNumber)
        assertEquals("opus", quick.model)
        assertEquals("high", quick.effort)

        val quickDefault = parseStartSessionRequest("""{"branch":"feat/retry"}""", defaultKind = "quick-review")
        assertEquals("quick-review", quickDefault.kind)
    }

    @Test
    fun `parseStartSessionRequest parses multiple variants and rejects invalid combinations`() {
        val req = parseStartSessionRequest(
            """{"branch":"feat/x","prompt":"Check","variants":[{"model":"opus","effort":"high"},{"model":"sonnet","effort":"medium"}]}""",
        )
        assertEquals(listOf(Variant("opus", "high"), Variant("sonnet", "medium")), req.launchVariants())

        // invalid kind
        assertThrows<IllegalArgumentException> { parseStartSessionRequest("""{"branch":"main","kind":"bot","prompt":"hi"}""") }
        // invalid effort
        assertThrows<IllegalArgumentException> { parseStartSessionRequest("""{"branch":"main","effort":"extreme","prompt":"hi"}""") }
        // both variants and single model/effort
        assertThrows<IllegalArgumentException> {
            parseStartSessionRequest("""{"branch":"main","prompt":"hi","model":"opus","variants":[{"model":"sonnet"}]}""")
        }
        // duplicate variants
        assertThrows<IllegalArgumentException> {
            parseStartSessionRequest("""{"branch":"main","prompt":"hi","variants":[{"model":"opus","effort":"high"},{"model":"opus","effort":"high"}]}""")
        }
        // empty variant object
        assertThrows<IllegalArgumentException> {
            parseStartSessionRequest("""{"branch":"main","prompt":"hi","variants":[{}]}""")
        }
        // invalid prNumber
        assertThrows<IllegalArgumentException> {
            parseStartSessionRequest("""{"branch":"main","kind":"review","prNumber":0}""")
        }
    }

    @Test
    fun `remoteMatchesRepo handles https and ssh urls with or without dot git`() {
        assertTrue(remoteMatchesRepo("https://bitbucket.org/acme/shop-cloud.git", "acme/shop-cloud"))
        assertTrue(remoteMatchesRepo("https://user@bitbucket.org/acme/shop-cloud", "acme/shop-cloud"))
        assertTrue(remoteMatchesRepo("git@bitbucket.org:acme/shop-cloud.git", "acme/shop-cloud"))
        assertTrue(remoteMatchesRepo("git@bitbucket.org:Acme/Shop-Cloud.git", "acme/shop-cloud"))
        assertFalse(remoteMatchesRepo("git@bitbucket.org:acme/other-repo.git", "acme/shop-cloud"))
        assertFalse(remoteMatchesRepo(null, "acme/shop-cloud"))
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
