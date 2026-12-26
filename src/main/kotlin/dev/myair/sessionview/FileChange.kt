package dev.myair.sessionview

import com.google.gson.JsonObject

/**
 * One change of a file as a tool's result tells it. [content] is the whole file for [Kind.CREATE] by the Write tool;
 * else [hunks] say what changed, and are null when claude recorded only that something did.
 */
data class FileChange(val path: String, val kind: Kind, val hunks: List<FileHunk>?, val content: String? = null) {
    enum class Kind { EDIT, CREATE, DELETE }

    /** Two paths of one file have the same key: Windows takes either slash and any case. */
    val key: String get() = fileKey(path)
}

/**
 * [lines] have their sign and, but for a last line of the file without one, their line break. The line numbers count from
 * 1. claude writes the tabs a line begins with as two spaces each in the patches of its edit tools; see [untabbed].
 */
data class FileHunk(val oldStart: Int, val newStart: Int, val lines: List<String>)

internal fun fileKey(path: String): String {
    val slashed = path.replace('\\', '/')
    return if (WINDOWS_PATH.containsMatchIn(slashed)) slashed.lowercase() else slashed
}

private val WINDOWS_PATH = Regex("^([A-Za-z]:/|//)")

/** The lines of a text, each with its line break; the last one may have none. */
internal fun linesOf(text: String): List<String> {
    val lines = ArrayList<String>()
    var from = 0
    while (from < text.length) {
        val end = text.indexOf('\n', from).let { if (it < 0) text.length else it + 1 }
        lines += text.substring(from, end)
        from = end
    }
    return lines
}

/** [line] as claude's patches have it. */
internal fun untabbed(line: String): String {
    val tabs = line.indexOfFirst { it != '\t' }.let { if (it < 0) line.length else it }
    return if (tabs == 0) line else "  ".repeat(tabs) + line.substring(tabs)
}

/** What the tool [name] changed, from the details claude keeps beside its result; none for a tool that changes no files itself. */
internal fun fileChanges(name: String, input: JsonObject, details: JsonObject): List<FileChange> = when (name) {
    "Edit", "MultiEdit" -> listOf(FileChange(details.required("filePath"), FileChange.Kind.EDIT, hunksOf(details.objects("structuredPatch"))))
    "Write" -> {
        val path = details.required("filePath")
        val content = details.required("content")
        // The thread holds the input as well: one string for both.
        if (details.string("type") == "create") listOf(FileChange(path, FileChange.Kind.CREATE, null, input.string("content").takeIf { it == content } ?: content))
        // Without a patch it is not known what a write changed: claude gives up on comparing very large files.
        else listOf(FileChange(path, FileChange.Kind.EDIT, hunksOf(details.objects("structuredPatch")).ifEmpty { null }))
    }
    "NotebookEdit" -> {
        val before = details.string("original_file")
        val after = details.string("updated_file")
        if (!details.string("error").isNullOrEmpty() || before != null && before == after) emptyList()
        else listOf(FileChange(details.required("notebook_path"), FileChange.Kind.EDIT, if (before == null || after == null) null else changedLines(before, after)))
    }
    "Bash", "PowerShell" -> details.obj("bashEditDiff")?.let(::commandChanges).orEmpty()
    else -> emptyList()
}

/**
 * What claude saw change in the work tree while a command ran (`bashEditDiff`, only in a git repository and with claude's
 * `bashEditDiffEnabled`). One it could not tell from another command's is left out, and lines count only where claude
 * says that they were checked against the rules for files it may not read.
 */
private fun commandChanges(diff: JsonObject): List<FileChange> {
    if (diff.flag("shared") || diff.flag("unavailable")) return emptyList()
    fun names(field: String) = diff[field]?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString }.orEmpty()
    val files = diff.objects("files").associateBy { it.required("filePath") }
    val created = names("createdFiles").toSet() + files.filterValues { it.flag("created") }.keys
    val deleted = names("deletedFiles").toSet() + files.filterValues { it.flag("deleted") }.keys
    val checked = diff["screened"]?.let { it.isJsonPrimitive && !it.asBoolean } == true
    return (names("changedFiles") + files.keys).distinct().map { path ->
        val kind = if (path in created) FileChange.Kind.CREATE else if (path in deleted) FileChange.Kind.DELETE else FileChange.Kind.EDIT
        FileChange(path, kind, files[path]?.takeIf { checked }?.let { hunksOf(it.objects("hunks")) })
    }
}

private fun hunksOf(hunks: List<JsonObject>): List<FileHunk> = hunks.map { hunk ->
    val lines = ArrayList<String>()
    for (line in hunk["lines"].asJsonArray.map { it.asString }) {
        // "\ No newline at end of file" belongs to the line before it.
        if (line.startsWith("\\")) lines[lines.lastIndex] = lines.last().removeSuffix("\n")
        else lines += line.removeSuffix("\r") + "\n"
    }
    FileHunk(hunk["oldStart"].asInt, hunk["newStart"].asInt, lines)
}

/** The change from [before] to [after] as hunks without lines around them. */
private fun changedLines(before: String, after: String): List<FileHunk> {
    val old = linesOf(before)
    val new = linesOf(after)
    return differences(old, new).map { (from, removed, to, added) ->
        FileHunk(from + 1, to + 1, old.subList(from, from + removed).map { "-$it" } + new.subList(to, to + added).map { "+$it" })
    }
}

/** [removed] lines from [from] of the old text on stand against [added] lines from [to] of the new one on; both count from 0. */
internal data class Difference(val from: Int, val removed: Int, val to: Int, val added: Int)

internal fun differences(old: List<String>, new: List<String>): List<Difference> =
    generateSequence(com.intellij.util.diff.Diff.buildChanges(old.toTypedArray(), new.toTypedArray())) { it.link }.map { Difference(it.line0, it.deleted, it.line1, it.inserted) }.toList()
