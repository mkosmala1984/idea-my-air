package dev.myair.store

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Who starts the threads of a project: its coordinator itself ([AUTO]), or the coordinator only proposes them and the user starts each ([PROPOSE]). */
enum class ThreadStartMode(val label: String) {
    AUTO("auto"),
    PROPOSE("propose"),
    ;

    companion object {
        fun of(label: String): ThreadStartMode = requireNotNull(entries.firstOrNull { it.label == label }) { "unknown start '$label', expected one of ${entries.map { it.label }}" }
    }
}

/** The `--permission-mode` values of `claude`. */
val PERMISSION_MODES = listOf("acceptEdits", "auto", "bypassPermissions", "manual", "dontAsk", "plan")

/**
 * The settings of a Claude project (`~/.my-air/projects/<folderId>/project.json`): a plan folder whose manager, its
 * coordinator, runs plan tasks as threads. At most [maxThreads] of them work at once, each on a branch off [base] (null: the
 * repository's default branch) with [model], [effort], [permissionMode], [addDirs] and [disabledMcpServers]. While [paused],
 * no thread starts and no report wakes the coordinator.
 */
data class ClaudeProject(
    val start: ThreadStartMode = ThreadStartMode.AUTO,
    val maxThreads: Int = 3,
    val base: String? = null,
    val model: String? = null,
    val effort: String? = null,
    val permissionMode: String = "auto",
    val addDirs: List<String> = emptyList(),
    val disabledMcpServers: List<String> = emptyList(),
    val paused: Boolean = false,
) {
    init {
        require(maxThreads in 1..MAX_THREADS) { "maxThreads must be in 1..$MAX_THREADS, was $maxThreads" }
        require(base?.isBlank() != true) { "blank base" }
        require(model?.isBlank() != true) { "blank model" }
        require(effort == null || effort in EFFORTS) { "unknown effort '$effort', expected one of $EFFORTS" }
        require(permissionMode in PERMISSION_MODES) { "unknown permissionMode '$permissionMode', expected one of $PERMISSION_MODES" }
        require(addDirs.none { it.isBlank() }) { "blank entry in addDirs" }
        require(disabledMcpServers.none { it.isBlank() }) { "blank entry in disabledMcpServers" }
    }

    companion object {
        const val MAX_THREADS = 10
    }
}

/**
 * The thread of plan task [task]: the background job [job] running session [session] (each null until known), named [name],
 * for the project directory [dir], in its own [worktree] on [branch] off [base] or, outside git, in [dir] itself. [started]
 * is its last start or wake, [stopped] whether the user or the coordinator stopped it since, [error] why that start failed.
 */
data class ThreadRecord(
    val task: String,
    val name: String,
    val dir: Path,
    val started: Instant,
    val worktree: Path? = null,
    val branch: String? = null,
    val base: String? = null,
    val profile: String = DEFAULT_PROFILE,
    val job: String? = null,
    val session: String? = null,
    val stopped: Boolean = false,
    val error: String? = null,
) {
    init {
        require(TASK_ID.matches(task)) { "bad task id '$task' of a thread" }
        require(name.isNotBlank() && name.lines().size == 1) { "bad name '$name' of thread $task" }
        require((worktree == null) == (branch == null) && (branch == null) == (base == null)) { "thread $task has worktree $worktree, branch $branch and base $base" }
        require(error?.isBlank() != true) { "blank error of thread $task" }
    }

    /** Where the thread works. */
    val cwd: Path get() = worktree ?: dir
}

private val TASK_ID = Regex("T[1-9]\\d*")

enum class ReportKind(val label: String) { FINISHED("finished"), FAILED("failed") }

/** What the thread of [task] left for the coordinator [at] the end of a turn: its last message, or for [ReportKind.FAILED] what stopped it. */
data class ThreadReport(val task: String, val kind: ReportKind, val text: String, val at: Instant)

/** One note of a project's memory. [name] is its file name, [description] its line in the index. */
data class ProjectNote(val name: String, val description: String, val body: String) {
    init {
        // Its file would be the index on a file system that ignores case.
        require(NAME.matches(name) && name != "memory") { "bad note name '$name': 1 to 60 of a-z, 0-9 and -, not 'memory'" }
        require(description.isNotBlank() && description.lines().size == 1 && description.length <= MAX_DESCRIPTION) {
            "the description of note '$name' must be one line of at most $MAX_DESCRIPTION characters"
        }
        require(body.isNotBlank()) { "note '$name' is blank" }
    }

    companion object {
        const val MAX_DESCRIPTION = 150
        private val NAME = Regex("[a-z0-9-]{1,60}")
    }
}

