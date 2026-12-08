package dev.myair.bots

import com.google.gson.JsonParser
import dev.myair.actions.runClaude
import dev.myair.editor.claudeExecutable
import dev.myair.store.BotGatekeeper
import dev.myair.store.BotTrigger
import dev.myair.store.GatekeeperKind
import dev.myair.store.Homes
import dev.myair.store.Profile
import dev.myair.store.ShellCondition
import dev.myair.store.profileEnv
import java.io.File
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories

/** JSON schema enforced on `claude -p --model haiku` gatekeeper replies. */
const val GATEKEEPER_SCHEMA =
    """{"type":"object","properties":{"shouldRun":{"type":"boolean"},"reason":{"type":"string"}},"required":["shouldRun","reason"],"additionalProperties":false}"""

/** Maximum characters of probe output forwarded to Haiku or to the woken Claude Code session. */
const val MAX_PROBE_CHARS = 4_000

/** Result of evaluating a trigger's [BotGatekeeper]. */
sealed interface GateDecision {
    /** Proceed with worktree creation and the full interactive Claude Code session. */
    data class Run(val reason: String, val probeOutput: String? = null) : GateDecision

    /** Skip this slot cleanly (`GATE_SKIPPED`): no worktree, no Claude session, no unread noise. */
    data class Skip(val reason: String) : GateDecision

    /** Gatekeeper itself broke (timeout, invalid output, or failing probe in `NON_EMPTY_OUTPUT` mode). */
    data class Error(val reason: String) : GateDecision
}

/** Raw result of running a shell probe command. */
data class ShellProbeResult(val exitCode: Int, val stdout: String, val stderr: String)

/** Pure evaluation of a [GatekeeperKind.SHELL] probe result against [condition]. */
fun evaluateShellGate(condition: ShellCondition, exitCode: Int, stdout: String, stderr: String): GateDecision {
    val combined = listOf(stdout.trim(), stderr.trim()).filter(String::isNotEmpty).joinToString("\n").takeIf { it.isNotEmpty() }
    return when (condition) {
        ShellCondition.NON_ZERO_EXIT ->
            if (exitCode == 0) GateDecision.Skip("shell check exited 0")
            else GateDecision.Run("shell check exited $exitCode", combined?.let(::truncateProbeOutput))
        ShellCondition.ZERO_EXIT ->
            if (exitCode == 0) GateDecision.Run("shell check exited 0", combined?.let(::truncateProbeOutput))
            else GateDecision.Skip("shell check exited $exitCode")
        ShellCondition.NON_EMPTY_OUTPUT -> when {
            exitCode != 0 -> GateDecision.Error("shell check failed (exit $exitCode): ${combined?.take(300) ?: "no output"}")
            stdout.isBlank() -> GateDecision.Skip("shell check produced no output")
            else -> GateDecision.Run("shell check produced output", truncateProbeOutput(stdout.trim()))
        }
    }
}

/**
 * Headless Haiku invocation with no tools, no MCP servers, no user hooks/plugins, and no saved transcript.
 * Double quotes in `--json-schema` are escaped for Windows `CreateProcess`.
 */
fun gatekeeperHaikuArgs(claude: Path): List<String> = listOf(
    claude.toString(), "-p", "--model", "haiku", "--no-session-persistence", "--output-format", "json",
    "--json-schema", GATEKEEPER_SCHEMA.replace("\"", "\\\""),
    "--tools", "", "--strict-mcp-config", "--setting-sources", "project",
)

