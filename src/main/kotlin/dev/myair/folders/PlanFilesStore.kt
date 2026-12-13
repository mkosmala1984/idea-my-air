package dev.myair.folders

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import dev.myair.store.writeAtomically
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.time.Clock
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * Per-plan storage under `~/.my-air/plans/<folderId>.json` with per-plan undo snapshots under
 * `~/.my-air/plans/history/<folderId>-<yyyyMMdd-HHmmss-SSS>-<source>.json`.
 */
class PlanFilesStore(
    val dir: Path,
    val historyDir: Path = dir.resolve("history"),
    private val keep: Int = 20,
    private val clock: Clock = Clock.systemDefaultZone(),
) {
    fun file(folderId: String): Path = dir.resolve("$folderId.json")

    fun read(folderId: String): Plan {
        val path = file(folderId)
        require(path.exists()) { "missing plan file $path for folder $folderId" }
        return parsePlan(path.readText())
    }

    fun write(folderId: String, plan: Plan, source: ChangeSource) {
        dir.createDirectories()
        val path = file(folderId)
        if (path.exists()) snapshot(folderId, path.readText(), source)
        writeAtomically(path, serializePlan(plan))
    }

    fun delete(folderId: String, source: ChangeSource) {
        val path = file(folderId)
        if (path.exists()) {
            snapshot(folderId, path.readText(), source)
            path.deleteIfExists()
        }
    }

    private fun snapshot(folderId: String, text: String, source: ChangeSource) {
        historyDir.createDirectories()
        val stamp = LocalDateTime.now(clock).format(STAMP)
        var target = historyDir.resolve("$folderId-$stamp-${source.label}.json")
        var n = 1
        while (target.exists()) target = historyDir.resolve("$folderId-$stamp-${n++}-${source.label}.json")
        Files.writeString(target, text, CREATE_NEW, WRITE)
        listHistory(folderId).drop(keep).forEach { historyDir.resolve(it.name).deleteExisting() }
    }

    /** Snapshots of [folderId]'s plan, newest first. */
    fun listHistory(folderId: String): List<Snapshot> {
        if (!Files.isDirectory(historyDir)) return emptyList()
        val prefix = "$folderId-"
        return historyDir.listDirectoryEntries("$folderId-*.json").map { path ->
            val rest = path.name.removePrefix(prefix)
            val match = checkNotNull(TAIL.matchEntire(rest)) { "unexpected plan snapshot: $path" }
            Snapshot(path.name, LocalDateTime.parse(match.groupValues[1], STAMP), ChangeSource.valueOf(match.groupValues[3].uppercase()))
        }.sortedByDescending { it.name }
    }

    /** Reads a listed snapshot of [folderId]; any other name is refused so no path outside history is read. */
    fun readHistory(folderId: String, name: String): Plan {
        require(listHistory(folderId).any { it.name == name }) { "no snapshot named '$name' for plan '$folderId'" }
        return parsePlan(historyDir.resolve(name).readText())
    }

    companion object {
        private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
        private val TAIL = Regex("(\\d{8}-\\d{6}-\\d{3})(?:-(\\d+))?-(${ChangeSource.entries.joinToString("|") { it.label }})\\.json")
        private val GSON = GsonBuilder().setPrettyPrinting()
            .registerTypeAdapter(Plan::class.java, PlanSerializer)
            .registerTypeAdapter(PlanTask::class.java, PlanTaskSerializer)
            .registerTypeAdapter(Decision::class.java, DecisionSerializer)
            .registerTypeAdapter(PlanQuestion::class.java, PlanQuestionSerializer)
            .create()

        fun serializePlan(plan: Plan): String = GSON.toJson(plan, Plan::class.java)

        fun parsePlan(text: String): Plan = SessionFolders.plan(JsonParser.parseString(text).asJsonObject, SessionFolders.VERSION)
    }
}