/** The notes of a project, sorted by name, and by file name why each one that cannot be read cannot: the user edits them by hand. */
data class ProjectMemory(val notes: List<ProjectNote>, val problems: Map<String, String> = emptyMap())

/**
 * A project as its files say: [reports] holds each thread's newest report since its last start or wake, [waiting] how many
 * reports the coordinator has not been given yet.
 */
data class ProjectSnapshot(
    val project: ClaudeProject, val threads: List<ThreadRecord>, val reports: Map<String, ThreadReport>, val waiting: Int,
    val memory: ProjectMemory = ProjectMemory(emptyList()),
)

/** The format of `project.json`; a file of another one throws. */
const val PROJECT_FORMAT = 1

private val GSON = GsonBuilder().setPrettyPrinting().serializeNulls().disableHtmlEscaping().create()

private fun strings(values: List<String>) = JsonArray().also { a -> values.forEach(a::add) }

fun ClaudeProject.toJson(): String = GSON.toJson(
    JsonObject().apply {
        addProperty("format", PROJECT_FORMAT)
        addProperty("start", start.label)
        addProperty("maxThreads", maxThreads)
        addProperty("base", base)
        addProperty("model", model)
        addProperty("effort", effort)
        addProperty("permissionMode", permissionMode)
        add("addDirs", strings(addDirs))
        add("disabledMcpServers", strings(disabledMcpServers))
        addProperty("paused", paused)
    },
)

/** Parses `project.json`: a missing or unknown key, a wrong type or value or another [PROJECT_FORMAT] throws naming [source]. */
fun parseProject(text: String, source: Path): ClaudeProject {
    val root = Keys(
        JsonParser.parseString(text), "project", source,
        setOf("format", "start", "maxThreads", "base", "model", "effort", "permissionMode", "addDirs", "disabledMcpServers", "paused"),
    )
    val format = root.int("format")
    check(format == PROJECT_FORMAT) { "$source: format is $format, not $PROJECT_FORMAT" }
    return valid(source) {
        ClaudeProject(
            ThreadStartMode.of(root.string("start")), root.int("maxThreads"), root.stringOrNull("base"), root.stringOrNull("model"), root.stringOrNull("effort"),
            root.string("permissionMode"), root.strings("addDirs"), root.strings("disabledMcpServers"), root.boolean("paused"),
        )
    }
}

fun ThreadRecord.toJson(): String = GSON.toJson(
    JsonObject().apply {
        addProperty("task", task)
        addProperty("name", name)
        addProperty("dir", dir.toString())
        addProperty("worktree", worktree?.toString())
        addProperty("branch", branch)
        addProperty("base", base)
        addProperty("profile", profile)
        addProperty("job", job)
        addProperty("session", session)
        addProperty("started", started.toString())
        addProperty("stopped", stopped)
        addProperty("error", error)
    },
)

fun parseThread(text: String, source: Path): ThreadRecord {
    val o = Keys(
        JsonParser.parseString(text), "thread", source,
        setOf("task", "name", "dir", "worktree", "branch", "base", "profile", "job", "session", "started", "stopped", "error"),
    )
    return valid(source) {
        ThreadRecord(
            o.string("task"), o.string("name"), Path.of(o.string("dir")), instant(o.string("started"), source), o.stringOrNull("worktree")?.let(Path::of),
            o.stringOrNull("branch"), o.stringOrNull("base"), o.string("profile"), o.stringOrNull("job"), o.stringOrNull("session"), o.boolean("stopped"), o.stringOrNull("error"),
        )
    }
}

fun ThreadReport.toJson(): String = GSON.toJson(
    JsonObject().apply {
        addProperty("task", task)
        addProperty("kind", kind.label)
        addProperty("text", text)
        addProperty("at", at.toString())
    },
)

fun parseReport(text: String, source: Path): ThreadReport {
    val o = Keys(JsonParser.parseString(text), "report", source, setOf("task", "kind", "text", "at"))
    val kind = o.string("kind")
    return ThreadReport(
        o.string("task"), checkNotNull(ReportKind.entries.firstOrNull { it.label == kind }) { "$source: unknown report kind '$kind'" }, o.string("text"), instant(o.string("at"), source),
    )
}

/** A note as its file holds it: frontmatter, then the body. */
fun ProjectNote.toMarkdown(): String = "---\nname: $name\ndescription: $description\n---\n\n${body.trim()}\n"

