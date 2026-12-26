package dev.myair.sessionview

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.nio.file.Path
import java.time.Instant

enum class TurnState(val wire: String) { WORKING("working"), DONE("done"), INTERRUPTED("interrupted"), FAILED("failed") }

enum class ToolState(val wire: String) { RUNNING("running"), DONE("done"), ERROR("error"), DENIED("denied") }

/**
 * [WAKE] and [TASK]: what made claude work without a message of the user, at the start of its turn; [TASK] is work of its own that ended.
 * [COMPACT]: from here on claude knows what was said before from a summary only.
 */
enum class NoticeLevel(val wire: String) { INFO("info"), WAKE("wake"), TASK("task"), COMPACT("compact"), ERROR("error") }

/** [prompt] is null for a turn no message of the user started, e.g. one a finished background task woke. */
data class Turn(
    val id: String, val prompt: Prompt?, val state: TurnState, val started: Instant, val ended: Instant?, val items: List<Item>,
) {
    /** The files it changed; null while claude works on it and when it changed none. */
    val changes: TurnChanges? by lazy { if (state == TurnState.WORKING) null else turnChanges(items) }
}

sealed interface Item {
    val id: String
}

data class TextItem(override val id: String, val markdown: String, val streaming: Boolean) : Item

/**
 * [input] is empty while claude still writes it. [result] is cut at [MAX_RESULT_CHARS] characters, and then [truncated].
 * [images] has for each image of the result where its [RESULT_IMAGE] begins in [result], null when that was cut off.
 * [changes] are the files it changed.
 */
data class ToolItem(
    override val id: String, val name: String, val summary: String, val state: ToolState, val input: JsonObject,
    val result: String? = null, val truncated: Boolean = false, val patch: Patch? = null, val images: List<Int?> = emptyList(),
    val changes: List<FileChange> = emptyList(),
) : Item

/** [short] is what a closed line shows instead of [text], when that is long for no use. */
data class NoticeItem(override val id: String, val level: NoticeLevel, val text: String, val short: String? = null) : Item

data class Patch(val file: String, val hunks: List<Hunk>)

/** [lines] keep their leading ` `, `+` or `-`. */
data class Hunk(val oldStart: Int, val newStart: Int, val lines: List<String>)

const val MAX_RESULT_CHARS = 20_000

/** What stands in a tool's result for an image. */
const val RESULT_IMAGE = "[image]"

/** What the page has to be told after an event, in order. */
sealed interface ThreadChange {
    data class Reset(val turns: List<Turn>) : ThreadChange
    data class TurnChanged(val turn: Turn) : ThreadChange
    data class Delta(val turn: String, val item: String, val text: String) : ThreadChange
}

/** The `window.mySession.apply` message of [change]; [dark] and [look] are how the page looks, sent with a whole thread only. [dir] is the session's directory. */
fun pageMessage(change: ThreadChange, dark: Boolean, look: JsonObject, dir: Path): JsonObject = when (change) {
    is ThreadChange.Reset -> json("type" to "reset", "turns" to change.turns.map { turnJson(it, dir) }.toJsonArray(), "dark" to dark, "look" to look)
    is ThreadChange.TurnChanged -> json("type" to "turn", "turn" to turnJson(change.turn, dir))
    is ThreadChange.Delta -> json("type" to "delta", "turn" to change.turn, "item" to change.item, "text" to change.text)
}

fun turnJson(turn: Turn, dir: Path): JsonObject = json(
    "id" to turn.id,
    "prompt" to turn.prompt?.let { json("text" to it.text, "images" to JsonArray().apply { imageNumbers(it.images).forEach(::add) }, "time" to it.time.toString(), "pastes" to JsonArray().apply { it.pastes.forEach { p -> add(json("from" to p.from, "to" to p.to)) } }) },
    "state" to turn.state.wire,
    "started" to turn.started.toString(),
    "ended" to turn.ended?.toString(),
    "items" to turn.items.map(::itemJson).toJsonArray(),
    "changes" to turn.changes?.let { changesJson(it, dir) },
)

private fun itemJson(item: Item): JsonObject = when (item) {
    is TextItem -> json("kind" to "text", "id" to item.id, "markdown" to item.markdown, "streaming" to item.streaming)
    is ToolItem -> json(
        "kind" to "tool", "id" to item.id, "name" to item.name, "summary" to item.summary, "state" to item.state.wire, "input" to item.input,
        "result" to item.result, "truncated" to item.truncated, "patch" to item.patch?.let(::patchJson),
        "images" to JsonArray().apply { item.images.forEach(::add) },
    )
    is NoticeItem -> json("kind" to "notice", "id" to item.id, "level" to item.level.wire, "text" to item.text, "short" to item.short)
}

private fun patchJson(patch: Patch): JsonObject = json(
    "file" to patch.file,
    "hunks" to patch.hunks.map { hunk ->
        json("oldStart" to hunk.oldStart, "newStart" to hunk.newStart, "lines" to JsonArray().apply { hunk.lines.forEach(::add) })
    }.toJsonArray(),
)

private fun List<JsonObject>.toJsonArray() = JsonArray(size).also { forEach(it::add) }
