package dev.myair.store

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SessionSettingsTest {
    @TempDir lateinit var dir: Path

    private fun mode(value: String) = mapOf(MODE_FLAG to value)

    @Test fun `a restored tab starts with the model, effort and mode its session had`() {
        val had = mapOf("--model" to "haiku", "--effort" to "low", MODE_FLAG to "manual")
        SessionSettingsStore(dir).write("a-1", SessionSettings(had, terminal = false))
        assertEquals(had, nextSettings(emptyMap(), launched = false, SessionSettingsStore(dir).read("a-1"), transcriptMode = "auto"))
    }

    @Test fun `a freer mode the user picked in the view holds although the transcript tells an older one`() =
        assertEquals(mode("auto"), nextSettings(mode("manual"), launched = true, SessionSettings(mode("auto"), terminal = false), "default"))

    @Test fun `after a terminal the stricter of the kept mode and the last one there counts`() {
        val terminal = { kept: String, last: String? -> nextSettings(emptyMap(), launched = true, SessionSettings(mode(kept), terminal = true), last) }
        assertEquals(mode("manual"), terminal("auto", "default"))
        assertEquals(mode("manual"), terminal("manual", "auto"))
        assertEquals(mode("auto"), terminal("auto", null))
    }

    @Test fun `a session the view never ran keeps a strict mode, and gets no free one the user may not have chosen`() {
        assertEquals(mode("manual"), nextSettings(emptyMap(), launched = false, null, "default"))
        assertEquals(emptyMap(), nextSettings(emptyMap(), launched = false, null, "auto"))
        assertEquals(emptyMap(), nextSettings(emptyMap(), launched = false, null, "bypassPermissions"))
    }

    @Test fun `a new tab asking for a freer mode does not loosen the session's`() =
        assertEquals(mode("manual"), nextSettings(mode("auto"), launched = false, SessionSettings(mode("manual"), terminal = false), null))

    @Test fun `a mode nobody knows stops the start`() {
        assertThrows<IllegalArgumentException> { nextSettings(mode("auto"), launched = false, null, "whatever") }
    }

    @Test fun `settings are told from the other flags, and skipping permissions is a mode`() {
        val (settings, rest) = splitSettings(listOf("--add-dir", "x", "--model", "opus", "--dangerously-skip-permissions", "--name", "n"))
        assertEquals(mapOf("--model" to "opus", MODE_FLAG to "bypassPermissions"), settings)
        assertEquals(listOf("--add-dir", "x", "--name", "n"), rest)
    }

    @Test fun `a cleared session goes on with the settings of the one before, an old one keeps its own`() {
        val store = SessionSettingsStore(dir)
        store.write("from", SessionSettings(mode("manual"), terminal = false))
        store.carryOver("from", "new")
        assertEquals(store.read("from"), store.read("new"))
        store.write("old", SessionSettings(mode("plan"), terminal = false))
        store.carryOver("from", "old")
        assertEquals(mode("plan"), store.read("old")!!.flags)
    }

    @Test fun `the last mode of a transcript is that of the session, not of a subagent or a quoted text`() {
        val file = dir.resolve("t.jsonl")
        file.writeText("""
            {"type":"permission-mode","permissionMode":"auto"}
            {"type":"user","permissionMode":"default","message":{"content":"x"}}
            {"type":"user","isSidechain":true,"permissionMode":"auto","message":{"content":"x"}}
            {"type":"user","message":{"content":"\"permissionMode\":\"plan\""}}
            {"type":"user","permissionMode":"pl
        """.trimIndent())
        assertEquals("default", lastMode(file))
        file.writeText("{\"type\":\"user\"}")
        assertNull(lastMode(file))
    }
}
