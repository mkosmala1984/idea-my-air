package dev.myair.editor

import com.google.gson.Gson
import dev.myair.store.writeAtomically
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText

/** A my_air_set_brief call in a transcript: a `tool_use` item, not the tool lists claude also records there. */
const val BRIEF_CALL = "\"type\":\"tool_use\",\"id\":\"[^\"]*\",\"name\":\"mcp__[^\"]*__my_air_set_brief\""
const val BRIEF_REMINDER = "My Air: this session has no brief yet. Call my_air_set_brief as soon as you understand the request."

/**
 * A `UserPromptSubmit` hook that adds [BRIEF_REMINDER] to every prompt until the session's transcript holds a brief: the
 * system prompt alone gets the tool called in about a quarter of sessions. PowerShell, as the plugin runs on Windows only;
 * the script travels encoded, so no shell claude runs hooks through can mangle its quotes.
 */
fun briefReminderCommand(): String {
    check('\'' !in BRIEF_CALL && '\'' !in BRIEF_REMINDER) { "single-quoted in the script" }
    val script = """
        ${'$'}ProgressPreference = 'SilentlyContinue'
        [Console]::InputEncoding = [Text.Encoding]::UTF8
        ${'$'}t = ([Console]::In.ReadToEnd() | ConvertFrom-Json).transcript_path
        if (-not ((Test-Path -LiteralPath ${'$'}t) -and (Select-String -LiteralPath ${'$'}t -Pattern '$BRIEF_CALL' -Quiet))) { '$BRIEF_REMINDER' }
    """.trimIndent()
    val encoded = java.util.Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
    return "powershell -NoProfile -NonInteractive -EncodedCommand $encoded"
}

/** Writes the settings file a session tab passes to claude (`--settings`) to install [briefReminderCommand] in [dir]. */
fun writeBriefReminderSettings(dir: Path): Path {
    val hook = mapOf("type" to "command", "command" to briefReminderCommand())
    val json = Gson().toJson(mapOf("hooks" to mapOf("UserPromptSubmit" to listOf(mapOf("hooks" to listOf(hook))))))
    dir.createDirectories()
    return dir.resolve("brief-reminder.json").also { target ->
        if (!target.exists() || runCatching { target.readText() }.getOrNull() != json) writeAtomically(target, json)
    }
}

/**
 * Builds the single merged JSON object passed via `claude --settings`: combines the brief-reminder `UserPromptSubmit`
 * hook (when [briefs] is true) with per-preset MCP server exclusions ([disabledMcpServers]: `disabledMcpjsonServers`
 * for project `.mcp.json` plus `permissions.deny` rules `mcp__<server>__*` for user/plugin servers). Returns null when
 * neither applies.
 */
fun sessionSettingsJson(briefs: Boolean, disabledMcpServers: List<String>): String? {
    if (!briefs && disabledMcpServers.isEmpty()) return null
    val root = LinkedHashMap<String, Any>()
    if (briefs) {
        val hook = mapOf("type" to "command", "command" to briefReminderCommand())
        root["hooks"] = mapOf("UserPromptSubmit" to listOf(mapOf("hooks" to listOf(hook))))
    }
    if (disabledMcpServers.isNotEmpty()) {
        val sorted = disabledMcpServers.distinct().sorted()
        root["disabledMcpjsonServers"] = sorted
        root["permissions"] = mapOf("deny" to sorted.map { "mcp__${it}__*" })
    }
    return Gson().toJson(root)
}

/**
 * Writes the merged `--settings` file into [dir] and returns its path, or null when neither [briefs] nor
 * [disabledMcpServers] is set. Keeps the fixed `brief-reminder.json` filename when no MCP servers are disabled, and
 * uses a content-hashed filename `session-<hash8>.json` otherwise so identical configurations reuse one file safely.
 */
fun writeSessionSettings(dir: Path, briefs: Boolean, disabledMcpServers: List<String>): Path? {
    if (disabledMcpServers.isEmpty()) return if (briefs) writeBriefReminderSettings(dir) else null
    val json = sessionSettingsJson(briefs, disabledMcpServers) ?: return null
    dir.createDirectories()
    val hash = MessageDigest.getInstance("SHA-256").digest(json.toByteArray()).joinToString("") { "%02x".format(it) }.take(8)
    return dir.resolve("session-$hash.json").also { writeAtomically(it, json) }
}
