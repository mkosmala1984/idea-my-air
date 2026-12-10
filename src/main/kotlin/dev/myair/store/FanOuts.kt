package dev.myair.store

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText

/** How a fan-out group was launched. */
enum class FanOutKind {
    VARIANTS,
    PLAN_READY;

    val label: String get() = name.lowercase()

    companion object {
        fun of(label: String): FanOutKind = requireNotNull(entries.firstOrNull { it.label == label }) {
            "unknown fan-out kind '$label', expected one of ${entries.map { it.label }}"
        }
    }
}

/** One parallel session/worktree created as part of a [FanOutRun]. */
data class FanOutEntry(
    val sessionId: String,
    val label: String,
    val model: String? = null,
    val effort: String? = null,
    val worktreePath: Path,
    val branch: String,
    val taskId: String? = null,
) {
    init {
        require(sessionId.isNotBlank()) { "fan-out entry sessionId is blank" }
        require(label.isNotBlank()) { "fan-out entry label is blank" }
        require(branch.isNotBlank()) { "fan-out entry branch is blank" }
        require(model?.isBlank() != true) { "fan-out entry model is blank" }
        require(effort == null || effort in EFFORTS) { "fan-out entry effort '$effort' not in $EFFORTS" }
        require(taskId?.isBlank() != true) { "fan-out entry taskId is blank" }
    }
}

/** A batch of parallel sessions started from the same [base] / [baseCommit] in separate worktrees. */
data class FanOutRun(
    val id: String,
    val kind: FanOutKind,
    val created: Instant,
    val title: String,
    val mainRoot: Path,
    val base: String,
    val baseCommit: String,
    val prompt: String? = null,
    val folderId: String? = null,
    val winnerSessionId: String? = null,
    val entries: List<FanOutEntry>,
) {
    init {
        require(id.isNotBlank()) { "fan-out id is blank" }
        require(title.isNotBlank()) { "fan-out title is blank" }
        require(base.isNotBlank()) { "fan-out base is blank" }
        require(baseCommit.isNotBlank()) { "fan-out baseCommit is blank" }
        require(entries.size >= 2) { "fan-out $id requires at least 2 entries, got ${entries.size}" }
        require(entries.map { it.sessionId }.toSet().size == entries.size) { "fan-out $id repeats a sessionId" }
        require(winnerSessionId == null || entries.any { it.sessionId == winnerSessionId }) {
            "fan-out $id winner $winnerSessionId is not among its entries"
        }
    }
}

private const val FANOUTS_VERSION = 1
private val ROOT_KEYS = setOf("version", "runs")
private val RUN_KEYS = setOf("id", "kind", "created", "title", "mainRoot", "base", "baseCommit", "prompt", "folderId", "winnerSessionId", "entries")
private val ENTRY_KEYS = setOf("sessionId", "label", "model", "effort", "worktreePath", "branch", "taskId")

/** Serializes [runs] to JSON (format version 1). */
fun fanOutsJson(runs: List<FanOutRun>): String {
    require(runs.map { it.id }.toSet().size == runs.size) { "duplicate fan-out run ids" }
    val root = JsonObject()
    root.addProperty("version", FANOUTS_VERSION)
    val array = JsonArray()
    for (run in runs) {
        val obj = JsonObject()
        obj.addProperty("id", run.id)
        obj.addProperty("kind", run.kind.label)
        obj.addProperty("created", run.created.toString())
        obj.addProperty("title", run.title)
        obj.addProperty("mainRoot", run.mainRoot.toString())
        obj.addProperty("base", run.base)
        obj.addProperty("baseCommit", run.baseCommit)
        run.prompt?.let { obj.addProperty("prompt", it) }
        run.folderId?.let { obj.addProperty("folderId", it) }
        run.winnerSessionId?.let { obj.addProperty("winnerSessionId", it) }
        val entriesArr = JsonArray()
        for (e in run.entries) {
            val eo = JsonObject()
            eo.addProperty("sessionId", e.sessionId)
            eo.addProperty("label", e.label)
            e.model?.let { eo.addProperty("model", it) }
            e.effort?.let { eo.addProperty("effort", it) }
            eo.addProperty("worktreePath", e.worktreePath.toString())
            eo.addProperty("branch", e.branch)
            e.taskId?.let { eo.addProperty("taskId", it) }
            entriesArr.add(eo)
        }
        obj.add("entries", entriesArr)
        array.add(obj)
    }
    root.add("runs", array)
    return GsonBuilder().setPrettyPrinting().create().toJson(root)
}

