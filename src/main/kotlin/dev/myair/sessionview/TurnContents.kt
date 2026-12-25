package dev.myair.sessionview

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.myair.claude.ClaudeSessionScanner
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.io.path.nameWithoutExtension

/** What a file held at some moment: its [text] with `\n` as the only line break, or null when there was no such file. */
data class FileContent(val text: String?)

/**
 * A changed file before the turn and after claude's last change of it there. Either is null when claude recorded too little
 * to know it exactly; then [parts] are the changed lines alone, if at least these were recorded. [mixed] when something else changed the file
 * between two of claude's changes, which the two contents then show as well.
 */
class FileVersions(val file: ChangedFile, val before: FileContent?, val after: FileContent?, val parts: Pair<String, String>?, val mixed: Boolean)

/**
 * The contents around turn [id] of [turns] of the files in its [Turn.changes]. They come from what claude keeps beside the
 * results of its tools in one of [transcripts], and for a large file, which it leaves out there, from its own backup under
 * [backups] (`file-history` of the profile). The files themselves are never read: a later turn may have changed them.
 * Reads whole transcripts, so never on the EDT.
 */
fun turnVersions(turns: List<Turn>, id: String, messages: List<String>, transcripts: List<Path>, backups: Path): List<FileVersions> {
    val at = turns.indexOfFirst { it.id == id }
    val turn = turns[at]
    val steps = steps(turn)
    val earlier = turns.take(at).flatMap(::steps)
    val records = Records(steps + earlier, steps.map { it.tool }.toSet(), messages)
    for (file in transcripts) records.read(file, backups)
    return checkNotNull(turn.changes) { "turn $id changed no file" }.files.map { file -> versions(file, steps.filter { it.change.key == file.key }, records, turn) }
}

/** A change with the id of the tool call that made it. */
private class Step(val tool: String, val change: FileChange)

private fun steps(turn: Turn) = turn.items.filterIsInstance<ToolItem>().flatMap { tool -> tool.changes.map { Step(tool.id, it) } }

/** What the transcripts hold about the changes in [steps]; [wanted] are the ids of the tool calls whose details are kept. */
private class Records(steps: List<Step>, private val wanted: Set<String>, private val messages: List<String>) {
    private val changed = steps.groupBy({ it.tool }, { it.change.key })
    val details = HashMap<String, JsonObject>()

    /** What the files of [wanted] held right before the first change of the turn, by key. */
    val backups = HashMap<String, FileContent>()

    fun read(file: Path, backupRoot: Path) {
        /** The backup that still holds what the file does at this place of the transcript. */
        val current = HashMap<String, String?>()
        val done = HashSet<String>()
        fun saved(backup: JsonObject, path: String) {
            val key = backupKey(backup, path) ?: return
            if (key !in done) current[key] = backup.string("backupFileName")
        }
        ClaudeSessionScanner.forEachCompleteLine(file, 0) { text ->
            if (DETAILS !in text && BACKUPS.none { it in text }) return@forEachCompleteLine
            val line = try {
                JsonParser.parseString(text) as? JsonObject
            } catch (_: RuntimeException) {
                // SessionThread has reported the damaged line.
                null
            } ?: return@forEachCompleteLine
            when (line.string("type")) {
                // One taken again for a later message of the user may be older than a change of this turn.
                "file-history-snapshot" -> line.obj("snapshot")?.takeIf { it.string("messageId") in messages }?.obj("trackedFileBackups")?.let { files ->
                    for ((path, backup) in files.entrySet()) saved(backup.asJsonObject, path)
                }
                "file-history-delta" -> line.obj("backup")?.let { saved(it, line.required("trackingPath")) }
                "user" -> for (block in line.obj("message")?.objects("content").orEmpty()) {
                    val tool = block.string("tool_use_id") ?: continue
                    val keys = changed[tool] ?: continue
                    if (tool in wanted) line.obj("toolUseResult")?.let { details.putIfAbsent(tool, it) }
                    for (key in keys) {
                        if (tool in wanted && done.add(key) && key in current) {
                            backupText(backupRoot.resolve(file.nameWithoutExtension), current.getValue(key))?.let { backups.putIfAbsent(key, it) }
                        }
                        current -= key
                    }
                }
            }
        }
    }

    private companion object {
        const val DETAILS = "\"toolUseResult\""
        val BACKUPS = listOf("\"trackedFileBackups\"", "\"file-history-delta\"")
    }
}

/** The key of the file a backup is of; [path] may be relative to a directory the line does not name, so its own directory counts. */
private fun backupKey(backup: JsonObject, path: String): String? = backup.string("realParentDir")?.let { fileKey(it.trimEnd('/', '\\') + "/" + path.substringAfterLast('/').substringAfterLast('\\')) }

/** Null when the backup is gone or no text; a [name] of null says that there was no file. */
private fun backupText(dir: Path, name: String?): FileContent? {
    if (name == null) return FileContent(null)
    check(BACKUP_NAME.matches(name)) { "not a backup of claude's: $name" }
    return try {
        FileContent(Files.readString(dir.resolve(name)).replace("\r\n", "\n"))
    } catch (_: NoSuchFileException) {
        null
    } catch (_: CharacterCodingException) {
        null
    }
}