fun parseNote(text: String, source: Path): ProjectNote {
    val match = checkNotNull(NOTE.matchEntire(text.replace("\r\n", "\n"))) { "$source: not a note with name and description in its frontmatter" }
    val (name, description, body) = match.destructured
    check(name == source.nameWithoutExtension) { "$source: names itself '$name'" }
    return valid(source) { ProjectNote(name, description, body.trim()) }
}

private val NOTE = Regex("---\nname: (.*)\ndescription: (.*)\n---\n([\\s\\S]*)")

/** The index of [notes], one line each, sorted by name. */
fun memoryIndex(notes: List<ProjectNote>): String = notes.sortedBy { it.name }.joinToString("") { "- [${it.name}](${it.name}.md): ${it.description}\n" }

private fun instant(text: String, source: Path): Instant = try {
    Instant.parse(text)
} catch (e: DateTimeParseException) {
    throw IllegalStateException("$source: not an instant: $text", e)
}

private fun <T> valid(source: Path, build: () -> T): T = try {
    build()
} catch (e: IllegalArgumentException) {
    throw IllegalStateException("$source: ${e.message}", e)
}

/**
 * The files of every Claude project, `<root>/<folderId>/`, joined to its plan by the folder's id:
 *
 * - `project.json`: [ClaudeProject].
 * - `memory/<name>.md`: a [ProjectNote]; `memory/MEMORY.md`: their index, always written from them.
 * - `threads/<task>/`: `thread.json` ([ThreadRecord]), and the `prompt.md` and `settings.json` its claude was started with,
 *   which stay while the thread does: claude reads them again by the same path when it resumes.
 * - `inbox/<epoch ms>-<task>.json`: a [ThreadReport] the coordinator was not given yet. The project's hooks write it and move
 *   it to `inbox/delivering/`, then `inbox/delivered/` ([dev.myair.projects.waiterScript]).
 *
 * Changes of one project go through [locked], as every IDE may make them.
 */
class ProjectFiles(val root: Path) {
    fun dir(folderId: String): Path = root.resolve(folderId)
    fun file(folderId: String): Path = dir(folderId).resolve("project.json")
    fun memoryDir(folderId: String): Path = dir(folderId).resolve("memory")
    fun inbox(folderId: String): Path = dir(folderId).resolve("inbox")
    fun threadDir(folderId: String, task: String): Path = dir(folderId).resolve("threads").resolve(task)
    private fun threadFile(folderId: String, task: String) = threadDir(folderId, task).resolve("thread.json")

    fun exists(folderId: String): Boolean = file(folderId).exists()

    fun <T> locked(folderId: String, block: () -> T): T = withFileLock(file(folderId), block = block)

    fun read(folderId: String): ClaudeProject = file(folderId).let { parseProject(it.readText(), it) }

    fun write(folderId: String, project: ClaudeProject) {
        dir(folderId).createDirectories()
        writeAtomically(file(folderId), project.toJson())
    }

    /** Every project on disk by folder id; one with a file that cannot be read is a failure and stops no other. */
    fun readAll(): Map<String, Result<ProjectSnapshot>> {
        if (!root.exists()) return emptyMap()
        return root.listDirectoryEntries().filter { it.isDirectory() && exists(it.name) }.associate { it.name to runCatching { snapshot(it.name) } }
    }

    fun snapshot(folderId: String): ProjectSnapshot {
        val threads = threads(folderId)
        val reports = reportFiles(folderId)
        val newest = threads.mapNotNull { thread ->
            reports.filter { it.task == thread.task && it.at >= thread.started.toEpochMilli() }.maxByOrNull { it.at }?.let { thread.task to it }
        }
        return ProjectSnapshot(
            read(folderId), threads, newest.associate { (task, stored) -> task to readReport(folderId, stored) },
            reports.count { it.place == "" }, memory(folderId),
        )
    }

    fun threads(folderId: String): List<ThreadRecord> = dir(folderId).resolve("threads").let { dir ->
        if (!dir.exists()) emptyList()
        else dir.listDirectoryEntries().mapNotNull { thread(folderId, it.name) }.sortedBy { it.task.drop(1).toInt() }
    }

    /** The thread of [task], null when it has none. */
    fun thread(folderId: String, task: String): ThreadRecord? = threadFile(folderId, task).let { file ->
        if (!file.exists()) return null
        parseThread(file.readText(), file).also { check(it.task == task) { "$file: holds the thread of ${it.task}" } }
    }

    fun writeThread(folderId: String, thread: ThreadRecord) {
        threadDir(folderId, thread.task).createDirectories()
        writeAtomically(threadFile(folderId, thread.task), thread.toJson())
    }