/** Parses `fanouts.json`, throwing on unknown versions, keys, or invalid types. */
fun parseFanOuts(text: String): List<FanOutRun> {
    val root = JsonParser.parseString(text).asJsonObject
    check(root.keySet() == ROOT_KEYS) { "unexpected keys in fanouts: ${root.keySet()}" }
    val version = root["version"].asInt
    check(version == FANOUTS_VERSION) { "unsupported fanouts version $version" }
    val runs = root["runs"].asJsonArray.map { el ->
        val obj = el.asJsonObject
        check(RUN_KEYS.containsAll(obj.keySet())) { "unexpected keys in fan-out run: ${obj.keySet() - RUN_KEYS}" }
        val entries = obj.req("entries").asJsonArray.map { eEl ->
            val eo = eEl.asJsonObject
            check(ENTRY_KEYS.containsAll(eo.keySet())) { "unexpected keys in fan-out entry: ${eo.keySet() - ENTRY_KEYS}" }
            FanOutEntry(
                sessionId = eo.reqString("sessionId"),
                label = eo.reqString("label"),
                model = eo.optString("model"),
                effort = eo.optString("effort"),
                worktreePath = Path.of(eo.reqString("worktreePath")),
                branch = eo.reqString("branch"),
                taskId = eo.optString("taskId"),
            )
        }
        FanOutRun(
            id = obj.reqString("id"),
            kind = FanOutKind.of(obj.reqString("kind")),
            created = Instant.parse(obj.reqString("created")),
            title = obj.reqString("title"),
            mainRoot = Path.of(obj.reqString("mainRoot")),
            base = obj.reqString("base"),
            baseCommit = obj.reqString("baseCommit"),
            prompt = obj.optString("prompt"),
            folderId = obj.optString("folderId"),
            winnerSessionId = obj.optString("winnerSessionId"),
            entries = entries,
        )
    }
    require(runs.map { it.id }.toSet().size == runs.size) { "duplicate fan-out run ids" }
    return runs
}

private fun JsonObject.req(key: String): JsonElement = checkNotNull(get(key)) { "missing '$key' in fanouts" }

private fun JsonObject.reqString(key: String): String = req(key).let {
    check(it.isJsonPrimitive && it.asJsonPrimitive.isString) { "'$key' is not a string: $it" }
    it.asString
}

private fun JsonObject.optString(key: String): String? = get(key)?.takeUnless { it.isJsonNull }?.let {
    check(it.isJsonPrimitive && it.asJsonPrimitive.isString) { "'$key' is not a string: $it" }
    it.asString
}

/** `~/.my-air/fanouts.json`, shared by every IDE; all writes go through [writeAtomically]. */
class FanOutStore(val file: Path) {
    @Synchronized
    fun read(): List<FanOutRun> {
        if (!file.exists()) return emptyList()
        return parseFanOuts(file.readText())
    }

    @Synchronized
    fun update(op: (List<FanOutRun>) -> List<FanOutRun>): List<FanOutRun> {
        val before = read()
        val after = op(before)
        if (after != before) {
            file.parent?.createDirectories()
            writeAtomically(file, fanOutsJson(after))
        }
        return after
    }

    fun add(run: FanOutRun): List<FanOutRun> = update { listOf(run) + it.filterNot { existing -> existing.id == run.id } }

    fun findBySession(sessionId: String): FanOutRun? = read().firstOrNull { r -> r.entries.any { it.sessionId == sessionId } }

    companion object {
        val INSTANCE = FanOutStore(Homes.myAir.resolve("fanouts.json"))
    }
}
