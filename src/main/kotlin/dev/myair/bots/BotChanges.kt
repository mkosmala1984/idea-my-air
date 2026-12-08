package dev.myair.bots

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.myair.folders.SessionFolders
import dev.myair.store.BotConfig
import dev.myair.store.BotGatekeeper
import dev.myair.store.BotTrigger
import dev.myair.store.GatekeeperKind
import dev.myair.store.ShellCondition
import dev.myair.store.TriggerKind
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.format.DateTimeParseException

/** The bots whose folder is still in [structure]; others stay on disk so a restored folder finds its bot. */
fun botsInStructure(all: Map<String, Result<BotConfig>>, structure: SessionFolders): Map<String, Result<BotConfig>> =
    all.filterKeys { structure.find(it) != null }

/** The folder id of the bot managed by session [sessionId], or null. */
fun managedBotFolder(bots: Map<String, Result<BotConfig>>, sessionId: String): String? =
    bots.entries.firstOrNull { (_, r) -> r.getOrNull()?.manager?.session == sessionId }?.key

/**
 * Updates `MEMORY.md` text according to [mode]:
 * - `replace`: replaces the whole file with [content].
 * - `append`: appends [content] separated by a blank line when [current] is non-blank.
 */
fun applyMemoryUpdate(current: String, mode: String, content: String): String = when (mode) {
    "replace" -> content.trimEnd() + if (content.isNotEmpty()) "\n" else ""
    "append" -> {
        val added = content.trim()
        require(added.isNotEmpty()) { "append content cannot be blank" }
        if (current.isBlank()) "$added\n" else "${current.trimEnd()}\n\n$added\n"
    }
    else -> throw IllegalArgumentException("unknown memory update mode '$mode', expected 'append' or 'replace'")
}

/**
 * Pure edits to [BotConfig]: adding, updating and deleting triggers, plus updating bot-level settings.
 * [apply] folds a JSON array of change ops all-or-none; any unknown op or field throws naming the 1-based change.
 */
object BotChanges {
    private val ADD_TRIGGER_FIELDS = setOf("op", "name", "prompt", "kind", "enabled", "days", "time", "everyMinutes", "from", "until", "worktree", "base", "gatekeeper")
    private val UPDATE_TRIGGER_FIELDS = setOf("op", "id", "name", "prompt", "kind", "enabled", "days", "time", "everyMinutes", "from", "until", "worktree", "base", "gatekeeper")
    private val GATEKEEPER_FIELDS = setOf("kind", "command", "condition", "question", "timeoutSeconds")
    private val DELETE_TRIGGER_FIELDS = setOf("op", "id")
    private val SET_ENABLED_FIELDS = setOf("op", "enabled")
    private val SET_SETTINGS_FIELDS = setOf("op", "model", "effort", "dir", "addDirs", "worktree", "base", "allowedTools", "disabledMcpServers", "profile")

    fun addTrigger(
        bot: BotConfig, name: String, prompt: String, kind: TriggerKind, enabled: Boolean,
        days: Set<DayOfWeek>, time: LocalTime?, everyMinutes: Int?, from: LocalTime?, until: LocalTime?,
        worktree: Boolean?, base: String?, now: Instant, gatekeeper: BotGatekeeper? = null,
    ): BotConfig {
        val id = "TR${bot.next}"
        val trigger = BotTrigger(id, name.trim(), prompt, kind, enabled, days, time, everyMinutes, from, until, worktree, base, since = now, gatekeeper = gatekeeper)
        return bot.copy(triggers = bot.triggers + trigger, next = bot.next + 1)
    }

    /** Updates [old] with [new] at [now]: changing schedule or re-enabling sets `since = now` so past slots never fire. */
    fun editedTrigger(old: BotTrigger, new: BotTrigger, now: Instant): BotTrigger {
        val scheduleChanged = old.kind != new.kind || old.days != new.days || old.time != new.time ||
            old.everyMinutes != new.everyMinutes || old.from != new.from || old.until != new.until
        val reEnabled = new.enabled && !old.enabled
        return new.copy(since = if (scheduleChanged || reEnabled) now else old.since)
    }

    fun updateTrigger(bot: BotConfig, id: String, now: Instant, edit: (BotTrigger) -> BotTrigger): BotConfig {
        val index = bot.triggers.indexOfFirst { it.id == id }
        require(index >= 0) { "no trigger '$id'" }
        val old = bot.triggers[index]
        val updated = editedTrigger(old, edit(old), now)
        return bot.copy(triggers = bot.triggers.toMutableList().apply { set(index, updated) })
    }

