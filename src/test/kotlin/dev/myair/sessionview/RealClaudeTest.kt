package dev.myair.sessionview

import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.Profile
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Drives the real `claude` through [SessionHost] and prints what happens. It spends tokens and leaves a session in `~/.claude`,
 * so it runs only on request: `MY_AIR_REAL_CLAUDE=<scratch directory> ./gradlew test --tests '*RealClaudeTest' -i`.
 */
@EnabledIfEnvironmentVariable(named = "MY_AIR_REAL_CLAUDE", matches = ".+")
class RealClaudeTest {
    private val home = Path.of(System.getProperty("user.home"))
    private val session = UUID.randomUUID().toString()
    private val dir = Path.of(System.getenv("MY_AIR_REAL_CLAUDE")).resolve(session).createDirectories()
    private val began = System.nanoTime()
    private val requests = LinkedBlockingQueue<PermissionRequest>()

    private fun log(text: String) = println("%6d ms  %s".format((System.nanoTime() - began) / 1_000_000, text))

    private inner class Watched : SessionHost.Listener {
        var deltas = 0
        override fun changed(changes: List<ThreadChange>) {
            for (change in changes) when (change) {
                is ThreadChange.Reset -> log("reset: ${change.turns.size} turns")
                is ThreadChange.TurnChanged -> log("turn ${change.turn.state}: ${change.turn.prompt?.text?.take(40)} | ${change.turn.items.lastOrNull().toString().take(150)}")
                is ThreadChange.Delta -> if (deltas++ < 5) log("delta \"${change.text.replace("\n", "\\n")}\"")
            }
        }
        override fun requested(request: PermissionRequest) { log("asks ${request.tool} ${request.input}"); requests += request }
        override fun requestWithdrawn(id: String) = log("withdrawn $id")
        override fun info(info: SessionInfo) = log("info ${info.model} ${info.permissionMode} terminal only: ${info.terminalCommands}")
        override fun ended(end: ProcessEnd) = log("ended $end")
    }

    private fun host(watched: Watched) = SessionHost(watched) { problem, cause -> log("PROBLEM $problem: $cause") }

    private fun start(host: SessionHost, start: SessionStart) {
        val command = listOf(home.resolve(".local/bin/claude.exe").toString()) +
            streamArgs(start, listOf("--model", "haiku", "--permission-mode", "manual", "--setting-sources", "", "--strict-mcp-config"))
        val capabilities = host.start(command, dir, streamEnv(Profile(DEFAULT_PROFILE, home.resolve(".claude")))).get(20, TimeUnit.SECONDS)
        log("pid ${host.process.pid}: ${capabilities.commands.size} commands, models ${capabilities.models.map { it.value }}")
    }

    private fun await(what: String, condition: () -> Boolean) {
        val until = System.nanoTime() + Duration.ofSeconds(40).toNanos()
        while (!condition()) check(System.nanoTime() < until) { "waited in vain for $what" }.also { Thread.sleep(5) }
    }

    private fun SessionHost.turn(prompt: String, during: (String) -> Unit = {}): Turn {
        val id = send(prompt)
        during(id)
        await("the end of $prompt") { turns.any { it.id == id && it.state != TurnState.WORKING } }
        return turns.first { it.id == id }
    }

    private fun request() = checkNotNull(requests.poll(40, TimeUnit.SECONDS)) { "claude did not ask" }

    private fun registry(pid: Long) = home.resolve(".claude/sessions/$pid.json").takeIf { it.exists() }?.readText()?.let { Regex("\"status\":\"\\w+\"|\"waitingFor\":\"[^\"]+\"").findAll(it).joinToString { m -> m.value } }

    @Test fun `streams, asks, is interrupted and resumes`() {
        val watched = Watched()
        val host = host(watched)
        start(host, SessionStart.New(session))
        host.turn("Write a poem of four lines about rain. Use no tools.")
        assertTrue(watched.deltas > 0, "streamed")

        val denied = host.turn("Run `mkdir refused` with the PowerShell tool. If it is refused, say so in one sentence.") {
            val request = request()
            Thread.sleep(500)
            log("registry while asked: ${registry(host.process.pid)}")
            host.process.deny(request, "Not now")
        }
        assertEquals(ToolState.DENIED, denied.items.filterIsInstance<ToolItem>().first().state)
        val allowed = host.turn("Run `mkdir allowed` with the PowerShell tool.") { host.process.allow(request()) }
        assertEquals(ToolState.DONE, allowed.items.filterIsInstance<ToolItem>().first().state)
        assertTrue(dir.resolve("allowed").exists())

        val asked = host.turn("Ask me with the AskUserQuestion tool which color I like, Red or Blue. Then repeat my answer in one word.") {
            val request = request()
            host.process.answer(request, request.questions.associate { it.text to "Blue" })
        }
        assertContains((asked.items.last() as TextItem).markdown, "Blue")

        val interrupted = host.turn("Write a story of 1000 words about snow. Use no tools.") { id ->
            await("text") { host.turns.any { turn -> turn.id == id && turn.items.any { it is TextItem } } }
            host.process.interrupt().get(5, TimeUnit.SECONDS)
        }
        assertEquals(TurnState.INTERRUPTED, interrupted.state)
        log("mode ${host.process.setPermissionMode("acceptEdits").get()}, model ${host.process.setModel("sonnet").get()}, then ${host.process.setModel("haiku").get()}")
        Thread.sleep(200)
        assertFalse(host.working, "a changed model is no work")
        assertEquals(2, host.turns.last().items.filterIsInstance<NoticeItem>().count { it.text.startsWith("Set model to") })
        log("registry after the turn: ${registry(host.process.pid)}")

        // Closed while a command runs: neither may outlive it.
        val sleeping = host.send("Run `Start-Sleep 30` with the PowerShell tool in the foreground, timeout 60000.")
        await("the command") { host.turns.any { turn -> turn.id == sleeping && turn.items.any { it is ToolItem && it.input.size() > 0 } } }
        Thread.sleep(2000)
        val closing = System.nanoTime()
        host.close().get(20, TimeUnit.SECONDS)
        log("closed during a command in ${(System.nanoTime() - closing) / 1_000_000} ms")

        assertEquals(TurnState.INTERRUPTED to ToolState.ERROR, host.turns.last().let { it.state to it.items.filterIsInstance<ToolItem>().last().state })

        val transcript = home.resolve(".claude/projects").listDirectoryEntries().map { it.resolve("$session.jsonl") }.single { it.exists() }
        val resumed = host(Watched())
        resumed.load(transcript)
        fun List<Turn>.shape() = map { turn -> Triple(turn.id, turn.prompt?.text, turn.items) }
        assertEquals(host.turns.dropLast(1).map { it.state } to host.turns.shape(), resumed.turns.dropLast(1).map { it.state } to resumed.turns.shape())
        start(resumed, SessionStart.Resume(session))
        val recalled = resumed.turn("Which color do I like? One word.")
        assertContains((recalled.items.last() as TextItem).markdown, "Blue")
        assertEquals(host.turns.size + 1, resumed.turns.size)
        assertEquals(0, resumed.close().get(20, TimeUnit.SECONDS).exitCode)
        log("session $session")
    }
}