    /** Applies [change] to the thread of [task] as it is on disk now; returns it as stored. */
    fun updateThread(folderId: String, task: String, change: (ThreadRecord) -> ThreadRecord): ThreadRecord = locked(folderId) {
        change(checkNotNull(thread(folderId, task)) { "task $task has no thread" }).also { writeThread(folderId, it) }
    }

    fun memory(folderId: String): ProjectMemory {
        val dir = memoryDir(folderId)
        if (!dir.exists()) return ProjectMemory(emptyList())
        val read = dir.listDirectoryEntries("*.md").filterNot { it.name.equals(INDEX, ignoreCase = true) }.sortedBy { it.name }
            .associate { it.name to runCatching { parseNote(it.readText(), it) } }
        return ProjectMemory(
            read.values.mapNotNull { it.getOrNull() },
            read.mapNotNull { (name, note) -> note.exceptionOrNull()?.let { name to (it.message ?: it.toString()) } }.toMap(),
        )
    }

    /** Sorted by name; a note that cannot be read throws. */
    fun notes(folderId: String): List<ProjectNote> = memory(folderId).let { memory ->
        check(memory.problems.isEmpty()) { memory.problems.values.joinToString("; ") }
        memory.notes
    }

    /** Writes the index again when it no longer says what the notes do: the user may edit a note by hand. */
    fun indexNotes(folderId: String) {
        if (!memoryDir(folderId).exists()) return
        locked(folderId) {
            val index = memoryDir(folderId).resolve(INDEX)
            val now = memoryIndex(memory(folderId).notes)
            if (!index.exists() || index.readText() != now) writeAtomically(index, now)
        }
    }

    /** Writes [note], replacing one of its name, and the index. */
    fun remember(folderId: String, note: ProjectNote) = locked(folderId) {
        memoryDir(folderId).createDirectories()
        writeAtomically(memoryDir(folderId).resolve("${note.name}.md"), note.toMarkdown())
        writeIndex(folderId)
    }

    /** Deletes the note [name] and writes the index; there must be one. */
    fun forget(folderId: String, name: String) = locked(folderId) {
        require(memory(folderId).notes.any { it.name == name }) { "no note '$name'" }
        memoryDir(folderId).resolve("$name.md").deleteExisting()
        writeIndex(folderId)
    }

    private fun writeIndex(folderId: String) = writeAtomically(memoryDir(folderId).resolve(INDEX), memoryIndex(memory(folderId).notes))

    /**
     * Puts [report] into the inbox as of [at] (epoch ms); false when there is one of that thread and time already, as when
     * another IDE noticed the same.
     */
    fun addReport(folderId: String, report: ThreadReport, at: Long): Boolean {
        val name = "$at-${report.task}.json"
        if (PLACES.any { inbox(folderId).resolve(it).resolve(name).exists() }) return false
        val target = inbox(folderId).createDirectories().resolve(name)
        val temp = target.resolveSibling("$name.${UUID.randomUUID()}.tmp")
        temp.writeText(report.toJson())
        return try {
            Files.move(temp, target)
            true
        } catch (_: FileAlreadyExistsException) {
            false
        } finally {
            temp.deleteIfExists()
        }
    }

    /** A report's file, by its name: [place] is the directory under `inbox/` it lies in, blank for `inbox/` itself. */
    private class StoredReport(val at: Long, val task: String, val place: String, val name: String)

    private fun reportFiles(folderId: String): List<StoredReport> = PLACES.flatMap { place ->
        val dir = inbox(folderId).resolve(place)
        if (!dir.exists()) emptyList() else dir.listDirectoryEntries("*.json").map { file ->
            val match = checkNotNull(REPORT_FILE.matchEntire(file.name)) { "$file: not a report's name" }
            StoredReport(match.groupValues[1].toLong(), match.groupValues[2], place, file.name)
        }
    }

    /** The report [stored]; a hook may move it on at any moment, so it is looked for in every place after the one it was listed in. */
    private fun readReport(folderId: String, stored: StoredReport): ThreadReport {
        for (place in listOf(stored.place) + PLACES) {
            val file = inbox(folderId).resolve(place).resolve(stored.name)
            val text = try { file.readText() } catch (_: NoSuchFileException) { continue }
            return parseReport(text, file)
        }
        error("report ${stored.name} is gone from ${inbox(folderId)}")
    }

    companion object {
        const val INDEX = "MEMORY.md"
        private val PLACES = listOf("", "delivering", "delivered")
        private val REPORT_FILE = Regex("(\\d+)-(T[1-9]\\d*)\\.json")
    }
}