    fun deleteTrigger(bot: BotConfig, id: String): BotConfig {
        require(bot.triggers.any { it.id == id }) { "no trigger '$id'" }
        return bot.copy(triggers = bot.triggers.filterNot { it.id == id })
    }

    /** Applies a JSON array of changes to [bot] in order, all or none. */
    fun apply(bot: BotConfig, changesJson: String, now: Instant): BotConfig {
        val parsed = try {
            JsonParser.parseString(changesJson)
        } catch (e: Exception) {
            throw IllegalArgumentException("changes is not valid JSON: ${e.message}", e)
        }
        require(parsed.isJsonArray) { "changes must be a JSON array" }
        return parsed.asJsonArray.foldIndexed(bot) { idx, acc, el ->
            val label = "change ${idx + 1}"
            require(el.isJsonObject) { "$label must be a JSON object" }
            val o = el.asJsonObject
            val op = o.reqString("op", label)
            when (op) {
                "add_trigger" -> {
                    o.checkFields(ADD_TRIGGER_FIELDS, label)
                    val kind = TriggerKind.of(o.reqString("kind", label))
                    addTrigger(
                        bot = acc,
                        name = o.reqString("name", label),
                        prompt = o.reqString("prompt", label),
                        kind = kind,
                        enabled = o.optBoolean("enabled", label) ?: true,
                        days = o.optDays("days", label).orEmpty(),
                        time = o.optTime("time", label),
                        everyMinutes = o.optInt("everyMinutes", label),
                        from = o.optTime("from", label),
                        until = o.optTime("until", label),
                        worktree = o.optBoolean("worktree", label),
                        base = o.optString("base", label),
                        now = now,
                        gatekeeper = o.optGatekeeper(label),
                    )
                }
                "update_trigger" -> {
                    o.checkFields(UPDATE_TRIGGER_FIELDS, label)
                    val id = o.reqString("id", label)
                    updateTrigger(acc, id, now) { old ->
                        val newKind = if (o.has("kind")) TriggerKind.of(o.reqString("kind", label)) else old.kind
                        val kindChanged = newKind != old.kind
                        // Clear schedule fields belonging to the previous kind when switching kinds.
                        val days = if (o.has("days")) o.optDays("days", label).orEmpty() else if (newKind == TriggerKind.MANUAL) emptySet() else old.days
                        val time = if (o.has("time")) o.optTime("time", label) else if (kindChanged && newKind != TriggerKind.WEEKLY) null else old.time
                        val every = if (o.has("everyMinutes")) o.optInt("everyMinutes", label) else if (kindChanged && newKind != TriggerKind.INTERVAL) null else old.everyMinutes
                        val from = if (o.has("from")) o.optTime("from", label) else if (kindChanged && newKind != TriggerKind.INTERVAL) null else old.from
                        val until = if (o.has("until")) o.optTime("until", label) else if (kindChanged && newKind != TriggerKind.INTERVAL) null else old.until
                        BotTrigger(
                            id = old.id,
                            name = if (o.has("name")) o.reqString("name", label).trim() else old.name,
                            prompt = if (o.has("prompt")) o.reqString("prompt", label) else old.prompt,
                            kind = newKind,
                            enabled = if (o.has("enabled")) requireNotNull(o.optBoolean("enabled", label)) { "$label: enabled cannot be null" } else old.enabled,
                            days = days,
                            time = time,
                            everyMinutes = every,
                            from = from,
                            until = until,
                            worktree = if (o.has("worktree")) o.optBoolean("worktree", label) else old.worktree,
                            base = if (o.has("base")) o.optString("base", label) else old.base,
                            since = old.since,
                            gatekeeper = if (o.has("gatekeeper")) o.optGatekeeper(label) else old.gatekeeper,
                        )
                    }
                }
                "delete_trigger" -> {
                    o.checkFields(DELETE_TRIGGER_FIELDS, label)
                    deleteTrigger(acc, o.reqString("id", label))
                }
                "set_enabled" -> {
                    o.checkFields(SET_ENABLED_FIELDS, label)
                    acc.copy(enabled = requireNotNull(o.optBoolean("enabled", label)) { "$label: enabled is required" })
                }
                "set_settings" -> {
                    o.checkFields(SET_SETTINGS_FIELDS, label)
                    acc.copy(
                        model = if (o.has("model")) o.optString("model", label) else acc.model,
                        effort = if (o.has("effort")) o.optString("effort", label) else acc.effort,
                        dir = if (o.has("dir")) o.optString("dir", label) else acc.dir,
                        addDirs = if (o.has("addDirs")) o.reqStrings("addDirs", label) else acc.addDirs,
                        worktree = if (o.has("worktree")) requireNotNull(o.optBoolean("worktree", label)) { "$label: worktree cannot be null" } else acc.worktree,
                        base = if (o.has("base")) o.optString("base", label) else acc.base,
                        allowedTools = if (o.has("allowedTools")) o.reqStrings("allowedTools", label) else acc.allowedTools,
                        disabledMcpServers = if (o.has("disabledMcpServers")) o.reqStrings("disabledMcpServers", label) else acc.disabledMcpServers,
                        profile = if (o.has("profile")) o.reqString("profile", label) else acc.profile,
                    )
                }
                else -> throw IllegalArgumentException("$label: unknown op '$op'")
            }
        }
    }

