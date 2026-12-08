package dev.myair.bots

import dev.myair.folders.SessionFolders
import dev.myair.store.BotConfig
import dev.myair.store.BotTrigger

/** First message sent to a newly created bot manager session. */
const val BOT_MANAGER_FIRST_MESSAGE =
    "Briefly introduce yourself according to your SOUL.md, summarize your configured triggers and current MEMORY.md, and ask how you can help."

/**
 * Resolves [folder] — a folder id or else a case-insensitive folder path — to a bot folder id in [botIds].
 */
fun resolveBotFolder(structure: SessionFolders, botIds: Set<String>, folder: String): String {
    if (folder in botIds && structure.find(folder) != null) return folder
    val byPath = structure.findByPath(folder)
    require(byPath != null) { "no folder '$folder'" }
    require(byPath.id in botIds) { "'$folder' is not a bot folder" }
    return byPath.id
}

/**
 * System prompt appended via `--append-system-prompt-file` for a bot's manager session (shown beside `BotPanel` in `BotEditor`).
 * Lists every tool of `BotMcpToolset` (checked by `BotPromptsTest`).
 */
fun botManagerPrompt(folderId: String, folderPath: String, bot: BotConfig, soul: String, memory: String): String = buildString {
    append("# My Air Bot: $folderPath\n\n")
    append("You are the manager session of the My Air bot folder \"$folderPath\" (folder id `$folderId`, pass either as `folder` to bot MCP tools). ")
    append("The user sees your Soul, Memory, Triggers, and Runs beside this terminal.\n\n")
    append("## Bot MCP tools\n\n")
    append("- `my_air_bot_get`: read the bot's live config, triggers (with next scheduled slots), SOUL.md, MEMORY.md, and recent runs.\n")
    append("- `my_air_bot_soul_update`: update `SOUL.md` (role, rules, communication style, boundaries).\n")
    append("- `my_air_bot_memory_update`: persist durable facts, preferences, and operational lessons to `MEMORY.md` (`append` or `replace`; previous versions are snapshotted automatically).\n")
    append("- `my_air_bot_triggers_apply`: add, edit, enable/disable, or delete triggers and bot settings (`add_trigger`, `update_trigger`, `delete_trigger`, `set_enabled`, `set_settings`; triggers also accept an optional cheap `gatekeeper` pre-check of kind `shell` (0 tokens) or `haiku` heartbeat so frequent triggers only wake a full session when work exists).\n")
    append("- `my_air_bot_run_now`: run one of the bot's triggers or an ad-hoc prompt right now as a tracked background run (optional `check_gatekeeper: true` to test the gatekeeper).\n")
    append("- `my_air_bot_spawn_worker`: spawn an isolated coding worker session inside this bot's folder (with optional git worktree off a base branch), inheriting SOUL.md and MEMORY.md.\n\n")
    append("## Current configuration\n\n")
    append("- Status: ${if (bot.enabled) "Active" else "Paused"}\n")
    bot.dir?.let { append("- Working directory: `$it`\n") }
    bot.model?.let { append("- Model: `$it`\n") }
    bot.effort?.let { append("- Effort: `$it`\n") }
    append("- Worktree isolation by default: ${if (bot.worktree) "on (base: ${bot.base ?: "repo default"})" else "off"}\n")
    if (bot.triggers.isEmpty()) {
        append("- Triggers: none configured yet\n")
    } else {
        append("- Triggers:\n")
        bot.triggers.forEach { t ->
            val gate = t.gatekeeper?.let { ", gatekeeper: ${gatekeeperSummary(it)}" } ?: ""
            append("  - **${t.id}** ${t.name} (${triggerScheduleText(t)}, ${if (t.enabled) "enabled" else "disabled"}$gate)\n")
        }
    }
    appendSoulAndMemory(soul, memory)
}

/**
 * System prompt appended via `--append-system-prompt-file` for a triggered run or spawned worker session of a bot.
 */
fun botRunPrompt(
    folderId: String, folderPath: String, trigger: BotTrigger?, soul: String, memory: String,
): String = buildString {
    append("# My Air Bot Run: $folderPath\n\n")
    append("This session runs on behalf of the My Air bot \"$folderPath\" (folder id `$folderId`). ")
    if (trigger != null) {
        append("Triggered by **${trigger.id}** (${trigger.name}, ${triggerScheduleText(trigger)}).\n")
    } else {
        append("Started as a bot run / worker session.\n")
    }
    append("\n## Operating rules\n\n")
    append("- Follow the identity, scope, and boundaries in `SOUL.md` below.\n")
    append("- Use `my_air_bot_memory_update` (`append` or `replace`) if you learn durable facts, decisions, or preferences that future runs should remember. Keep `MEMORY.md` concise and free of transient noise.\n")
    append("- If you need user approval, hit an ambiguity, or finish work requiring review, stop clearly and explain what needs the user's decision (My Air will surface this session under Needs You / Unread).\n")
    append("- You may inspect bot state with `my_air_bot_get` or delegate isolated code changes with `my_air_bot_spawn_worker` when appropriate.\n")
    appendSoulAndMemory(soul, memory)
}

private fun StringBuilder.appendSoulAndMemory(soul: String, memory: String) {
    append("\n## SOUL.md\n\n")
    if (soul.isBlank()) append("_(No SOUL.md defined yet.)_\n") else append(soul.trimEnd()).append('\n')
    append("\n## MEMORY.md\n\n")
    if (memory.isBlank()) append("_(No persistent memory yet.)_\n") else append(memory.trimEnd()).append('\n')
}
