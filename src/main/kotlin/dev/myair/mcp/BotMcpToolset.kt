package dev.myair.mcp

import com.google.gson.JsonParser
import com.intellij.mcpserver.McpExpectedError
import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.project
import com.intellij.openapi.application.EDT
import dev.myair.actions.Git
import dev.myair.actions.GitFailure
import dev.myair.actions.createWorktree
import dev.myair.actions.ownBranch
import dev.myair.actions.rememberBase
import dev.myair.bots.BotChanges
import dev.myair.bots.BotService
import dev.myair.bots.applyMemoryUpdate
import dev.myair.bots.resolveBotFolder
import dev.myair.editor.ClaudeSessionOpener
import dev.myair.editor.projectBase
import dev.myair.service.ClaudeSessionsService
import dev.myair.store.ProfileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID
import kotlin.io.path.isDirectory

/**
 * Lets a bot's manager, its triggered runs, or any session inspect and manage a My Air bot folder:
 * read config/SOUL.md/MEMORY.md/runs, update SOUL.md or MEMORY.md, change triggers/settings, run now, or spawn an
 * isolated worker session in the bot's folder.
 */
@Suppress("FunctionName")
class BotMcpToolset : McpToolset {
    override fun isExperimental() = false

    @McpTool
    @McpDescription(
        "Reads a My Air bot folder as JSON: folder (id), path, enabled, profile, model, effort, dir, addDirs, worktree, " +
            "base, allowedTools, manager, soul (SOUL.md), memory (MEMORY.md), triggers (each with schedule and nextSlot), " +
            "and recentRuns (newest 20 with state, liveStatus, error, worktree, branch).",
    )
    suspend fun my_air_bot_get(
        @McpDescription("The bot folder's id, or its path (names joined by /, e.g. my-air/Bot: Repo Gardener).") folder: String,
    ): String {
        val (id, path, bot, live) = withBot(folder) { service, id ->
            val sessions = ClaudeSessionsService.getInstance()
            BotSnapshot(id, sessions.folders.pathOf(id), service.bot(id), sessions.live)
        }
        val (soul, memory, runs) = withContext(Dispatchers.IO) {
            val service = BotService.getInstance()
            Triple(service.readSoul(id), service.readMemory(id), service.runsOf(id))
        }
        val zone = ZoneId.systemDefault()
        return botGetJson(id, path, bot, soul, memory, runs, live, ZonedDateTime.now(zone), zone)
    }

    @McpTool
    @McpDescription(
        "Updates a bot's SOUL.md (its role, rules, communication style, and operating boundaries). " +
            "Replaces SOUL.md atomically and refreshes open bot tabs.",
    )
    suspend fun my_air_bot_soul_update(
        @McpDescription("The bot folder's id or path, as for my_air_bot_get.") folder: String,
        @McpDescription("The full new Markdown content of SOUL.md.") content: String,
    ): String = withBot(folder) { service, id ->
        service.writeSoul(id, content)
        botFileUpdatedJson(id, ClaudeSessionsService.getInstance().folders.pathOf(id), "SOUL.md", content.length)
    }

    @McpTool
    @McpDescription(
        "Updates a bot's persistent MEMORY.md (durable facts, preferences, and lessons learned across runs). " +
            "mode is 'append' (adds a new entry separated by a blank line) or 'replace' (rewrites the whole file to consolidate). " +
            "Previous non-empty versions are snapshotted automatically under memory-history/.",
    )
    suspend fun my_air_bot_memory_update(
        @McpDescription("The bot folder's id or path, as for my_air_bot_get.") folder: String,
        @McpDescription("'append' to add a note, or 'replace' to rewrite/consolidate MEMORY.md.") mode: String,
        @McpDescription("Markdown content to append or replace with.") content: String,
    ): String = withBot(folder) { service, id ->
        val updated = applyMemoryUpdate(service.readMemory(id), mode, content)
        service.writeMemory(id, updated)
        botFileUpdatedJson(id, ClaudeSessionsService.getInstance().folders.pathOf(id), "MEMORY.md", updated.length)
    }

