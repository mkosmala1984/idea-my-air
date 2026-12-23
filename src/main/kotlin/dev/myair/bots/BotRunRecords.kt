package dev.myair.bots

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.myair.claude.SessionStatus
import dev.myair.schedule.START_DEADLINE
import dev.myair.schedule.Verdict
import dev.myair.schedule.blocksNext
import dev.myair.store.writeAtomically
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.toKotlinDuration

enum class BotRunState { STARTING, STARTED, RAN, FAILED, SKIPPED, GATE_SKIPPED }

private val KEPT: Duration = 90.days

/**
 * One run of trigger [triggerId] of bot [botId] at [slot] (a [manual] one: Run now or MCP), claimed by the IDE of pid
 * [ide] started at [ideStart], as session [session]. [worktree] and [branch] record an isolated worktree if one was created.
 */
data class BotRunRecord(
    val botId: String,
    val triggerId: String,
    val triggerName: String,
    val slot: Instant,
    val manual: Boolean,
    val ide: Long,
    val ideStart: Instant,
    val session: String,
    val state: BotRunState,
    val error: String?,
    val notified: Boolean,
    val startedAt: Instant,
    val worktree: String? = null,
    val branch: String? = null,
) {
    init {
        require((error != null) == (state == BotRunState.FAILED || state == BotRunState.SKIPPED || state == BotRunState.GATE_SKIPPED)) {
            "bot run of $botId/$triggerId at $slot is $state with error $error"
        }
    }
}

/**
 * Run records under `<botsRoot>/<botId>/runs/<triggerId>/<slot>.json`.
 * Atomic [claim] (temp file + non-replacing move) guarantees at most one open IDE executes any scheduled slot.
 */
class BotRunRecords(val botsRoot: Path, private val zone: ZoneId) {
    private fun fileOf(botId: String, triggerId: String, slot: Instant, manual: Boolean): Path {
        val name = (if (manual) MANUAL else SLOT).format(slot.atZone(zone)) + (if (manual) "-manual" else "")
        return botsRoot.resolve(botId).resolve("runs").resolve(triggerId).resolve("$name.json")
    }

    private fun fileOf(record: BotRunRecord) = fileOf(record.botId, record.triggerId, record.slot, record.manual)

    /** Atomically creates [record]'s file; false if another IDE or earlier tick already claimed this slot. */
    fun claim(record: BotRunRecord): Boolean {
        val target = fileOf(record)
        target.parent.createDirectories()
        val temp = target.resolveSibling("${target.fileName}.${UUID.randomUUID()}.tmp")
        temp.writeText(botRunJson(record))
        return try {
            Files.move(temp, target)
            true
        } catch (_: FileAlreadyExistsException) {
            false
        } finally {
            temp.deleteIfExists()
        }
    }

    fun exists(botId: String, triggerId: String, slot: Instant): Boolean = fileOf(botId, triggerId, slot, manual = false).exists()

    fun update(record: BotRunRecord) {
        val file = fileOf(record)
        check(file.exists()) { "no bot run record $file to update" }
        writeAtomically(file, botRunJson(record))
    }

    /** All runs of [triggerId] in [botId], newest started first. */
    fun ofTrigger(botId: String, triggerId: String): List<BotRunRecord> =
        readDir(botsRoot.resolve(botId).resolve("runs").resolve(triggerId))

    /** All runs of [botId] across all triggers, newest started first. */
    fun ofBot(botId: String): List<BotRunRecord> {
        val runsRoot = botsRoot.resolve(botId).resolve("runs")
        if (!runsRoot.exists()) return emptyList()
        return runsRoot.listDirectoryEntries().filter { it.isDirectory() }.flatMap(::readDir).sortedByDescending { it.startedAt }
    }

    /** All runs across every bot directory under [botsRoot], newest started first. */
    fun all(): List<BotRunRecord> {
        if (!botsRoot.exists()) return emptyList()
        return botsRoot.listDirectoryEntries().filter { it.isDirectory() }.flatMap { ofBot(it.fileName.toString()) }.sortedByDescending { it.startedAt }
    }

