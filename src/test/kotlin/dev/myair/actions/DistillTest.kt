package dev.myair.actions

import dev.myair.claude.Brief
import dev.myair.claude.BriefTask
import dev.myair.claude.ClaudeSession
import dev.myair.claude.SessionUsage
import dev.myair.claude.TaskStatus
import dev.myair.editor.PlanStart
import dev.myair.folders.Plan
import dev.myair.folders.SessionFolders
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DistillTest {
    @TempDir
    lateinit var dir: Path

    private val t = Instant.parse("2026-12-08T10:00:00Z")

    private fun envelope(structured: String, isError: Boolean = false, result: String = "") =
        """{"type":"result","subtype":"success","is_error":$isError,"result":"$result","structured_output":$structured,"session_id":"x"}"""

    private fun script(name: String, body: String): Path =
        dir.resolve("$name.cmd").apply { writeText("@echo off\r\n$body\r\n") }

    @Test
    fun `distillExcerptOf skips sidechain, meta and synthetic replies and keeps the latest replies`() {
        val lines = sequenceOf(
            """{"type":"user","isSidechain":false,"message":{"role":"user","content":"first request"}}""",
            """{"type":"user","isMeta":true,"message":{"role":"user","content":"injected"}}""",
            """{"type":"user","isSidechain":true,"message":{"role":"user","content":"subagent prompt"}}""",
            """{"type":"assistant","isSidechain":false,"message":{"model":"<synthetic>","content":[{"type":"text","text":"err"}]}}""",
            """{"type":"assistant","isSidechain":false,"message":{"model":"claude-opus-4-6","content":[{"type":"text","text":"reply one"}]}}""",
            """{"type":"user","isSidechain":false,"message":{"role":"user","content":"second request"}}""",
            """{"type":"assistant","isSidechain":false,"message":{"model":"claude-opus-4-6","content":[{"type":"text","text":"reply two"}]}}""",
        )
        val excerpt = distillExcerptOf(lines)
        assertEquals(listOf("first request", "second request"), excerpt.prompts)
        assertEquals(listOf("reply one", "reply two"), excerpt.lastReplies)
    }

    @Test
    fun `distillSourceOf includes metadata, brief, files and drops oldest prompts when oversized`() {
        val workDir = Path.of("E:/dev/repo")
        val session = ClaudeSession(
            id = "s1",
            cwd = workDir,
            title = "Add context meter",
            lastMessage = t,
            changedFiles = listOf(workDir.resolve("src/A.kt")),
            prompts = emptyList(),
            brief = Brief("Ship meter", listOf(BriefTask("Scanner", TaskStatus.COMPLETED), BriefTask("UI", TaskStatus.IN_PROGRESS))),
            lastBranch = "feat/meter",
            usage = SessionUsage(inputTokens = 10_000, cacheReadTokens = 300_000, outputTokens = 5_000, apiCalls = 10, contextTokens = 310_000),
        )
        val hugePrompts = (1..40).map { i -> "prompt-$i " + "x".repeat(2000) }
        val source = distillSourceOf(session, "Plan · T2 UI (in progress)", DistillExcerpt(hugePrompts, listOf("Done scanner")))
        assertTrue(source.length <= 50_000, "length was ${source.length}")
        assertTrue("Ship meter" in source)
        assertTrue("Plan · T2 UI" in source)
        assertTrue("src\\A.kt" in source || "src/A.kt" in source)
        assertTrue("earlier prompts omitted" in source)
        assertTrue("prompt-40" in source)
    }

    @Test
    fun `distillArgs invokes haiku without tools, MCP servers, user settings or saved session`() {
        val args = distillArgs(Path.of("claude"))
        assertEquals(listOf("claude", "-p", "--model", "haiku", "--no-session-persistence", "--output-format", "json"), args.take(7))
        assertTrue(args.containsAll(listOf("--tools", "", "--strict-mcp-config", "--setting-sources", "project", "--json-schema")))
        assertEquals(DISTILL_SCHEMA.replace("\"", "\\\""), args[args.indexOf("--json-schema") + 1])
    }

    @Test
    fun `parseDistill validates schema and formatDistilledPrompt omits empty sections`() {
        val json = envelope(
            """{"goal":"Implement meter","done":["Added scanner"],"current_state":"Tests green","decisions_and_constraints":["Default 450k"],"key_files":["TokenUsage.kt"],"next_steps":["Wire UI"],"open_questions":[]}""",
        )
        val handoff = parseDistill(json)
        assertEquals("Implement meter", handoff.goal)
        assertEquals(listOf("Added scanner"), handoff.done)
        assertEquals(emptyList(), handoff.openQuestions)

        val session = ClaudeSession("12345678-abcd", dir, "Meter work", t, emptyList(), emptyList(), transcript = dir.resolve("s1.jsonl"))
        val prompt = formatDistilledPrompt(session, handoff)
        assertTrue("## Goal" in prompt)
        assertTrue("## Next steps" in prompt)
        assertFalse("## Open questions" in prompt)
        assertTrue("TokenUsage.kt" in prompt)
        assertTrue(dir.resolve("s1.jsonl").toString() in prompt)

        assertFailsWith<IllegalStateException> { parseDistill(envelope("null", isError = true, result = "Not logged in")) }
        assertFailsWith<IllegalStateException> { parseDistill(envelope("""{"goal":"","done":[],"current_state":"","decisions_and_constraints":[],"key_files":[],"next_steps":[],"open_questions":[]}""")) }
    }

    @Test
    fun `distill runs claude script via stdin and returns structured handoff`() {
        val ok = script(
            "ok",
            "echo " + envelope(
                """{"goal":"G","done":[],"current_state":"S","decisions_and_constraints":[],"key_files":[],"next_steps":["Next"],"open_questions":[]}""",
            ),
        )
        val result = distill(ok, "digest text", emptyMap(), Duration.ofSeconds(10))
        assertEquals("G", result.goal)
        assertEquals(listOf("Next"), result.nextSteps)
    }

    @Test
    fun `continueTargetOf preserves project, worktree cwd, profile, folder and planStart`() {
        val project = Path.of("E:/dev/repo")
        val wt = project.resolve(".claude/worktrees/feat")
        val structure = SessionFolders()
            .createFolder(null, "p", "my-air", dirs = listOf(project.toString()))
            .createFolder("p", "pl", "Token Plan", plan = Plan())
            .addMilestone("pl", "M")
            .addTask("M1", "Meter")
        val taskedSession = ClaudeSession(
            id = "s1",
            cwd = wt,
            workDir = wt,
            project = project,
            title = "Work",
            lastMessage = t,
            changedFiles = emptyList(),
            prompts = emptyList(),
            brief = Brief("Goal", emptyList(), planTask = "T2"),
            profile = "work",
        )
        val target = continueTargetOf(taskedSession, structure)
        assertEquals(project, target.sessionProject)
        assertEquals(wt, target.cwd)
        assertEquals("work", target.profile)
        assertEquals("pl", target.folderId)
        assertEquals(PlanStart("pl", "T2"), target.planStart)
        assertFalse(target.preset.worktree)

        val plainSession = taskedSession.copy(id = "s2", brief = null)
        val plainTarget = continueTargetOf(plainSession, structure)
        assertEquals("p", plainTarget.folderId)
        assertNull(plainTarget.planStart)
    }
}