    @McpTool
    @McpDescription(
        "Applies changes to a bot's triggers and settings, all or none. changes is a JSON array applied in order: " +
            "{\"op\":\"add_trigger\",\"name\":\"...\",\"prompt\":\"...\",\"kind\":\"weekly|interval|manual\",\"enabled\":true," +
            "\"days\":[\"MONDAY\",...],\"time\":\"09:00\" (for weekly),\"everyMinutes\":120,\"from\":\"09:00\",\"until\":\"18:00\" (for interval)," +
            "\"worktree\":true,\"base\":\"main\" (optional overrides)," +
            "\"gatekeeper\":{\"kind\":\"shell\",\"command\":\"...\",\"condition\":\"non_zero_exit|zero_exit|non_empty_output\",\"timeoutSeconds\":60} " +
            "or {\"kind\":\"haiku\",\"question\":\"...\",\"command\":\"...(optional probe)\",\"timeoutSeconds\":60} (optional pre-check; null clears)}, " +
            "{\"op\":\"update_trigger\",\"id\":\"TR1\",...}, {\"op\":\"delete_trigger\",\"id\":\"TR1\"}, " +
            "{\"op\":\"set_enabled\",\"enabled\":true}, " +
            "{\"op\":\"set_settings\",\"model\":\"...\",\"effort\":\"...\",\"dir\":\"...\",\"addDirs\":[...],\"worktree\":true,\"base\":\"...\",\"allowedTools\":[...],\"disabledMcpServers\":[...],\"profile\":\"...\"}. " +
            "Returns a compact summary by default; pass full true for the full bot JSON.",
    )
    suspend fun my_air_bot_triggers_apply(
        @McpDescription("The bot folder's id or path, as for my_air_bot_get.") folder: String,
        @McpDescription("JSON array of trigger and setting changes.") changes: String,
        @McpDescription("true: return full bot JSON; default false.") full: Boolean? = null,
    ): String {
        val (id, path, updated, count, live) = withBot(folder) { service, id ->
            val count = try {
                JsonParser.parseString(changes).takeIf { it.isJsonArray }?.asJsonArray?.size() ?: 0
            } catch (_: Exception) { 0 }
            val updated = service.update(id) { BotChanges.apply(it, changes, Instant.now()) }
            val sessions = ClaudeSessionsService.getInstance()
            AppliedBot(id, sessions.folders.pathOf(id), updated, count, sessions.live)
        }
        if (full != true) return botApplyJson(id, path, updated, count)
        val (soul, memory, runs) = withContext(Dispatchers.IO) {
            val service = BotService.getInstance()
            Triple(service.readSoul(id), service.readMemory(id), service.runsOf(id))
        }
        val zone = ZoneId.systemDefault()
        return botGetJson(id, path, updated, soul, memory, runs, live, ZonedDateTime.now(zone), zone)
    }

    @McpTool
    @McpDescription(
        "Runs a bot immediately as a tracked detached session (respecting the bot's worktree, model, profile, SOUL.md, and MEMORY.md). " +
            "Pass trigger (e.g. TR1) to run a configured trigger, or prompt for an ad-hoc run (or both to override the trigger's prompt). " +
            "Pass check_gatekeeper true to evaluate the trigger's gatekeeper first (returns {\"skipped\":true,\"reason\":\"...\"} if skipped). " +
            "Returns JSON with id (session id), cwd, project, and optional branch.",
    )
    suspend fun my_air_bot_run_now(
        @McpDescription("The bot folder's id or path, as for my_air_bot_get.") folder: String,
        @McpDescription("Optional trigger id such as TR1.") trigger: String? = null,
        @McpDescription("Optional prompt (required when trigger is omitted; overrides the trigger's prompt when given).") prompt: String? = null,
        @McpDescription("true: run the trigger's gatekeeper pre-check first; default false (manual runs bypass gatekeeper).") check_gatekeeper: Boolean? = null,
    ): String {
        val id = withBot(folder) { _, id -> id }
        val started = try {
            BotService.getInstance().runNow(id, trigger, prompt, check_gatekeeper == true)
        } catch (e: IllegalArgumentException) {
            throw McpExpectedError(e.message ?: e.toString())
        } catch (e: IllegalStateException) {
            throw McpExpectedError(e.message ?: e.toString())
        } catch (e: GitFailure) {
            throw McpExpectedError(e.message ?: e.toString())
        }
        val gson = com.google.gson.GsonBuilder().create()
        if (started.skippedReason != null) {
            return gson.toJson(linkedMapOf("skipped" to true, "reason" to started.skippedReason))
        }
        return gson.toJson(
            linkedMapOf<String, Any?>(
                "id" to started.session,
                "cwd" to started.cwd.toString(),
                "project" to started.project.toString(),
            ).apply {
                started.branch?.let { put("branch", it) }
            },
        )
    }

