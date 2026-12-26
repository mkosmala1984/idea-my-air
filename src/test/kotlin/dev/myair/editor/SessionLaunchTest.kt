package dev.myair.editor

import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import dev.myair.sessionview.SessionStart
import dev.myair.sessionview.streamArgs
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SessionLaunchTest {
    private val args = listOf("--session-id", "s1", "--model", "haiku", "--add-dir", "E:/x", "--", "-- say \"hi\"\nnow")
    private val first = SessionLaunch(SessionStart.New("s1"), listOf("--model", "haiku", "--add-dir", "E:/x"), "-- say \"hi\"\nnow")

    @Test
    fun `a tab's arguments read as the session, its flags and its first message, and write back the same`() {
        assertEquals(first, sessionLaunch(args))
        assertEquals(args, first.args)
        assertEquals(SessionLaunch(SessionStart.Resume("s1"), emptyList(), null), sessionLaunch(listOf("--resume", "s1")))
    }

    @Test
    fun `a session begun from another's conversation asks for it until it has a transcript, and never after`() {
        val fork = SessionLaunch(SessionStart.Fork("s2", "s1", "line", "Fork: a"), listOf("--model", "haiku"), null)
        assertEquals(listOf("--session-id", "s2", "--resume", "s1", "--fork-session", "--resume-session-at", "line", "--name", "Fork: a", "--model", "haiku"), fork.args)
        assertEquals(fork, sessionLaunch(fork.args))
        assertEquals(fork, relaunch(fork, "s2", hasTranscript = false))
        assertEquals(listOf("--resume", "s2", "--model", "haiku"), relaunch(fork, "s2", hasTranscript = true).args)
        assertEquals(listOf("--session-id", "s3", "--model", "haiku"), relaunch(fork, "s3", hasTranscript = false).args)
    }

    @Test
    fun `a title tells the session it began from, once`() {
        assertEquals("Fork: a", forkTitle("a"))
        assertEquals("Fork: a", forkTitle(forkTitle("a")))
    }

    @Test
    fun `arguments of another form throw`() {
        for (bad in listOf(listOf("--session-id", "a", "--resume", "b"), emptyList(), listOf("--resume"), listOf("--bg", "x"), listOf("--resume", "s", "--"), listOf("--resume", "s", "--", "a", "b")))
            assertThrows<IllegalArgumentException>("$bad") { sessionLaunch(bad) }
    }

    @Test
    fun `starting again goes on with the conversation and its flags, without its first message`() {
        assertEquals(first.copy(start = SessionStart.Resume("s1"), prompt = null), relaunch(first, "s1", hasTranscript = true))
    }

    @Test
    fun `a session that never got a transcript starts again as it did`() {
        assertEquals(first, relaunch(first, "s1", hasTranscript = false))
    }

    @Test
    fun `after a clear the new conversation goes on, never the first message again`() {
        assertEquals(first.copy(start = SessionStart.Resume("s2"), prompt = null), relaunch(first, "s2", hasTranscript = true))
        assertEquals(first.copy(start = SessionStart.New("s2"), prompt = null), relaunch(first, "s2", hasTranscript = false))
    }

    @Test
    fun `the stream-json command has the session's flags and no message`() {
        val command = streamArgs(first.start, first.flags)
        assertEquals(listOf("--session-id", "s1", "--model", "haiku", "--add-dir", "E:/x"), command.takeLast(6))
    }

    @Test
    fun `of several copies of a transcript the one written last counts`(@TempDir home: Path) {
        assertNull(transcriptOf("s1", home))
        val copies = listOf("a", "b", "c").map { home.resolve("projects/$it").createDirectories().resolve("s1.jsonl").createFile() }
        copies.zip(listOf(10L, 30L, 20L)).forEach { (file, time) -> Files.setLastModifiedTime(file, FileTime.fromMillis(time * 1000)) }
        assertEquals(copies[1], transcriptOf("s1", home))
    }

    @Test
    fun `what the host knows of its claude wins over the registry, which comes later`() {
        assertEquals(SessionStatus.WORKING, hostedStatus(SessionStatus.IDLE, working = true, asks = false))
        assertEquals(SessionStatus.NEEDS_INPUT, hostedStatus(SessionStatus.WORKING, working = true, asks = true))
        assertEquals(SessionStatus.IDLE, hostedStatus(SessionStatus.IDLE, working = false, asks = false))
        assertNull(hostedStatus(null, working = false, asks = false))
    }

    @Test
    fun `a session another process runs does not start, unless that is a job or the user said so`() {
        fun live(job: String?) = LiveSession(7, "cli", SessionStatus.IDLE, null, Instant.EPOCH, Path.of("E:/x"), Instant.EPOCH, job)
        assertEquals(live(null), startBlocker(live(null), allowed = false))
        assertNull(startBlocker(live(null), allowed = true))
        assertNull(startBlocker(live("j1"), allowed = false))
        assertNull(startBlocker(null, allowed = false))
    }

    @Test fun `the permission mode is read off the line below claude's prompt, never off what is typed or said`() {
        val screen = { line: String -> listOf("⏵⏵ auto mode on, claude said", "a", "b", "c", "❯ ", "────", "  Haiku 5.5 | low", line) }
        assertEquals("manual", terminalMode(screen("  ⏸ manual mode on · ← 10 agents")))
        assertEquals("auto", terminalMode(screen("  ⏵⏵ auto mode on (shift+tab to cycle)")))
        assertEquals("acceptEdits", terminalMode(screen("  ⏵⏵ accept edits on (shift+tab to cycle)")))
        assertNull(terminalMode(screen("❯ auto mode on")))
        assertNull(terminalMode(screen("Do you want to proceed?")))
        assertNull(terminalMode(listOf(" Do you want to proceed?", " ❯ 1. Yes", "   2. Yes, and switch to auto mode · auto mode handles these prompts for you", "   3. No", " tab to amend · esc to cancel")))
        assertNull(terminalMode(listOf("  Which colour?", "  ❯ 1. Red", "    2. Green", "    3. Type something else", "  ↑/↓ to navigate · enter to select · esc to cancel")))
    }

    @Test
    fun `messages sent before the terminal started follow the first one on its command line`() {
        assertEquals(first, withMessages(first, emptyList()))
        assertEquals("-- say \"hi\"\nnow\n\nand\n\nthen", withMessages(first, listOf("and", "then")).prompt)
        assertEquals(listOf("--resume", "s1", "--", "and"), withMessages(SessionLaunch(SessionStart.Resume("s1"), emptyList(), null), listOf("and")).args)
    }
}
