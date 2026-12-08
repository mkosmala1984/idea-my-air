package dev.myair.mcp

import com.google.gson.GsonBuilder
import dev.myair.bots.BotRunRecord
import dev.myair.bots.nextSlot
import dev.myair.bots.triggerScheduleText
import dev.myair.claude.LiveSession
import dev.myair.store.BotConfig
import dev.myair.store.DEFAULT_PROFILE
import java.time.ZoneId
import java.time.ZonedDateTime

private val botGson = GsonBuilder().create()

/** What `my_air_bot_get` returns: config, SOUL.md, MEMORY.md, triggers with next slots, and recent runs. */
fun botGetJson(
    folderId: String,
    path: String,
    bot: BotConfig,
    soul: String,
    memory: String,
    runs: List<BotRunRecord>,
    live: Map<String, LiveSession>,
    now: ZonedDateTime,
    zone: ZoneId,
): String = botGson.toJson(
    linkedMapOf<String, Any?>(
        "folder" to folderId,
        "path" to path,
        "enabled" to bot.enabled,
        "profile" to bot.profile,
        "worktree" to bot.worktree,
        "soul" to soul,
        "memory" to memory,
        "triggers" to bot.triggers.map { t ->
            linkedMapOf<String, Any?>(
                "id" to t.id,
                "name" to t.name,
                "kind" to t.kind.label,
                "schedule" to triggerScheduleText(t),
                "enabled" to t.enabled,
                "prompt" to t.prompt,
                "nextSlot" to nextSlot(t, now)?.toOffsetDateTime()?.toString(),
            ).apply {
                t.worktree?.let { put("worktree", it) }
                t.base?.let { put("base", it) }
                t.gatekeeper?.let { g ->
                    put(
                        "gatekeeper",
                        linkedMapOf<String, Any?>(
                            "kind" to g.kind.label,
                            "timeoutSeconds" to g.timeoutSeconds,
                        ).apply {
                            g.command?.let { put("command", it) }
                            if (g.kind == dev.myair.store.GatekeeperKind.SHELL) put("condition", g.condition.label)
                            g.question?.let { put("question", it) }
                        },
                    )
                }
            }
        },
        "recentRuns" to runs.take(20).map { r ->
            linkedMapOf<String, Any?>(
                "triggerId" to r.triggerId,
                "triggerName" to r.triggerName,
                "session" to r.session,
                "state" to r.state.name.lowercase(),
                "manual" to r.manual,
                "startedAt" to r.startedAt.atZone(zone).toOffsetDateTime().toString(),
            ).apply {
                live[r.session]?.status?.let { put("liveStatus", it.name.lowercase()) }
                r.error?.let { put("error", it) }
                r.worktree?.let { put("worktree", it) }
                r.branch?.let { put("branch", it) }
            }
        },
    ).apply {
        bot.model?.let { put("model", it) }
        bot.effort?.let { put("effort", it) }
        bot.dir?.let { put("dir", it) }
        bot.base?.let { put("base", it) }
        if (bot.addDirs.isNotEmpty()) put("addDirs", bot.addDirs)
        if (bot.allowedTools.isNotEmpty()) put("allowedTools", bot.allowedTools)
        if (bot.disabledMcpServers.isNotEmpty()) put("disabledMcpServers", bot.disabledMcpServers)
        bot.manager?.let { m ->
            put(
                "manager",
                linkedMapOf<String, Any?>("session" to m.session, "cwd" to m.cwd.toString(), "project" to m.project.toString()).apply {
                    if (m.profile != DEFAULT_PROFILE) put("profile", m.profile)
                },
            )
        }
    },
)

fun botApplyJson(folderId: String, path: String, bot: BotConfig, applied: Int): String = botGson.toJson(
    linkedMapOf(
        "ok" to true,
        "folder" to folderId,
        "path" to path,
        "applied" to applied,
        "enabled" to bot.enabled,
        "triggers" to bot.triggers.size,
    ),
)

fun botFileUpdatedJson(folderId: String, path: String, file: String, chars: Int): String = botGson.toJson(
    linkedMapOf("ok" to true, "folder" to folderId, "path" to path, "file" to file, "chars" to chars),
)
