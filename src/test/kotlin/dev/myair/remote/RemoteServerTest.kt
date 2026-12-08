package dev.myair.remote

import dev.myair.http.API_TOKEN_HEADER
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

class RemoteServerTest {
    private class FakeBackend : RemoteBackend {
        val replies = CopyOnWriteArrayList<Pair<String, String>>()
        val keys = CopyOnWriteArrayList<Pair<String, String>>()
        val opened = CopyOnWriteArrayList<String>()
        val pinned = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val planAnswers = CopyOnWriteArrayList<Pair<String, AnswerPlanQuestionsRequest>>()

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
        override fun setPinned(sessionId: String, pinned: Boolean): RemoteActionResponse {
            this.pinned.add(sessionId to pinned)
            return RemoteActionResponse(true, sessionId)
        }
        override fun startSession(request: StartRemoteSessionRequest) = RemoteActionResponse(true, "new-id", "Started")
        override fun branches(projectDir: String) = ProjectBranchesResponse(projectDir, "main", listOf("main", "dev"))
        override fun uploadImage(request: UploadImageRequest) = UploadImageResponse(true, "E:/img.png", "@E:/img.png")
        override fun gitStatus(sessionId: String) = RemoteGitStatusResponse(
            available = true,
            branch = "main",
            base = "main",
            files = listOf(RemoteGitFileDto("src/App.kt", "MODIFIED", 3, 1, "UNCOMMITTED")),
            uncommittedCount = 1,
            added = 3,
            removed = 1,
        )
        override fun gitDiff(sessionId: String, relativePath: String, scope: String) =
            RemoteGitDiffResponse(relativePath, "+added line\n-removed line", truncated = false)
        override fun folderPlan(folderId: String) = RemotePlanResponse(
            folderId = folderId,
            folderName = "Remote",
            questions = listOf(RemotePlanQuestionDto("Q1", "2026-12-03", "Use Tailscale?", false, listOf("Yes", "No"))),
            managerSessionId = "s-1",
        )
        override fun answerPlanQuestions(folderId: String, request: AnswerPlanQuestionsRequest): RemoteActionResponse {
            planAnswers.add(folderId to request)
            return RemoteActionResponse(true, request.sessionId ?: "s-1", "Sent")
        }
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

            // Image upload, git status/diff, and folder plan/answers
            val imgRes = client.send(
                HttpRequest.newBuilder(URI("$base/api/remote/images"))
                    .header("Cookie", cookiePair)
                    .POST(HttpRequest.BodyPublishers.ofString("""{"mimeType":"image/png","dataBase64":"AQID"}"""))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, imgRes.statusCode())
            assertTrue("@E:/img.png" in imgRes.body())

            val gitRes = client.send(
                HttpRequest.newBuilder(URI("$base/api/remote/sessions/s-1/git")).header("Cookie", cookiePair).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, gitRes.statusCode())
            assertTrue("src/App.kt" in gitRes.body())

            val diffRes = client.send(
                HttpRequest.newBuilder(URI("$base/api/remote/sessions/s-1/git/diff?path=src/App.kt&scope=branch"))
                    .header("Cookie", cookiePair).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, diffRes.statusCode())
            assertTrue("+added line" in diffRes.body())

            val badDiffRes = client.send(
                HttpRequest.newBuilder(URI("$base/api/remote/sessions/s-1/git/diff?path=../secret"))
                    .header("Cookie", cookiePair).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(400, badDiffRes.statusCode())

            val planRes = client.send(
                HttpRequest.newBuilder(URI("$base/api/remote/folders/f-1/plan")).header("Cookie", cookiePair).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, planRes.statusCode())
            assertTrue("Use Tailscale?" in planRes.body())

            val ansRes = client.send(
                HttpRequest.newBuilder(URI("$base/api/remote/folders/f-1/plan/answers"))
                    .header("Cookie", cookiePair)
                    .POST(HttpRequest.BodyPublishers.ofString("""{"answers":{"Q1":"Yes"}}"""))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, ansRes.statusCode())
            assertEquals(1, backend.planAnswers.size)
            assertEquals("Yes", backend.planAnswers[0].second.answers["Q1"])

            val pinRes = client.send(
                HttpRequest.newBuilder(URI("$base/api/remote/sessions/s-1/pin"))
                    .header("Cookie", cookiePair)
                    .POST(HttpRequest.BodyPublishers.ofString("""{"pinned":true}"""))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, pinRes.statusCode())
            assertEquals(listOf("s-1" to true), backend.pinned)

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

    @Test
    fun `loadWithDiskOverride serves from override dir when index exists and falls back otherwise`(@TempDir tempDir: Path) {
        val bundled = mapOf("index.html" to "bundled-index".toByteArray(), "app.js" to "bundled-js".toByteArray())

        // Without index.html on disk -> falls back to bundled
        assertEquals("bundled-index", RemoteServer.loadWithDiskOverride(tempDir, "index.html", bundled::get)?.decodeToString())

        // With index.html on disk -> serves live disk files and does not mix in stale bundled assets
        Files.writeString(tempDir.resolve("index.html"), "live-index")
        assertEquals("live-index", RemoteServer.loadWithDiskOverride(tempDir, "index.html", bundled::get)?.decodeToString())
        assertNull(RemoteServer.loadWithDiskOverride(tempDir, "app.js", bundled::get))
        assertNull(RemoteServer.loadWithDiskOverride(tempDir, "../secret.txt", bundled::get))
    }
}