/** Prompt written to Haiku's stdin to decide whether a scheduled bot trigger should wake a full session. */
fun gatekeeperHaikuPrompt(
    botPath: String,
    triggerName: String,
    triggerPrompt: String,
    question: String,
    memory: String,
    probeOutput: String,
): String = buildString {
    appendLine("You are a fast, cheap heartbeat gatekeeper for the My Air bot \"$botPath\" (trigger: \"$triggerName\").")
    appendLine("Decide whether it is worth waking a full Claude Code session right now.")
    appendLine("Answer with JSON matching the schema: {\"shouldRun\": true|false, \"reason\": \"one concise sentence\"}.")
    appendLine("Prefer shouldRun=false when there is nothing actionable to do, so the user is not interrupted with empty \"all good\" reports.")
    appendLine()
    appendLine("## Decision question")
    appendLine(question.trim())
    appendLine()
    appendLine("## Trigger task if woken")
    appendLine(triggerPrompt.trim().take(1500))
    if (memory.isNotBlank()) {
        appendLine()
        appendLine("## Bot MEMORY.md (excerpt)")
        appendLine(memory.trim().take(2000))
    }
    appendLine()
    appendLine("## Current snapshot / probe output")
    appendLine(if (probeOutput.isBlank()) "(no output)" else truncateProbeOutput(probeOutput.trim()))
}

/** Parses `claude -p --output-format json` stdout into a [GateDecision]. */
fun parseGatekeeperReply(stdout: String, probeOutput: String? = null): GateDecision {
    val envelope = try {
        JsonParser.parseString(stdout).asJsonObject
    } catch (e: Exception) {
        return GateDecision.Error("haiku returned non-JSON: ${e.message}")
    }
    if (envelope["is_error"]?.asBoolean == true) {
        return GateDecision.Error("haiku failed: ${envelope["result"]?.asString ?: "unknown error"}")
    }
    val reply = envelope["structured_output"]?.takeIf { it.isJsonObject }?.asJsonObject
        ?: return GateDecision.Error("haiku returned no structured_output")
    val shouldRunEl = reply["shouldRun"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }
    val reasonEl = reply["reason"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
    if (shouldRunEl == null || reasonEl == null) {
        return GateDecision.Error("haiku answered off-schema: $reply")
    }
    val reason = reasonEl.asString.trim().ifEmpty { if (shouldRunEl.asBoolean) "haiku approved run" else "haiku skipped run" }
    return if (shouldRunEl.asBoolean) GateDecision.Run(reason, probeOutput?.takeIf { it.isNotBlank() }?.let(::truncateProbeOutput))
    else GateDecision.Skip(reason)
}

/** Prepends the gatekeeper's reason and truncated probe output to [prompt] so the woken session knows why it ran. */
fun promptWithGateContext(prompt: String, decision: GateDecision.Run): String = buildString {
    append("[Gatekeeper triggered this run: ${decision.reason}]\n")
    decision.probeOutput?.takeIf { it.isNotBlank() }?.let {
        append("\n```\n")
        append(truncateProbeOutput(it))
        append("\n```\n")
    }
    append("\n---\n\n")
    append(prompt)
}

/** Truncates [text] to at most [maxChars], keeping the tail when trimmed (errors/logs usually end at the bottom). */
fun truncateProbeOutput(text: String, maxChars: Int = MAX_PROBE_CHARS): String {
    if (text.length <= maxChars) return text
    return "...(truncated ${text.length - maxChars} chars)...\n" + text.takeLast(maxChars)
}

/** Short label for UI lists and JSON summaries. */
fun gatekeeperSummary(gatekeeper: BotGatekeeper): String = when (gatekeeper.kind) {
    GatekeeperKind.SHELL -> when (gatekeeper.condition) {
        ShellCondition.NON_ZERO_EXIT -> "shell (non-zero exit)"
        ShellCondition.ZERO_EXIT -> "shell (zero exit)"
        ShellCondition.NON_EMPTY_OUTPUT -> "shell (non-empty output)"
    }
    GatekeeperKind.HAIKU -> "haiku heartbeat"
}

/**
 * Runs [command] in [dir] off the EDT with a hard timeout and temp-file stdout/stderr capture (avoiding pipe deadlocks
 * if a child process inherits handles). Kills the whole process tree on timeout.
 */
fun runShellProbe(command: String, dir: Path, timeoutSeconds: Int): ShellProbeResult {
    val isWindows = System.getProperty("os.name").lowercase().contains("win")
    val argv = if (isWindows) listOf("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", command)
    else listOf("sh", "-c", command)
    val out = File.createTempFile("myair-gate", ".out")
    val err = File.createTempFile("myair-gate", ".err")
    var process: Process? = null
    try {
        process = ProcessBuilder(argv).directory(dir.toFile()).redirectOutput(out).redirectError(err).start()
        val finished = process.waitFor(timeoutSeconds.toLong(), TimeUnit.SECONDS)
        if (!finished) throw IllegalStateException("shell gatekeeper timed out after ${timeoutSeconds}s")
        return ShellProbeResult(process.exitValue(), out.readText(), err.readText())
    } finally {
        if (process?.isAlive == true) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
        }
        listOf(out, err).filterNot { it.delete() }.forEach { it.deleteOnExit() }
    }
}

