package dev.myair.sessionpage

import dev.myair.sessionview.NoticeItem
import dev.myair.sessionview.PermissionRequest
import dev.myair.sessionview.TextItem
import dev.myair.sessionview.ToolItem
import dev.myair.sessionview.Turn

/** What a session's view shows at its end as at most [max] lines of text, as a terminal's screen would: the last turn and what claude waits for. */
fun screenText(turns: List<Turn>, queued: List<String>, requests: List<PermissionRequest>, max: Int): List<String> {
    val lines = ArrayList<String>()
    turns.lastOrNull()?.let { turn ->
        turn.prompt?.let { lines += "> ${it.text}" }
        for (item in turn.items) lines += when (item) {
            is TextItem -> item.markdown
            is ToolItem -> "${item.name} ${item.summary} (${item.state.wire})"
            is NoticeItem -> item.text
        }
    }
    queued.mapTo(lines) { "Queued: $it" }
    requests.mapTo(lines, ::requestText)
    return lines.flatMap { it.lines() }.map { it.trimEnd() }.filter { it.isNotEmpty() }.takeLast(max)
}

/** What claude waits for, in words. */
fun requestText(request: PermissionRequest): String =
    if (request.questions.isNotEmpty()) "Claude asks: " + request.questions.joinToString(" ") { it.text }
    else "Claude asks to use ${request.tool}" + request.description?.let { ": $it" }.orEmpty()
