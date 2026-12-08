package dev.myair.store

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * How a [BotTrigger] fires:
 * - [WEEKLY]: once per listed day of week at [BotTrigger.time] (local time).
 * - [INTERVAL]: every [BotTrigger.everyMinutes] on listed days within `[from, until]` (local time).
 * - [MANUAL]: on-demand only (Run now or MCP).
 */
enum class TriggerKind(val label: String) {
    WEEKLY("weekly"),
    INTERVAL("interval"),
    MANUAL("manual"),
    ;

    companion object {
        fun of(label: String): TriggerKind = entries.firstOrNull { it.label == label || it.name == label }
            ?: throw IllegalArgumentException("unknown trigger kind '$label', expected one of ${entries.map { it.label }}")
    }
}

/** How a [BotGatekeeper] decides whether a scheduled trigger should wake the full bot session. */
enum class GatekeeperKind(val label: String) {
    /** Runs a shell command in the bot's working directory (0 tokens). */
    SHELL("shell"),

    /** Runs a fast headless `claude -p --model haiku` structured check over a probe/git snapshot. */
    HAIKU("haiku"),
    ;

    companion object {
        fun of(label: String): GatekeeperKind = entries.firstOrNull { it.label == label || it.name == label }
            ?: throw IllegalArgumentException("unknown gatekeeper kind '$label', expected one of ${entries.map { it.label }}")
    }
}

/** When a [GatekeeperKind.SHELL] pre-check wakes the full bot session. */
enum class ShellCondition(val label: String) {
    /** Exit code 0 skips (healthy); non-zero exit wakes the bot with stdout/stderr. */
    NON_ZERO_EXIT("non_zero_exit"),

    /** Exit code 0 wakes the bot; non-zero exit skips. */
    ZERO_EXIT("zero_exit"),

    /** Exit code 0 with non-empty stdout wakes the bot; empty stdout skips; non-zero exit fails the gatekeeper. */
    NON_EMPTY_OUTPUT("non_empty_output"),
    ;

    companion object {
        fun of(label: String): ShellCondition = entries.firstOrNull { it.label == label || it.name == label }
            ?: throw IllegalArgumentException("unknown shell condition '$label', expected one of ${entries.map { it.label }}")
    }
}

/**
 * Lightweight pre-check evaluated before creating a worktree or starting a full Claude Code session:
 * - [GatekeeperKind.SHELL]: runs [command] and evaluates [condition] (0 tokens).
 * - [GatekeeperKind.HAIKU]: asks Haiku [question] over [command]'s output (or an automatic git status/log snapshot).
 */