    /** Deletes run records older than 90 days before [now], and empty trigger run directories. */
    fun prune(now: Instant) {
        if (!botsRoot.exists()) return
        for (botDir in botsRoot.listDirectoryEntries().filter { it.isDirectory() }) {
            val runsRoot = botDir.resolve("runs")
            if (!runsRoot.exists()) continue
            for (triggerDir in runsRoot.listDirectoryEntries().filter { it.isDirectory() }) {
                readDir(triggerDir).filter { java.time.Duration.between(it.startedAt, now).toKotlinDuration() > KEPT }
                    .forEach { fileOf(it).deleteIfExists() }
                if (triggerDir.listDirectoryEntries().isEmpty()) triggerDir.deleteIfExists()
            }
        }
    }

    private val unreadable = ConcurrentHashMap<Path, String>()

    fun broken(): Map<Path, String> = unreadable.toMap()

    private fun readDir(dir: Path): List<BotRunRecord> =
        if (!dir.exists()) emptyList()
        else dir.listDirectoryEntries("*.json").mapNotNull { file ->
            runCatching { parseBotRun(file.readText()) }
                .onSuccess { unreadable.remove(file) }
                .onFailure { unreadable[file] = it.message ?: it.javaClass.name }
                .getOrNull()
        }.sortedByDescending { it.startedAt }

    companion object {
        private val SLOT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH-mm")
        private val MANUAL = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH-mm-ss")
    }
}

private val BOT_RUN_KEYS = setOf("botId", "triggerId", "triggerName", "slot", "manual", "ide", "ideStart", "session", "state", "error", "notified", "startedAt", "worktree", "branch")

private fun botRunJson(r: BotRunRecord): String = GsonBuilder().setPrettyPrinting().create().toJson(JsonObject().apply {
    addProperty("botId", r.botId)
    addProperty("triggerId", r.triggerId)
    addProperty("triggerName", r.triggerName)
    addProperty("slot", r.slot.toString())
    addProperty("manual", r.manual)
    addProperty("ide", r.ide)
    addProperty("ideStart", r.ideStart.toString())
    addProperty("session", r.session)
    addProperty("state", r.state.name)
    r.error?.let { addProperty("error", it) }
    addProperty("notified", r.notified)
    addProperty("startedAt", r.startedAt.toString())
    r.worktree?.let { addProperty("worktree", it) }
    r.branch?.let { addProperty("branch", it) }
})

private fun parseBotRun(text: String): BotRunRecord {
    val o = JsonParser.parseString(text).asJsonObject
    check(BOT_RUN_KEYS.containsAll(o.keySet())) { "unexpected keys in a bot run record: ${o.keySet() - BOT_RUN_KEYS}" }
    return BotRunRecord(
        botId = o["botId"].asString,
        triggerId = o["triggerId"].asString,
        triggerName = o["triggerName"].asString,
        slot = Instant.parse(o["slot"].asString),
        manual = o["manual"].asBoolean,
        ide = o["ide"].asLong,
        ideStart = Instant.parse(o["ideStart"].asString),
        session = o["session"].asString,
        state = BotRunState.valueOf(o["state"].asString),
        error = o["error"]?.asString,
        notified = o["notified"].asBoolean,
        startedAt = Instant.parse(o["startedAt"].asString),
        worktree = o["worktree"]?.asString,
        branch = o["branch"]?.asString,
    )
}

/**
 * Settles an active [BotRunRecord] ([BotRunState.STARTING] or [BotRunState.STARTED]) as [dev.myair.schedule.verdict] does a
 * scheduled run; null if still pending. [readAt]: when the session list that tells [hasTranscript] was read.
 */
fun botVerdict(
    record: BotRunRecord, own: Boolean, ideAlive: Boolean, hasTranscript: Boolean, processRuns: Boolean, readAt: Instant,
): Verdict? = when {
    record.state != BotRunState.STARTING && record.state != BotRunState.STARTED -> null
    record.state == BotRunState.STARTED && hasTranscript -> Verdict.Ran
    own && record.state == BotRunState.STARTING -> Verdict.Failed("the start did not finish", close = false)
    own && !processRuns && readAt > record.startedAt -> Verdict.Failed("claude ended before its first message", close = false)
    own && java.time.Duration.between(record.startedAt, readAt).toKotlinDuration() >= START_DEADLINE ->
        Verdict.Failed("no first message within 5 minutes", close = true)
    !own && !ideAlive -> Verdict.Failed("the IDE running it ended", close = false)
    else -> null
}

/** Whether a previous run in [status] blocks the next scheduled slot of the same trigger. */
fun botRunBlocksNext(status: SessionStatus?): Boolean = blocksNext(status)
