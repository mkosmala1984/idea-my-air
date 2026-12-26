package dev.myair.sessionview

import dev.myair.store.failOnProblem
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.nio.file.Path
import kotlin.io.path.appendText
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TranscriptFollowerTest {
    @TempDir lateinit var dir: Path
    private val file by lazy { dir.resolve("s.jsonl") }

    private fun history(file: Path) = SessionThread(::failOnProblem).also { it.load(file) }.turns

    private fun apply(page: LinkedHashMap<String, Turn>, changes: List<ThreadChange>) = changes.forEach { change ->
        when (change) {
            is ThreadChange.Reset -> { page.clear(); change.turns.associateByTo(page) { it.id } }
            is ThreadChange.TurnChanged -> page[change.turn.id] = change.turn
            is ThreadChange.Delta -> error("a transcript has no pieces of a text")
        }
    }

    @ParameterizedTest @MethodSource("recordings")
    fun `a transcript followed line by line shows what the finished one does`(name: String) {
        val lines = Recording(name).transcript.readLines()
        file.writeText("")
        val follower = TranscriptFollower(file, ::failOnProblem)
        val page = LinkedHashMap<String, Turn>()
        for (line in lines) {
            file.appendText(line + "\n")
            apply(page, follower.read(idle = false))
            assertEquals(follower.thread.turns, page.values.toList())
        }
        apply(page, follower.read(idle = true))
        assertEquals(history(file), page.values.toList())
        assertFalse(follower.thread.working)
    }

    @ParameterizedTest @MethodSource("recordings")
    fun `a job seen idle too early goes on with its turn`(name: String) {
        file.writeText("")
        val follower = TranscriptFollower(file, ::failOnProblem)
        for (line in Recording(name).transcript.readLines()) {
            file.appendText(line + "\n")
            follower.read(idle = true)
            follower.read(idle = true)
        }
        assertEquals(history(file), follower.thread.turns)
    }

    @Test fun `a job that is idle when the tab opens shows its last turn as ended at once`() {
        file.writeText(Recording("permissions").transcript.readText())
        val follower = TranscriptFollower(file, ::failOnProblem)
        assertEquals(history(file), assertIs<ThreadChange.Reset>(follower.read(idle = true).single()).turns)
        assertFalse(follower.thread.working)
    }

    @Test fun `the turn of a job that works is open, with the tool it waits for`() {
        val lines = Recording("permissions").transcript.readLines()
        file.writeText(lines.take(lines.indexOfFirst { "\"tool_use\"" in it } + 1).joinToString("") { it + "\n" })
        val follower = TranscriptFollower(file, ::failOnProblem)
        val turn = assertIs<ThreadChange.Reset>(follower.read(idle = false).single()).turns.single()
        assertEquals(TurnState.WORKING, turn.state)
        assertEquals(ToolState.RUNNING, turn.items.filterIsInstance<ToolItem>().single().state)
        assertTrue(follower.thread.working)
        assertEquals(emptyList(), follower.read(idle = false))
    }

    @Test fun `half a line waits for its other half`() {
        val (first, rest) = Recording("permissions").transcript.readText().let { it.take(it.length / 2) to it.drop(it.length / 2) }
        file.writeText(first)
        val follower = TranscriptFollower(file, ::failOnProblem)
        follower.read(idle = false)
        file.appendText(rest)
        follower.read(idle = false)
        follower.read(idle = true)
        assertEquals(history(file), follower.thread.turns)
    }

    @Test fun `messages the terminal went back over leave the thread`() {
        val lines = Recording("rewound").transcript.readLines()
        file.writeText("")
        val follower = TranscriptFollower(file, ::failOnProblem)
        val shown = HashSet<String>()
        var resets = 0
        for (line in lines) {
            file.appendText(line + "\n")
            resets += follower.read(idle = false).count { it is ThreadChange.Reset }
            follower.thread.turns.mapTo(shown) { it.id }
        }
        follower.read(idle = true)
        assertEquals(history(file), follower.thread.turns)
        assertTrue(resets > 0, "the thread was drawn anew")
        assertTrue((shown - follower.thread.turns.mapTo(HashSet()) { it.id }).isNotEmpty(), "a turn shown before is gone")
    }

    @Test fun `a session another process runs gets none here`() {
        file.writeText(Recording("permissions").transcript.readText())
        val changes = ArrayList<ThreadChange>()
        val host = SessionHost(object : SessionHost.Listener {
            override fun changed(new: List<ThreadChange>) { changes += new }
            override fun requested(request: PermissionRequest) = Unit
            override fun requestWithdrawn(id: String) = Unit
            override fun info(info: SessionInfo) = Unit
            override fun ended(end: ProcessEnd) = Unit
        }, ::failOnProblem)
        repeat(2) { host.follow(file, idle = true) }
        assertEquals(history(file), host.turns)
        assertIs<ThreadChange.Reset>(changes.first())
        assertThrows<IllegalStateException> { host.start(FakeClaude.command, dir, emptyMap()) }
        assertTrue(host.requests.isEmpty())
    }

    private companion object {
        @JvmStatic fun recordings() = Recording.NAMES
    }
}
