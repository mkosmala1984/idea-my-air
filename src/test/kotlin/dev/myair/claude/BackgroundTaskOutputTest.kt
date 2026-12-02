package dev.myair.claude

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.appendText
import kotlin.io.path.writeText

class BackgroundTaskOutputTest {
    @TempDir lateinit var dir: Path

    @Test
    fun `agent transcript parses entries, matches tool results, tracks touched files and reads incrementally`() {
        val file = dir.resolve("agent-a1.output")
        val t1 = "2026-10-24T10:00:00Z"
        val t2 = "2026-10-24T10:00:05Z"
        val t3 = "2026-10-24T10:00:10Z"
        file.writeText(listOf(
            """{"type":"user","timestamp":"$t1","message":{"role":"user","content":"Fix the bug in Foo.kt"}}""",
            """{"type":"assistant","timestamp":"$t2","message":{"model":"claude-opus-5-5","usage":{"input_tokens":1000,"cache_read_input_tokens":500,"output_tokens":200},"content":[""" +
                """{"type":"thinking","thinking":"Let me inspect Foo.kt"},""" +
                """{"type":"text","text":"Reading Foo.kt first."},""" +
                """{"type":"tool_use","id":"tu1","name":"Edit","input":{"file_path":"E:/repo/Foo.kt","old_string":"a","new_string":"b"}}]}}""",
        ).joinToString("\n") + "\n")

        val first = AgentTranscript.read(file)
        assertTrue(first.isJsonl)
        assertEquals(4, first.entries.size)
        assertEquals(1700L, first.tokens)
        assertEquals(1, first.toolUses)
        assertEquals(listOf(Path.of("E:/repo/Foo.kt")), first.touchedFiles)
        assertEquals("Running Edit: E:/repo/Foo.kt", first.liveActivityLine())

        file.appendText(listOf(
            """{"type":"user","timestamp":"$t3","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"tu1","content":"Updated Foo.kt","is_error":false}]}}""",
            """{"type":"assistant","timestamp":"$t3","message":{"model":"claude-opus-5-5","usage":{"input_tokens":300,"output_tokens":100},"content":[{"type":"text","text":"Done fixing Foo.kt."}]}}""",
        ).joinToString("\n") + "\n")

        val second = AgentTranscript.read(file, first)
        assertEquals(5, second.entries.size)
        assertEquals(2100L, second.tokens)
        val call = second.entries[3] as AgentEntry.ToolCall
        assertEquals("Updated Foo.kt", call.result)
        assertFalse(call.isError)
        assertEquals(Instant.parse(t3), call.endedAt)
        assertEquals("Done fixing Foo.kt.", second.lastReply)
        assertEquals("Done fixing Foo.kt.", second.liveActivityLine())
    }

    @Test
    fun `live telemetry reads plain shell log tail with ansi stripped`() {
        val log = dir.resolve("shell.output")
        log.writeText("\u001B[32mPASS\u001B[0m test 1\n\u001B[1;31mFAIL\u001B[0m test 2\n")
        val task = BackgroundTask("b1", BackgroundTask.Kind.SHELL, "Run tests", Instant.parse("2026-10-24T10:00:00Z"), output = log, command = "./gradlew test")
        val telemetry = BackgroundLiveTelemetry.read(task)
        assertNotNull(telemetry)
        assertEquals("FAIL test 2", telemetry!!.activity)
        assertEquals(listOf("PASS test 1", "FAIL test 2"), telemetry.recentSteps)
    }

    @Test
    fun `resolveBackgroundTaskFile prefers non-empty subagents jsonl over 0-byte temp output and extracts handback report`() {
        val sessionFile = dir.resolve("s1.jsonl").apply { writeText("{}\n") }
        val subagentsDir = dir.resolve("s1").resolve("subagents").apply { toFile().mkdirs() }
        val subagentJsonl = subagentsDir.resolve("agent-a9.jsonl")
        subagentJsonl.writeText(listOf(
            """{"type":"user","isMeta":true,"timestamp":"2026-10-24T10:00:00Z","message":{"role":"user","content":"<system-reminder>harness</system-reminder>"}}""",
            """{"type":"assistant","timestamp":"2026-10-24T10:00:05Z","message":{"model":"claude-opus-5-5","content":[{"type":"tool_use","id":"hb1","name":"SubagentHandback","input":{"message":"## Summary\nEverything merged cleanly."}}]}}""",
        ).joinToString("\n") + "\n")
        val emptyTemp = dir.resolve("a9.output").apply { writeText("") }

        val session = ClaudeSession("s1", dir, "Title", Instant.EPOCH, emptyList(), emptyList(), transcript = sessionFile)
        val task = BackgroundTask("a9", BackgroundTask.Kind.AGENT, "Integrate", Instant.EPOCH, output = emptyTemp, command = "Do work")

        val resolved = resolveBackgroundTaskFile(session, task)
        assertEquals(subagentJsonl, resolved)

        val transcript = AgentTranscript.read(resolved!!)
        assertEquals(1, transcript.entries.size)
        assertEquals("## Summary\nEverything merged cleanly.", transcript.handbackReport)
    }

    @Test
    fun `ansi parser splits color and bold spans cleanly`() {
        val spans = AnsiText.parseSpans("plain \u001B[1;32mok\u001B[0m end")
        assertEquals(
            listOf(
                AnsiSpan("plain ", null, false, false),
                AnsiSpan("ok", 32, true, false),
                AnsiSpan(" end", null, false, false),
            ),
            spans,
        )
        assertEquals("plain ok end", AnsiText.strip("plain \u001B[1;32mok\u001B[0m end"))
    }
}