    @McpTool
    @McpDescription(
        "Spawns a worker Claude Code session inside a bot's folder, inheriting the bot's SOUL.md and MEMORY.md, " +
            "optionally inside a fresh isolated git worktree off base (defaulting to the bot's worktree/base settings). " +
            "Opens the worker in an editor tab and returns its id, cwd, and project.",
    )
    suspend fun my_air_bot_spawn_worker(
        @McpDescription("The bot folder's id or path, as for my_air_bot_get.") folder: String,
        @McpDescription("The worker's full task prompt.") prompt: String,
        @McpDescription("Whether to start in a new isolated git worktree; defaults to the bot's worktree setting.") worktree: Boolean? = null,
        @McpDescription("Base branch for the worktree; defaults to the bot's base or the repository's default branch.") base: String? = null,
        @McpDescription("Name of the new branch made off base (only when worktree is true); without it one is made up, so the worker never commits to base itself.") branch: String? = null,
        @McpDescription("Optional model override.") model: String? = null,
        @McpDescription("Optional effort override.") effort: String? = null,
    ): String {
        val project = currentCoroutineContext().project
        val (id, bot, baseDir, profile) = withBot(folder) { service, id ->
            require(prompt.isNotBlank()) { "prompt cannot be blank" }
            val b = service.bot(id)
            val useWt = worktree ?: b.worktree
            require(branch == null || useWt) { "branch requires worktree=true" }
            val folderDir = ClaudeSessionsService.getInstance().folders.startFolder(id)?.startDir?.let(Path::of)
            val resolvedDir = b.dir?.let(Path::of) ?: folderDir ?: projectBase(project)
            require(resolvedDir.isDirectory()) { "directory does not exist: $resolvedDir" }
            val missingAdd = b.addDirs.filterNot { Path.of(it).isDirectory() }
            require(missingAdd.isEmpty()) { "added directories do not exist: ${missingAdd.joinToString()}" }
            val prof = ProfileStore.getInstance().byName(b.profile)
            WorkerPrep(id, b, resolvedDir, prof)
        }
        val sessionId = UUID.randomUUID().toString()
        val useWt = worktree ?: bot.worktree
        val (repo, chosenBase, cwd) = if (useWt) {
            withContext(Dispatchers.IO) {
                try {
                    val r = Git.repo(baseDir)
                    val targetBase = base ?: bot.base ?: r.default
                    val wt = createWorktree(r, targetBase, branch ?: ownBranch(targetBase, LocalDate.now(), sessionId), sessionId, emptyList())
                    Triple(r, targetBase, wt)
                } catch (e: IllegalArgumentException) {
                    throw McpExpectedError(e.message ?: e.toString())
                } catch (e: GitFailure) {
                    throw McpExpectedError(e.message ?: e.toString())
                }
            }
        } else {
            Triple(null, null, baseDir)
        }
        val effectiveModel = model ?: bot.model
        val effectiveEffort = effort ?: bot.effort
        val args = buildList {
            effectiveModel?.let { add("--model"); add(it) }
            effectiveEffort?.let { add("--effort"); add(it) }
            bot.addDirs.forEach { add("--add-dir"); add(it) }
            if (bot.allowedTools.isNotEmpty()) {
                add("--allowedTools"); add(bot.allowedTools.joinToString(","))
            }
            add("--"); add(prompt)
        }
        withContext(Dispatchers.EDT) {
            if (repo != null && chosenBase != null) rememberBase(repo, chosenBase)
            BotService.getInstance().registerRunSession(sessionId, id, null)
            ClaudeSessionOpener.startNew(
                project = project,
                sessionProject = baseDir,
                cwd = cwd,
                id = sessionId,
                args = args,
                plan = null,
                folderId = id,
                profile = profile,
                disabledMcpServers = bot.disabledMcpServers,
            )
        }
        return startedJson(sessionId, cwd, baseDir)
    }

    private data class BotSnapshot(val id: String, val path: String, val bot: dev.myair.store.BotConfig, val live: Map<String, dev.myair.claude.LiveSession>)
    private data class AppliedBot(val id: String, val path: String, val bot: dev.myair.store.BotConfig, val count: Int, val live: Map<String, dev.myair.claude.LiveSession>)
    private data class WorkerPrep(val id: String, val bot: dev.myair.store.BotConfig, val baseDir: Path, val profile: dev.myair.store.Profile)

    private suspend fun <T> withBot(folder: String, block: (BotService, String) -> T): T = withContext(Dispatchers.EDT) {
        val sessions = ClaudeSessionsService.getInstance()
        sessions.foldersError?.let { throw McpExpectedError("Cannot read ${sessions.structureFile}: $it") }
        try {
            val service = BotService.getInstance()
            val id = resolveBotFolder(sessions.folders, service.bots.keys, folder)
            service.bots.getValue(id).onFailure { throw IllegalArgumentException("the bot '$folder' cannot be read: ${it.message}", it) }
            block(service, id)
        } catch (e: IllegalArgumentException) {
            throw McpExpectedError(e.message ?: e.toString())
        }
    }
}