/** Fast, non-throwing git snapshot used as default context for a [GatekeeperKind.HAIKU] heartbeat without a custom probe command. */
fun collectGitSnapshot(dir: Path): String = buildString {
    runCatching { runShellProbe("git status --short --branch", dir, 15) }.getOrNull()?.let { r ->
        if (r.exitCode == 0) {
            appendLine("### git status --short --branch")
            appendLine(r.stdout.trim().ifEmpty { "(clean)" })
        }
    }
    runCatching { runShellProbe("git log -n 5 --oneline", dir, 15) }.getOrNull()?.let { r ->
        if (r.exitCode == 0 && r.stdout.isNotBlank()) {
            appendLine()
            appendLine("### git log -n 5 --oneline")
            appendLine(r.stdout.trim())
        }
    }
}.trim()

/**
 * Evaluates [gatekeeper] off the EDT for [trigger] in [dir]. Never throws — unexpected failures become [GateDecision.Error].
 */
fun evaluateGatekeeper(
    gatekeeper: BotGatekeeper,
    botPath: String,
    trigger: BotTrigger,
    memory: String,
    dir: Path,
    profile: Profile,
): GateDecision = try {
    when (gatekeeper.kind) {
        GatekeeperKind.SHELL -> {
            val res = runShellProbe(checkNotNull(gatekeeper.command), dir, gatekeeper.timeoutSeconds)
            evaluateShellGate(gatekeeper.condition, res.exitCode, res.stdout, res.stderr)
        }
        GatekeeperKind.HAIKU -> {
            val probeOutput = if (gatekeeper.command != null) {
                val res = runShellProbe(gatekeeper.command, dir, gatekeeper.timeoutSeconds)
                buildString {
                    appendLine("exitCode: ${res.exitCode}")
                    if (res.stdout.isNotBlank()) appendLine(res.stdout.trim())
                    if (res.stderr.isNotBlank()) {
                        appendLine("[stderr]")
                        appendLine(res.stderr.trim())
                    }
                }.trim()
            } else {
                collectGitSnapshot(dir)
            }
            val workDir = Homes.myAir.resolve("bots-gatekeeper").createDirectories()
            val prompt = gatekeeperHaikuPrompt(
                botPath = botPath,
                triggerName = trigger.name,
                triggerPrompt = trigger.prompt,
                question = checkNotNull(gatekeeper.question),
                memory = memory,
                probeOutput = probeOutput,
            )
            val stdout = runClaude(
                args = gatekeeperHaikuArgs(claudeExecutable().toPath()),
                dir = workDir,
                input = prompt,
                timeout = Duration.ofSeconds(gatekeeper.timeoutSeconds.toLong()),
                env = profileEnv(profile),
            )
            parseGatekeeperReply(stdout, probeOutput.takeIf { it.isNotBlank() })
        }
    }
} catch (e: Exception) {
    GateDecision.Error(e.message ?: e.javaClass.name)
}
