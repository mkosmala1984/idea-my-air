package dev.myair.remote

import dev.myair.http.API_TOKEN_HEADER
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

class RemoteServerTest {
    private class FakeBackend : RemoteBackend {
        val replies = CopyOnWriteArrayList<Pair<String, String>>()
        val keys = CopyOnWriteArrayList<Pair<String, String>>()
        val opened = CopyOnWriteArrayList<String>()

        override fun state() = RemoteStateResponse(
            generatedAtEpochMs = 1000L,
            counts = RemoteCountsDto(needsInput = 1, unread = 0, working = 1),
            sessions = listOf(
                RemoteSessionDto(
                    id = "s-1",
                    title = "Fix remote control",
                    project = "E:/dev/my-air",
                    projectName = "my-air",
                    cwd = "E:/dev/my-air",
                    branch = "android-remote-control",
                    profile = "default",
                    status = "NEEDS_INPUT",
                    unread = false,
                    pinned = true,
                    settled = false,
                    asks = true,
                    openInIde = true,
                    runningOutside = false,
                    lastMessageEpochMs = 1000L,
                ),
            ),
            folders = emptyList(),
            projects = listOf(RemoteProjectDto("my-air", "E:/dev/my-air")),
            presets = emptyList(),
            profiles = listOf("default"),
        )

        override fun messages(sessionId: String, afterOffset: Long) = TranscriptFeedResponse(
            sessionId = sessionId,
            offset = 42L,
            turns = listOf(FeedTurn(1, "hi", null, null, listOf("hello"), emptyList())),
        )

        override fun screen(sessionId: String) = ScreenSnapshotResponse(
            available = true,
            lines = listOf("Allow Bash?", "1. Yes", "2. No"),
            status = "NEEDS_INPUT",
        )

        override fun openSession(sessionId: String): RemoteActionResponse {
            opened.add(sessionId)
            return RemoteActionResponse(true, sessionId, "Opened")
        }

        override fun reply(sessionId: String, text: String): RemoteActionResponse {
            replies.add(sessionId to text)
            return RemoteActionResponse(true, sessionId, "Sent")
        }

        override fun sendKeys(sessionId: String, sequence: String): RemoteActionResponse {
            keys.add(sessionId to sequence)
            return RemoteActionResponse(true, sessionId, "Sent")
        }

        override fun markSeen(sessionId: String) = RemoteActionResponse(true, sessionId)
        override fun settle(sessionId: String) = RemoteActionResponse(true, sessionId)
        override fun startSession(request: StartRemoteSessionRequest) = RemoteActionResponse(true, "new-id", "Started")
        override fun branches(projectDir: String) = ProjectBranchesResponse(projectDir, "main", listOf("main", "dev"))
    }

    @Test
    fun `enforces auth, pairs via cookie, serves state, actions, static assets, and SSE`() {
        val backend = FakeBackend()
        val auth = RemoteAuth({ "test-secret" })
        val assets = mapOf(
            "index.html" to "<!doctype html><html><body>MyAirRemote</body></html>".toByteArray(),
            "manifest.webmanifest" to """{"name":"My Air"}""".toByteArray(),
        )
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

        RemoteServer("127.0.0.1", 0, auth, backend, staticLoader = { assets[it] }, heartbeatSeconds = 0).use { server ->
            val base = "http://127.0.0.1:${server.actualPort}"

            // Static PWA index & SPA fallback work without auth
            val indexRes = client.send(HttpRequest.newBuilder(URI("$base/")).GET().build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, indexRes.statusCode())
            assertTrue("MyAirRemote" in indexRes.body())

            val spaRes = client.send(HttpRequest.newBuilder(URI("$base/sessions/s-1")).GET().build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, spaRes.statusCode())
            assertTrue("MyAirRemote" in spaRes.body())

            // Unauthenticated API call is rejected
            val unauth = client.send(HttpRequest.newBuilder(URI("$base/api/remote/state")).GET().build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(401, unauth.statusCode())

            // Pair and receive session cookie
            val pairRes = client.send(
                HttpRequest.newBuilder(URI("$base/api/remote/pair"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("""{"token":"test-secret"}"""))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, pairRes.statusCode())
            val setCookie = pairRes.headers().firstValue("Set-Cookie").orElseThrow()
            val cookiePair = setCookie.substringBefore(';')

            // Authenticated state call with cookie
            val stateRes = client.send(
                HttpRequest.newBuilder(URI("$base/api/remote/state")).header("Cookie", cookiePair).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, stateRes.statusCode())
            assertTrue("Fix remote control" in stateRes.body())

            // Reply and keys via header token
            val replyRes = client.send(
                HttpRequest.newBuilder(URI("$base/api/remote/sessions/s-1/reply"))
                    .header(API_TOKEN_HEADER, "test-secret")
                    .POST(HttpRequest.BodyPublishers.ofString("""{"text":"Ship it"}"""))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, replyRes.statusCode())
            assertEquals(listOf("s-1" to "Ship it"), backend.replies)

            val keysRes = client.send(
                HttpRequest.newBuilder(URI("$base/api/remote/sessions/s-1/keys"))
                    .header("Cookie", cookiePair)
                    .POST(HttpRequest.BodyPublishers.ofString("""{"key":"enter"}"""))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, keysRes.statusCode())
            assertEquals(listOf("s-1" to "\r"), backend.keys)

            // SSE stream receives connected + broadcasted state event
            val sseRes = client.send(
                HttpRequest.newBuilder(URI("$base/api/remote/events")).header("Cookie", cookiePair).GET().build(),
                HttpResponse.BodyHandlers.ofInputStream(),
            )
            assertEquals(200, sseRes.statusCode())
            BufferedReader(InputStreamReader(sseRes.body())).use { reader ->
                assertEquals("event: connected", reader.readLine())
                assertEquals("""data: {"ok":true}""", reader.readLine())
                assertEquals("", reader.readLine())

                server.broadcast("state", mapOf("version" to 2))
                assertEquals("event: state", reader.readLine())
                assertEquals("""data: {"version":2}""", reader.readLine())
            }
        }
    }
}