data class BotGatekeeper(
    val kind: GatekeeperKind,
    val command: String? = null,
    val condition: ShellCondition = ShellCondition.NON_ZERO_EXIT,
    val question: String? = null,
    val timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
) {
    init {
        require(timeoutSeconds in MIN_TIMEOUT_SECONDS..MAX_TIMEOUT_SECONDS) {
            "gatekeeper timeoutSeconds must be in $MIN_TIMEOUT_SECONDS..$MAX_TIMEOUT_SECONDS, was $timeoutSeconds"
        }
        require(command == null || command.isNotBlank()) { "gatekeeper command cannot be blank" }
        require(question == null || question.isNotBlank()) { "gatekeeper question cannot be blank" }
        when (kind) {
            GatekeeperKind.SHELL -> {
                require(command != null) { "shell gatekeeper requires a command" }
                require(question == null) { "shell gatekeeper cannot set question" }
            }
            GatekeeperKind.HAIKU -> {
                require(question != null) { "haiku gatekeeper requires a question" }
            }
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_SECONDS = 60
        const val MIN_TIMEOUT_SECONDS = 5
        const val MAX_TIMEOUT_SECONDS = 600
    }
}

/**
 * One trigger of a bot. [id] has the form `TR<n>` and is unique within its bot. Slots before [since] never fire.
 * [worktree] and [base] override the bot's defaults when non-null. [gatekeeper] optionally gates scheduled runs.
 */
data class BotTrigger(
    val id: String,
    val name: String,
    val prompt: String,
    val kind: TriggerKind,
    val enabled: Boolean = true,
    val days: Set<DayOfWeek> = emptySet(),
    val time: LocalTime? = null,
    val everyMinutes: Int? = null,
    val from: LocalTime? = null,
    val until: LocalTime? = null,
    val worktree: Boolean? = null,
    val base: String? = null,
    val since: Instant = Instant.EPOCH,
    val gatekeeper: BotGatekeeper? = null,
) {
    init {
        require(id.isNotBlank()) { "trigger has a blank id" }
        require(name.isNotBlank() && '\n' !in name && '\r' !in name) { "trigger $id has an invalid name" }
        require(prompt.isNotBlank()) { "trigger $id has a blank prompt" }
        require(base == null || base.isNotBlank()) { "trigger $id has a blank base branch" }
        when (kind) {
            TriggerKind.WEEKLY -> {
                require(days.isNotEmpty()) { "weekly trigger $id must name at least one day" }
                require(time != null) { "weekly trigger $id must have a time" }
                require(everyMinutes == null && from == null && until == null) { "weekly trigger $id cannot set interval fields" }
            }
            TriggerKind.INTERVAL -> {
                require(days.isNotEmpty()) { "interval trigger $id must name at least one day" }
                require(everyMinutes != null && everyMinutes in MIN_INTERVAL_MINUTES..MAX_INTERVAL_MINUTES) {
                    "interval trigger $id everyMinutes must be in $MIN_INTERVAL_MINUTES..$MAX_INTERVAL_MINUTES, was $everyMinutes"
                }
                val start = requireNotNull(from) { "interval trigger $id must have 'from'" }
                val end = requireNotNull(until) { "interval trigger $id must have 'until'" }
                require(!end.isBefore(start)) { "interval trigger $id 'until' ($end) is before 'from' ($start)" }
                require(time == null) { "interval trigger $id cannot set 'time'" }
            }
            TriggerKind.MANUAL -> {
                require(days.isEmpty() && time == null && everyMinutes == null && from == null && until == null) {
                    "manual trigger $id cannot set schedule fields"
                }
            }
        }
    }

    companion object {
        const val MIN_INTERVAL_MINUTES = 5
        const val MAX_INTERVAL_MINUTES = 24 * 60
    }
}

/**
 * The configuration of a bot folder (`~/.my-air/bots/<folderId>/bot.json`):
 * - [enabled]: global switch; when false no scheduled trigger fires.
 * - [profile], [model], [effort], [dir], [addDirs], [allowedTools], [disabledMcpServers]: defaults for runs.
 * - [worktree] and [base]: when [worktree] is true, runs create an isolated git worktree off [base] (or the repo's default branch when [base] is null).
 * - [manager]: the bot's manager session shown beside the bot panel in `BotEditor`.
 * - [triggers]: ordered list of triggers; [next] is the next `TR<n>` counter (never lowered).
 */
data class BotConfig(
    val enabled: Boolean = true,
    val profile: String = DEFAULT_PROFILE,
    val model: String? = null,
    val effort: String? = null,
    val dir: String? = null,
    val addDirs: List<String> = emptyList(),
    val worktree: Boolean = false,
    val base: String? = null,
    val allowedTools: List<String> = emptyList(),
    val disabledMcpServers: List<String> = emptyList(),
    val manager: PlanManager? = null,
    val triggers: List<BotTrigger> = emptyList(),
    val next: Int = 1,
) {
    init {
        require(profile.isNotBlank()) { "bot profile cannot be blank" }
        require(model == null || model.isNotBlank()) { "bot model cannot be blank" }
        require(effort == null || effort.isNotBlank()) { "bot effort cannot be blank" }
        require(dir == null || dir.isNotBlank()) { "bot dir cannot be blank" }
        require(base == null || base.isNotBlank()) { "bot base branch cannot be blank" }
        require(addDirs.none { it.isBlank() }) { "bot addDirs contains a blank entry" }
        require(allowedTools.none { it.isBlank() }) { "bot allowedTools contains a blank entry" }
        require(disabledMcpServers.none { it.isBlank() }) { "bot disabledMcpServers contains a blank entry" }
        require(next >= 1) { "bot next counter must be >= 1, was $next" }
        val ids = triggers.map { it.id }
        require(ids.toSet().size == ids.size) { "duplicate trigger ids: $ids" }
    }

    fun trigger(id: String): BotTrigger = requireNotNull(triggers.firstOrNull { it.id == id }) { "no trigger '$id'" }

    /** Whether [trigger] runs in a worktree (trigger override else bot default). */
    fun usesWorktree(trigger: BotTrigger? = null): Boolean = trigger?.worktree ?: worktree

    /** The base branch for [trigger]'s worktree (trigger override else bot default; null means repo default). */
    fun baseFor(trigger: BotTrigger? = null): String? = trigger?.base ?: base

    /** CLI arguments for launching a run of this bot (without `--append-system-prompt*` or `--settings`). */
    fun claudeArgs(sessionId: String, prompt: String): List<String> = buildList {
        add("--session-id"); add(sessionId)
        model?.let { add("--model"); add(it) }
        effort?.let { add("--effort"); add(it) }
        addDirs.forEach { add("--add-dir"); add(it) }
        if (allowedTools.isNotEmpty()) {
            add("--allowedTools"); add(allowedTools.joinToString(","))
        }
        add("--"); add(prompt)
    }
}

/** The format `bot.json` is written in; a file of another format throws. */
const val BOT_FORMAT = 1

private val BOT_GSON = GsonBuilder().setPrettyPrinting().serializeNulls().disableHtmlEscaping().create()

fun BotConfig.toJson(): String = BOT_GSON.toJson(
    JsonObject().apply {
        addProperty("format", BOT_FORMAT)
        addProperty("enabled", enabled)
        addProperty("profile", profile)
        addProperty("model", model)
        addProperty("effort", effort)
        addProperty("dir", dir)
        add("addDirs", jsonStrings(addDirs))
        addProperty("worktree", worktree)
        addProperty("base", base)
        add("allowedTools", jsonStrings(allowedTools))
        add("disabledMcpServers", jsonStrings(disabledMcpServers))
        add("manager", manager?.let { m -> JsonObject().also { o -> m.fields().forEach { (k, v) -> o.addProperty(k, v) } } } ?: JsonNull.INSTANCE)
        addProperty("next", next)
        add("triggers", JsonArray().also { a ->
            triggers.forEach { t ->
                a.add(JsonObject().apply {
                    addProperty("id", t.id)
                    addProperty("name", t.name)
                    addProperty("prompt", t.prompt)
                    addProperty("kind", t.kind.label)
                    addProperty("enabled", t.enabled)
                    add("days", jsonStrings(t.days.sorted().map { it.name }))
                    addProperty("time", t.time?.toString())
                    addProperty("everyMinutes", t.everyMinutes)
                    addProperty("from", t.from?.toString())
                    addProperty("until", t.until?.toString())
                    addProperty("worktree", t.worktree)
                    addProperty("base", t.base)
                    addProperty("since", t.since.toString())
                    t.gatekeeper?.let { g ->
                        add("gatekeeper", JsonObject().apply {
                            addProperty("kind", g.kind.label)
                            addProperty("command", g.command)
                            addProperty("condition", g.condition.label)
                            addProperty("question", g.question)
                            addProperty("timeoutSeconds", g.timeoutSeconds)
                        })
                    }
                })
            }
        })
    },
)

private fun jsonStrings(values: List<String>) = JsonArray().also { a -> values.forEach(a::add) }

/** Parses `bot.json`: a missing or unknown key, a wrong type or another [BOT_FORMAT] throws naming [source]. */
fun parseBot(text: String, source: Path): BotConfig {
    val json = JsonParser.parseString(text)
    val format = Keys(json, "bot", source, setOf("format"), json.takeIf { it.isJsonObject }?.asJsonObject?.keySet().orEmpty()).int("format")
    check(format <= BOT_FORMAT) { "$source: format $format is newer than $BOT_FORMAT, which this My Air reads; update My Air" }
    check(format == BOT_FORMAT) { "$source: format is $format, not $BOT_FORMAT" }
    val root = Keys(
        json, "bot", source,
        required = setOf("format", "enabled", "profile", "model", "effort", "dir", "addDirs", "worktree", "base", "allowedTools", "disabledMcpServers", "manager", "next", "triggers"),
    )
    val manager = if (!root.element("manager").isJsonNull) {
        Keys(root.element("manager"), "manager", source, setOf("session", "cwd", "project"), setOf("profile")).run {
            PlanManager(string("session"), Path.of(string("cwd")), Path.of(string("project")), if (has("profile")) string("profile") else DEFAULT_PROFILE)
        }
    } else null
    val triggers = root.array("triggers").map { el ->
        Keys(
            el, "trigger", source,
            required = setOf("id", "name", "prompt", "kind", "enabled", "days", "time", "everyMinutes", "from", "until", "worktree", "base", "since"),
            optional = setOf("gatekeeper"),
        ).run {
            val id = string("id")
            val kind = try { TriggerKind.of(string("kind")) } catch (e: IllegalArgumentException) { throw IllegalStateException("$source: ${e.message}", e) }
            val days = strings("days").map { d ->
                try { DayOfWeek.valueOf(d) } catch (e: IllegalArgumentException) { throw IllegalStateException("$source: trigger $id has invalid day '$d'", e) }
            }.toSet()
            val worktree = if (element("worktree").isJsonNull) null else boolean("worktree")
            val since = parseInstant(string("since"), "since of trigger $id", source)
            val gatekeeper = if (has("gatekeeper") && !element("gatekeeper").isJsonNull) {
                Keys(
                    element("gatekeeper"), "gatekeeper of trigger $id", source,
                    required = setOf("kind", "command", "condition", "question", "timeoutSeconds"),
                ).run {
                    try {
                        BotGatekeeper(
                            kind = GatekeeperKind.of(string("kind")),
                            command = stringOrNull("command"),
                            condition = ShellCondition.of(string("condition")),
                            question = stringOrNull("question"),
                            timeoutSeconds = int("timeoutSeconds"),
                        )
                    } catch (e: IllegalArgumentException) {
                        throw IllegalStateException("$source: ${e.message}", e)
                    }
                }
            } else null
            try {
                BotTrigger(
                    id = id,
                    name = string("name"),
                    prompt = string("prompt"),
                    kind = kind,
                    enabled = boolean("enabled"),
                    days = days,
                    time = stringOrNull("time")?.let { parseLocalTime(it, "time of trigger $id", source) },
                    everyMinutes = intOrNull("everyMinutes"),
                    from = stringOrNull("from")?.let { parseLocalTime(it, "from of trigger $id", source) },
                    until = stringOrNull("until")?.let { parseLocalTime(it, "until of trigger $id", source) },
                    worktree = worktree,
                    base = stringOrNull("base"),
                    since = since,
                    gatekeeper = gatekeeper,
                )
            } catch (e: IllegalArgumentException) {
                throw IllegalStateException("$source: ${e.message}", e)
            }
        }
    }
    return try {
        BotConfig(
            enabled = root.boolean("enabled"),
            profile = root.string("profile"),
            model = root.stringOrNull("model"),
            effort = root.stringOrNull("effort"),
            dir = root.stringOrNull("dir"),
            addDirs = root.strings("addDirs"),
            worktree = root.boolean("worktree"),
            base = root.stringOrNull("base"),
            allowedTools = root.strings("allowedTools"),
            disabledMcpServers = root.strings("disabledMcpServers"),
            manager = manager,
            triggers = triggers,
            next = root.int("next"),
        )
    } catch (e: IllegalArgumentException) {
        throw IllegalStateException("$source: ${e.message}", e)
    }
}

private fun parseInstant(text: String, field: String, source: Path): Instant = try {
    Instant.parse(text)
} catch (e: DateTimeParseException) {
    throw IllegalStateException("$source: $field is not an instant: $text", e)
}

private fun parseLocalTime(text: String, field: String, source: Path): LocalTime = try {
    LocalTime.parse(text)
} catch (e: DateTimeParseException) {
    throw IllegalStateException("$source: $field is not a local time: $text", e)
}

/**
 * Storage for `~/.my-air/bots/<folderId>/`:
 * - `bot.json` (config, triggers, manager)
 * - `SOUL.md` (identity, rules, boundaries)
 * - `MEMORY.md` (durable context, with snapshots under `memory-history/`)
 * - `runs/` (per-trigger run records)
 */
class BotFiles(val root: Path, private val keepMemorySnapshots: Int = 20) {
    fun dir(folderId: String): Path = root.resolve(folderId)
    fun file(folderId: String): Path = dir(folderId).resolve("bot.json")
    fun soulFile(folderId: String): Path = dir(folderId).resolve("SOUL.md")
    fun memoryFile(folderId: String): Path = dir(folderId).resolve("MEMORY.md")
    fun memoryHistoryDir(folderId: String): Path = dir(folderId).resolve("memory-history")
    fun runsDir(folderId: String): Path = dir(folderId).resolve("runs")

    fun readAll(): Map<String, Result<BotConfig>> {
        if (!root.exists()) return emptyMap()
        return root.listDirectoryEntries().filter { it.isDirectory() && file(it.name).exists() }.associate {
            val f = file(it.name)
            it.name to runCatching { parseBot(f.readText(), f) }
        }
    }

    fun exists(folderId: String): Boolean = file(folderId).exists()

    fun read(folderId: String): BotConfig = file(folderId).let { parseBot(it.readText(), it) }

    fun write(folderId: String, bot: BotConfig): BotConfig {
        file(folderId).parent.createDirectories()
        writeAtomically(file(folderId), bot.toJson())
        return bot
    }

    fun readSoul(folderId: String): String = soulFile(folderId).let { if (it.exists()) it.readText() else "" }

    fun writeSoul(folderId: String, content: String) {
        val f = soulFile(folderId)
        f.parent.createDirectories()
        writeAtomically(f, content)
    }

    fun readMemory(folderId: String): String = memoryFile(folderId).let { if (it.exists()) it.readText() else "" }

    /** Writes `MEMORY.md` atomically, snapshotting any prior non-empty content into `memory-history/` (keeping the newest [keepMemorySnapshots]). */
    fun writeMemory(folderId: String, content: String, now: Instant = Instant.now()) {
        val f = memoryFile(folderId)
        f.parent.createDirectories()
        if (f.exists()) {
            val previous = f.readText()
            if (previous == content) return
            if (previous.isNotBlank()) snapshotMemory(folderId, previous, now)
        }
        writeAtomically(f, content)
    }

    private fun snapshotMemory(folderId: String, previous: String, now: Instant) {
        val history = memoryHistoryDir(folderId)
        history.createDirectories()
        val stamp = SNAPSHOT_TIME.format(now.atZone(ZoneOffset.UTC))
        var target = history.resolve("memory-$stamp.md")
        var suffix = 1
        while (target.exists()) {
            target = history.resolve("memory-$stamp-${suffix++}.md")
        }
        Files.writeString(target, previous, StandardOpenOption.CREATE_NEW)
        val entries = history.listDirectoryEntries("memory-*.md").sortedByDescending { it.name }
        entries.drop(keepMemorySnapshots).forEach { it.deleteIfExists() }
    }

    companion object {
        private val SNAPSHOT_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
    }
}