    private fun JsonObject.checkFields(allowed: Set<String>, label: String) {
        val unknown = keySet() - allowed
        require(unknown.isEmpty()) { "$label: unknown field(s) ${unknown.sorted()}" }
    }

    private fun JsonObject.reqString(key: String, label: String): String {
        val el = get(key) ?: throw IllegalArgumentException("$label: missing '$key'")
        require(el.isJsonPrimitive && el.asJsonPrimitive.isString) { "$label: '$key' must be a string" }
        return el.asString
    }

    private fun JsonObject.optString(key: String, label: String): String? {
        val el = get(key) ?: return null
        if (el.isJsonNull) return null
        require(el.isJsonPrimitive && el.asJsonPrimitive.isString) { "$label: '$key' must be a string or null" }
        return el.asString
    }

    private fun JsonObject.optBoolean(key: String, label: String): Boolean? {
        val el = get(key) ?: return null
        if (el.isJsonNull) return null
        require(el.isJsonPrimitive && el.asJsonPrimitive.isBoolean) { "$label: '$key' must be a boolean or null" }
        return el.asBoolean
    }

    private fun JsonObject.optInt(key: String, label: String): Int? {
        val el = get(key) ?: return null
        if (el.isJsonNull) return null
        require(el.isJsonPrimitive && el.asJsonPrimitive.isNumber) { "$label: '$key' must be an integer or null" }
        return el.asInt
    }

    private fun JsonObject.optTime(key: String, label: String): LocalTime? = optString(key, label)?.let {
        try {
            LocalTime.parse(it)
        } catch (e: DateTimeParseException) {
            throw IllegalArgumentException("$label: '$key' is not HH:mm time: '$it'", e)
        }
    }

    private fun JsonObject.optDays(key: String, label: String): Set<DayOfWeek>? {
        val el = get(key) ?: return null
        if (el.isJsonNull) return null
        return parseDaysArray(el, key, label)
    }

    private fun JsonObject.reqStrings(key: String, label: String): List<String> {
        val el = get(key) ?: throw IllegalArgumentException("$label: missing '$key'")
        require(el.isJsonArray) { "$label: '$key' must be an array" }
        return el.asJsonArray.map { item ->
            require(item.isJsonPrimitive && item.asJsonPrimitive.isString) { "$label: '$key' items must be strings" }
            item.asString
        }
    }

    private fun JsonObject.optGatekeeper(label: String): BotGatekeeper? {
        val el = get("gatekeeper") ?: return null
        if (el.isJsonNull) return null
        require(el.isJsonObject) { "$label: 'gatekeeper' must be an object or null" }
        val g = el.asJsonObject
        val gLabel = "$label gatekeeper"
        g.checkFields(GATEKEEPER_FIELDS, gLabel)
        val kind = GatekeeperKind.of(g.reqString("kind", gLabel))
        return BotGatekeeper(
            kind = kind,
            command = g.optString("command", gLabel),
            condition = g.optString("condition", gLabel)?.let(ShellCondition::of) ?: ShellCondition.NON_ZERO_EXIT,
            question = g.optString("question", gLabel),
            timeoutSeconds = g.optInt("timeoutSeconds", gLabel) ?: BotGatekeeper.DEFAULT_TIMEOUT_SECONDS,
        )
    }

    private fun parseDaysArray(el: JsonElement, key: String, label: String): Set<DayOfWeek> {
        require(el.isJsonArray) { "$label: '$key' must be an array of weekday names" }
        return el.asJsonArray.map { item ->
            require(item.isJsonPrimitive && item.asJsonPrimitive.isString) { "$label: '$key' items must be strings" }
            val raw = item.asString.trim().uppercase()
            DayOfWeek.entries.firstOrNull { it.name == raw || it.name.startsWith(raw) && raw.length >= 3 }
                ?: throw IllegalArgumentException("$label: invalid weekday '${item.asString}'")
        }.toSet()
    }
}
