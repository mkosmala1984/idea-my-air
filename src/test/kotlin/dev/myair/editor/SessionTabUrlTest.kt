package dev.myair.editor

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import dev.myair.store.ForkOrigin
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class SessionTabUrlTest {
    private val id = "3f2a9c1e-0000-4000-8000-000000000001"

    @Test
    fun `a path names the session, its cwd and its project, and reads back as them`() {
        val cwd = Path.of("E:/dev/ząb #1/a&b=c+d%20/.claude/worktrees/3f2a9c1e")
        val project = Path.of("E:/dev/ząb #1/a&b=c+d%20")
        assertEquals(SessionTabRef(id, cwd, project, "default"), parseSessionTabPath(sessionTabPath(id, cwd, project, "default")))
        assertEquals(SessionTabRef(id, project, project, "default"), parseSessionTabPath(sessionTabPath(id, project, project, "default")))
    }

    @Test
    fun `a path that is not one this plugin wrote throws`() {
        val ok = sessionTabPath(id, Path.of("E:/a"), Path.of("E:/a"), "default")
        for (bad in listOf("", id, "?cwd=E%3A%2Fa&project=E%3A%2Fa", "$id?cwd=E%3A%2Fa", "$ok&extra=1", "$id?project=E%3A%2Fa&cwd=E%3A%2Fa&cwd=x"))
            assertThrows<IllegalArgumentException>(bad) { parseSessionTabPath(bad) }
    }

    @Test
    fun `a session begun from another shows that one's transcript until it has its own`(@TempDir home: Path) {
        val fork = "3f2a9c1e-0000-4000-8000-000000000002"
        val projects = home.resolve("projects/E--a").createDirectories()
        val source = projects.resolve("$id.jsonl").createFile()
        val sourceOf = { session: String -> id.takeIf { session == fork } }
        assertEquals(listOf(source), shownTranscripts(fork, home, sourceOf))
        assertEquals(emptyList(), shownTranscripts("3f2a9c1e-0000-4000-8000-000000000003", home, sourceOf))
        val own = projects.resolve("$fork.jsonl").createFile()
        assertEquals(listOf(own), shownTranscripts(fork, home, sourceOf))
    }

    @Test
    fun `a default session's path has no profile key`() {
        assertFalse("profile=" in sessionTabPath(id, Path.of("E:/a"), Path.of("E:/a"), "default"))
    }

    @Test
    fun `a profile name with spaces and ampersands round-trips`() {
        val path = sessionTabPath(id, Path.of("E:/a"), Path.of("E:/b"), "a b&c=d")
        assertEquals(SessionTabRef(id, Path.of("E:/a"), Path.of("E:/b"), "a b&c=d"), parseSessionTabPath(path))
    }

    @Test
    fun `a path without a profile reads as default`() {
        assertEquals("default", parseSessionTabPath("$id?cwd=E%3A%2Fa&project=E%3A%2Fa").profile)
    }

    @Test
    fun `a tab in the session view comes back as one, and a terminal's path stays as older builds read it`() {
        for (profile in listOf("default", "work")) {
            val path = sessionTabPath(id, Path.of("E:/a"), Path.of("E:/b"), profile, SessionLook.VIEW)
            assertEquals(SessionTabRef(id, Path.of("E:/a"), Path.of("E:/b"), profile, SessionLook.VIEW), parseSessionTabPath(path))
        }
        assertFalse("look=" in sessionTabPath(id, Path.of("E:/a"), Path.of("E:/a"), "default", SessionLook.TERMINAL))
    }

    @Test
    fun `a restored tab without a mark was a terminal and stays one, whatever new sessions open as`() {
        assertEquals(SessionLook.TERMINAL, parseSessionTabPath("$id?cwd=E%3A%2Fa&project=E%3A%2Fa").look)
    }

    @Test
    fun `an unknown key throws`() {
        for (bad in listOf("$id?cwd=E%3A%2Fa&project=E%3A%2Fa&look=chat", "$id?cwd=E%3A%2Fa&project=E%3A%2Fa&other=x", "$id?cwd=E%3A%2Fa&project=E%3A%2Fa&profile=p&profile=q", "$id?cwd=E%3A%2Fa&profile=p"))
            assertThrows<IllegalArgumentException>(bad) { parseSessionTabPath(bad) }
    }

    @Test
    fun `a session with a transcript resumes, one closed before its first message starts again under its id`(@TempDir home: Path) {
        val fork = ForkOrigin("s1", "line", "Fork: a", ownPrompt = false)
        assertEquals(listOf("--session-id", id, "--resume", "s1", "--fork-session", "--resume-session-at", "line", "--name", "Fork: a"), restartArgs(id, home, fork))
        assertEquals(listOf("--session-id", id), restartArgs(id, home))
        home.resolve("projects/E--dev-a").createDirectories().resolve("$id.jsonl").createFile()
        assertEquals(listOf("--resume", id), restartArgs(id, home))
        assertEquals(listOf("--resume", id), restartArgs(id, home, fork))
    }
}