private val BACKUP_NAME = Regex("[0-9a-f]+@v\\d+")

private fun versions(file: ChangedFile, steps: List<Step>, records: Records, turn: Turn): FileVersions {
    val changes = steps.map { it.change }
    val details = steps.map { records.details[it.tool] }
    val before = changes.indices.map { recordedBefore(changes[it], details[it]) }.toMutableList()
    val after = changes.indices.map { recordedAfter(changes[it], details[it]) }.toMutableList()
    if (before[0] == null) before[0] = records.backups[file.key]
    for (i in changes.indices) {
        if (before[i] == null && i > 0) before[i] = after[i - 1]
        if (after[i] == null) after[i] = before[i]?.let { forward(changes[i], details[i], it) }
    }
    for (i in changes.indices.reversed()) {
        // Something claude did not record may have changed the file elsewhere meanwhile.
        if (after[i] == null && i < changes.lastIndex && quiet(turn, steps[i].tool, steps[i + 1].tool)) after[i] = before[i + 1]
        if (before[i] == null) before[i] = after[i]?.let { backward(changes[i], details[i], it) }
    }
    val mixed = (1..changes.lastIndex).any { i -> before[i] != null && after[i - 1] != null && before[i] != after[i - 1] }
    val whole = before.first() != null && after.last() != null
    return FileVersions(file, before.first(), after.last(), if (whole) null else parts(changes), mixed)
}

private fun recordedBefore(change: FileChange, details: JsonObject?): FileContent? =
    if (change.kind == FileChange.Kind.CREATE) FileContent(null) else (details?.string("originalFile") ?: details?.string("original_file"))?.let(::contentOf)

private fun recordedAfter(change: FileChange, details: JsonObject?): FileContent? = when {
    change.kind == FileChange.Kind.DELETE -> FileContent(null)
    change.content != null -> contentOf(change.content)
    // A write of the whole file; an edit has no content.
    else -> (details?.string("content") ?: details?.string("updated_file"))?.let(::contentOf)
}

private fun contentOf(text: String) = FileContent(text.replace("\r\n", "\n"))

private fun forward(change: FileChange, details: JsonObject?, before: FileContent): FileContent? {
    if (change.hunks == null) return null
    val lines = linesOf(before.text.orEmpty())
    val old = details?.string("oldString")
    val new = details?.string("newString")
    if (old == null || new == null) return patched(change.hunks, lines, back = false)?.let { FileContent(it.joinToString("")) }
    if (old.isEmpty()) return null
    // The patch has spaces for tabs, so it only checks what the edit's own strings give. claude takes the line break along with lines it removes.
    val expected = patched(change.hunks.map(::untabbed), lines.map(::untabbed), back = false) ?: return null
    fun replaced(old: String) = before.text!!.let { if (details.flag("replaceAll")) it.replace(old, new) else it.replaceFirst(old, new) }
    return listOf(replaced(old), replaced(old + "\n")).firstOrNull { linesOf(it).map(::untabbed) == expected }?.let(::FileContent)
}

private fun backward(change: FileChange, details: JsonObject?, after: FileContent): FileContent? {
    if (change.hunks == null) return null
    // A line beginning with spaces may have had tabs, unless the patch is git's own.
    val unsure = details?.obj("bashEditDiff") == null && change.hunks.any { hunk -> hunk.lines.any { it.startsWith("-  ") } }
    return if (unsure) null else patched(change.hunks, linesOf(after.text.orEmpty()), back = true)?.let { FileContent(it.joinToString("")) }
}

private fun untabbed(hunk: FileHunk) = hunk.copy(lines = hunk.lines.map { it.take(1) + untabbed(it.substring(1)) })

/** [lines] with [hunks] applied, or taken [back]; null when they do not hold what the hunks say. */
private fun patched(hunks: List<FileHunk>, lines: List<String>, back: Boolean): List<String>? {
    val gone = if (back) '+' else '-'
    val out = lines.toMutableList()
    for (hunk in hunks) {
        val from = hunk.start(old = back)
        val old = hunk.lines.filter { it[0] == ' ' || it[0] == gone }.map { it.substring(1) }
        if (from + old.size > out.size || out.subList(from, from + old.size) != old) return null
        val place = out.subList(from, from + old.size)
        place.clear()
        place.addAll(hunk.lines.filter { it[0] != gone }.map { it.substring(1) })
    }
    return out
}

/** Whether nothing ran between two tool calls of [turn] that may have changed files without claude recording it. */
private fun quiet(turn: Turn, first: String, second: String): Boolean {
    val from = turn.items.indexOfFirst { it.id == first }
    val to = turn.items.indexOfFirst { it.id == second }
    return turn.items.subList(minOf(from + 1, to), to).none { it is ToolItem && it.unrecorded }
}

/** The changed lines alone: of the whole turn, or, when its changes do not fit on each other, of one change after the other. */
private fun parts(changes: List<FileChange>): Pair<String, String>? {
    netChange(changes)?.let { return it.before to it.after }
    val each = changes.mapNotNull { netChange(listOf(it)) }
    return if (each.isEmpty()) null else each.joinToString("...\n") { it.before } to each.joinToString("...\n") { it.after }
}
