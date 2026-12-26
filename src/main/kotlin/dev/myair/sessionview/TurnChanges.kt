package dev.myair.sessionview

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.nio.file.Path

/**
 * The files a turn changed, in the order it first touched them. [partial] when something ran that may have changed others
 * without claude recording it: a command, a subagent or a tool of an MCP server.
 */
data class TurnChanges(val files: List<ChangedFile>, val partial: Boolean)

/** [path] as claude first named it. [added] and [removed] lines are those of the whole turn; both are null when they are not known. */
data class ChangedFile(val path: String, val state: State, val added: Int?, val removed: Int?) {
    enum class State(val wire: String) { CHANGED("changed"), CREATED("created"), DELETED("deleted") }

    val key: String get() = fileKey(path)
}

/** What the tools among [items] changed; null when no file is known to be another one than before. */
internal fun turnChanges(items: List<Item>): TurnChanges? {
    val tools = items.filterIsInstance<ToolItem>()
    val files = tools.flatMap { it.changes }.groupBy { it.key }.values.mapNotNull(::changedFile)
    if (files.isEmpty()) return null
    return TurnChanges(files, partial = tools.any { it.unrecorded })
}

/** Null for a file that is after [changes] as it was before them. */
private fun changedFile(changes: List<FileChange>): ChangedFile? {
    val existed = changes.first().kind != FileChange.Kind.CREATE
    val exists = changes.last().kind != FileChange.Kind.DELETE
    val state = if (existed && exists) ChangedFile.State.CHANGED else if (exists) ChangedFile.State.CREATED else if (existed) ChangedFile.State.DELETED else return null
    val net = netChange(changes)
    if (state == ChangedFile.State.CHANGED && net != null && net.added + net.removed == 0) return null
    return ChangedFile(changes.first().path, state, net?.added, net?.removed)
}

/** Whether it ran and may have changed files of which its result says nothing. */
internal val ToolItem.unrecorded: Boolean get() = state != ToolState.DENIED && name !in KNOWN_TOOLS

/** The tools of claude's own that change no file, or whose changes are all in their results. */
private val KNOWN_TOOLS = setOf(
    "Edit", "MultiEdit", "Write", "NotebookEdit", "Read", "NotebookRead", "Grep", "Glob", "LS", "WebFetch", "WebSearch", "ToolSearch", "AskUserQuestion",
    "TodoWrite", "TaskCreate", "TaskGet", "TaskList", "TaskUpdate", "EnterPlanMode", "ExitPlanMode",
)

/** [shown] is the path as the user reads it: from the session's directory [dir] on when the file is in it. */
internal fun changesJson(changes: TurnChanges, dir: Path): JsonObject = json(
    "files" to JsonArray().apply {
        for (file in changes.files) add(json("path" to file.path, "shown" to shownPath(file.path, dir), "state" to file.state.wire, "added" to file.added, "removed" to file.removed))
    },
    "partial" to changes.partial,
)

/** By the letters alone: a path of the transcript is never looked up. */
internal fun shownPath(path: String, dir: Path): String {
    val slashed = path.replace('\\', '/')
    val root = dir.toString().replace('\\', '/').trimEnd('/') + "/"
    return if (fileKey(slashed).startsWith(fileKey(root)) && slashed.length > root.length) slashed.substring(root.length) else slashed
}
