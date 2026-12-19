package dev.myair.claude

import com.google.gson.JsonParser
import dev.myair.canvas.TraceAnchor
import dev.myair.canvas.TraceSessionLookup
import dev.myair.canvas.extractCanvasTraces
import dev.myair.canvas.resolveCanvasTraces
import dev.myair.folders.TraceEvidence
import dev.myair.folders.parseTraceEvidence
import dev.myair.folders.requireEvidence
import dev.myair.mcp.traceBlameJson
import dev.myair.mcp.traceEventJson
import dev.myair.mcp.traceTurnsJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TraceArchaeologyTest {
    @TempDir
    lateinit var dir: Path

    private val sampleTranscript = """
        {"type":"user","timestamp":"2026-12-19T10:00:00Z","message":{"role":"user","content":"Keep git notes local, never push trailers."}}
        {"type":"user","isMeta":true,"timestamp":"2026-12-19T10:00:01Z","message":{"role":"user","content":"<system-reminder>ignored</system-reminder>"}}
        {"type":"assistant","timestamp":"2026-12-19T10:00:05Z","message":{"model":"claude-opus","content":[{"type":"thinking","thinking":"Check git notes ref."},{"type":"tool_use","name":"Edit","input":{"file_path":"src/TraceBlame.kt"}},{"type":"text","text":"Using local refs/notes/my-air-sessions so Bitbucket never sees trailers."}]}}
        {"type":"user","timestamp":"2026-12-19T10:00:06Z","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"t1","content":"[whiteboard-phase1 03df633] Implement Phase 1\n 37 files changed"}]}}
        {"type":"assistant","isSidechain":true,"timestamp":"2026-12-19T10:00:07Z","message":{"model":"claude-opus","content":[{"type":"text","text":"sidechain ignored"}]}}
    """.trimIndent() + "\n"

    @Test
    fun `parseTraceTranscript normalizes events, skips noise, groups turns and extracts commits`() {
        val file = dir.resolve("s1.jsonl").apply { writeText(sampleTranscript) }
        val events = parseTraceTranscript(file)
        assertEquals(4, events.size)
        assertEquals(TraceEventKind.USER, events[0].kind)
        assertEquals("Keep git notes local, never push trailers.", events[0].text)
        assertTrue(events[1].thinking)
        assertEquals(TraceEventKind.TOOL, events[2].kind)
        assertEquals("Edited src/TraceBlame.kt", events[2].text)
        assertEquals(TraceEventKind.ASSISTANT, events[3].kind)

        val turns = groupTraceTurns(events)
        assertEquals(1, turns.size)
        assertEquals(2, turns[0].workEvents.size)
        assertEquals(1, turns[0].assistantEvents.size)
        assertEquals(turns[0], findTurnForEvent(turns, 3))

        assertTrue(textIncludesQuote(events[3].text, "local   refs/notes/my-air-sessions"))
        assertEquals(setOf("03df633"), extractCommitsFromTranscript(file))
    }

    @Test
    fun `parsePorcelainBlame and attributeBlameCommits prioritize git-note, transcript-commit, then changed-file`() {
        val porcelain = """
            03df633111111111111111111111111111111111 1 1 2
            author Alice
            author-time 1766138400
            summary Implement Phase 1
            filename src/A.kt
            	line 1
            03df633111111111111111111111111111111111 2 2
            	line 2
            aaaaaaa222222222222222222222222222222222 3 3 1
            author Bob
            author-time 1766138500
            summary Manual edit
            filename src/A.kt
            	line 3
        """.trimIndent()
        val commits = parsePorcelainBlame(porcelain)
        assertEquals(2, commits.size)
        assertEquals(listOf(1, 2), commits[0].lines)
        assertEquals("Implement Phase 1", commits[0].summary)

        val file = dir.resolve("s1.jsonl").apply { writeText(sampleTranscript) }
        val target = dir.resolve("src/A.kt")
        val t = Instant.parse("2026-12-19T10:00:00Z")
        val s1 = ClaudeSession("s1", dir, "Phase 1 session", t, listOf(target), emptyList(), transcript = file)
        val s2 = ClaudeSession("s2", dir, "Noted session", t.plusSeconds(10), emptyList(), emptyList())

        val attributed = attributeBlameCommits(
            commits = commits,
            sessions = listOf(s1, s2),
            targetFile = target,
            readNote = { sha -> if (sha.startsWith("aaaaaaa")) listOf("s2") else emptyList() },
        )
        assertEquals(AttributionKind.TRANSCRIPT_COMMIT, attributed[0].sessions.single().match)
        assertEquals("s1", attributed[0].sessions.single().id)
        assertEquals(AttributionKind.GIT_NOTE, attributed[1].sessions.single().match)
        assertEquals("s2", attributed[1].sessions.single().id)

        val blameJson = JsonParser.parseString(traceBlameJson("src/A.kt", 1, 3, attributed) { "work/plan" }).asJsonObject
        assertEquals(2, blameJson["commits"].asJsonArray.size())
    }

    @Test
    fun `extractCanvasTraces and resolveCanvasTraces verify verbatim quotes and report mismatches`() {
        val file = dir.resolve("s1.jsonl").apply { writeText(sampleTranscript) }
        val doc = """
            root = Stack([q1, q2, q3])
            q1 = TraceQuote("s1", 3, "local refs/notes/my-air-sessions")
            q2 = TraceQuote("s1", 3, "nonexistent phrase")
            q3 = TraceQuote("missing", 0, "hi")
        """.trimIndent()
        assertEquals(
            listOf(
                TraceAnchor("s1", 3, "local refs/notes/my-air-sessions"),
                TraceAnchor("s1", 3, "nonexistent phrase"),
                TraceAnchor("missing", 0, "hi"),
            ).distinctBy { it.key },
            extractCanvasTraces(doc),
        )

        val docDistinct = """
            root = Stack([q1, q2, q3])
            q1 = TraceQuote("s1", 3, "local refs/notes/my-air-sessions")
            q2 = TraceQuote("s1", 0, "wrong quote")
            q3 = TraceQuote("missing", 0, "hi")
        """.trimIndent()
        val resolved = resolveCanvasTraces(docDistinct) { id -> if (id == "s1") TraceSessionLookup("s1", "Phase 1", file) else null }
        assertTrue(resolved[0].ok)
        assertEquals(1, resolved[0].turnIndex)
        assertEquals("Worked · 2 steps", resolved[0].workSummary)
        assertFalse(resolved[1].ok)
        assertContains(resolved[1].error!!, "does not appear")
        assertFalse(resolved[2].ok)
        assertContains(resolved[2].error!!, "was not found")

        val events = parseTraceTranscript(file)
        assertContains(traceEventJson("s1", "Phase 1", events, 3), "my-air-sessions")
        assertContains(traceTurnsJson("s1", "Phase 1", events, query = "Bitbucket", includeTools = true), "Edited src/TraceBlame.kt")
    }

    @Test
    fun `Plan requireEvidence and parseTraceEvidence support trace citations`() {
        requireEvidence("""trace abc12345#14 "Keep git notes local"""")
        requireEvidence("trace abc12345#0")
        assertEquals(TraceEvidence("abc12345", 14, "Keep git notes local"), parseTraceEvidence("""trace abc12345#14 "Keep git notes local""""))
        assertEquals(TraceEvidence("abc12345", 0, null), parseTraceEvidence("trace abc12345#0"))
        assertNull(parseTraceEvidence("commit 03df633"))
        assertThrows<IllegalArgumentException> { requireEvidence("trace abc12345") }
    }
}
