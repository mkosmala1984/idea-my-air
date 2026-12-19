package dev.myair.mcp

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dev.myair.claude.BlameAttribution
import dev.myair.claude.TraceEvent
import dev.myair.claude.TraceTurn
import dev.myair.claude.findTurnForEvent
import dev.myair.claude.groupTraceTurns
import dev.myair.claude.queryWords

private val traceGson = GsonBuilder().disableHtmlEscaping().create()

/** Compact JSON output for `my_air_trace_blame`. */
fun traceBlameJson(
    file: String,
    startLine: Int?,
    endLine: Int?,
    attributions: List<BlameAttribution>,
    folderOfSession: (String) -> String?,
): String = traceGson.toJson(
    JsonObject().apply {
        addProperty("file", file)
        if (startLine != null) addProperty("startLine", startLine)
        if (endLine != null) addProperty("endLine", endLine)
        add("commits", JsonArray().also { arr ->
            for (attr in attributions) {
                arr.add(JsonObject().apply {
                    addProperty("sha", attr.commit.sha)
                    addProperty("shortSha", attr.commit.sha.take(7))
                    addProperty("summary", attr.commit.summary)
                    addProperty("author", attr.commit.author)
                    attr.commit.timestamp?.let { addProperty("timestamp", it.toString()) }
                    add("lines", JsonArray().also { l -> attr.commit.lines.forEach(l::add) })
                    add("sessions", JsonArray().also { sArr ->
                        for (s in attr.sessions) {
                            sArr.add(JsonObject().apply {
                                addProperty("id", s.id)
                                addProperty("title", s.title)
                                addProperty("match", s.match.wire)
                                folderOfSession(s.id)?.let { addProperty("folder", it) }
                                addProperty("lastMessage", s.lastMessage.toString())
                            })
                        }
                    })
                })
            }
        })
    },
)

/** Compact JSON output for `my_air_trace_read` when querying a specific [eventIndex]. */
fun traceEventJson(sessionId: String, title: String, events: List<TraceEvent>, eventIndex: Int): String {
    val target = requireNotNull(events.getOrNull(eventIndex)) {
        "event $eventIndex out of range for session $sessionId (0..${maxOf(0, events.size - 1)})"
    }
    val turn = findTurnForEvent(groupTraceTurns(events), eventIndex)
    return traceGson.toJson(
        JsonObject().apply {
            addProperty("session", sessionId)
            addProperty("title", title)
            addProperty("totalEvents", events.size)
            turn?.let { addProperty("turn", it.turnIndex) }
            add("event", eventObj(target, maxChars = 8_000))
            if (turn != null) {
                turn.userEvent?.let { addProperty("turnPrompt", it.text.take(600)) }
                addProperty("turnWorkSteps", turn.workEvents.size)
            }
        },
    )
}

/** Compact JSON output for `my_air_trace_read` across turns (with optional turn range, query filter and tool inclusion). */
fun traceTurnsJson(
    sessionId: String,
    title: String,
    events: List<TraceEvent>,
    fromTurn: Int? = null,
    toTurn: Int? = null,
    query: String? = null,
    includeTools: Boolean = false,
): String {
    val allTurns = groupTraceTurns(events)
    val words = query?.trim()?.takeIf { it.isNotEmpty() }?.let(::queryWords).orEmpty()
    val filtered = allTurns.filter { t ->
        if (fromTurn != null && t.turnIndex < fromTurn) return@filter false
        if (toTurn != null && t.turnIndex > toTurn) return@filter false
        if (words.isNotEmpty()) {
            val haystack = t.allEvents.joinToString("\n") { it.text }
            if (!words.all { w -> haystack.contains(w, ignoreCase = true) }) return@filter false
        }
        true
    }
    val page = if (fromTurn == null && toTurn == null && filtered.size > 20) filtered.takeLast(20) else filtered.take(30)
    return traceGson.toJson(
        JsonObject().apply {
            addProperty("session", sessionId)
            addProperty("title", title)
            addProperty("totalTurns", allTurns.size)
            addProperty("totalEvents", events.size)
            addProperty("matchedTurns", filtered.size)
            add("turns", JsonArray().also { arr ->
                for (t in page) arr.add(turnObj(t, includeTools))
            })
        },
    )
}

private fun turnObj(turn: TraceTurn, includeTools: Boolean) = JsonObject().apply {
    addProperty("turn", turn.turnIndex)
    turn.userEvent?.let { add("user", eventObj(it, maxChars = 1_500)) }
    addProperty("workSteps", turn.workEvents.size)
    if (includeTools && turn.workEvents.isNotEmpty()) {
        add("work", JsonArray().also { w -> turn.workEvents.forEach { w.add(eventObj(it, maxChars = 400)) } })
    }
    add("assistant", JsonArray().also { a -> turn.assistantEvents.forEach { a.add(eventObj(it, maxChars = 2_000)) } })
}

private fun eventObj(e: TraceEvent, maxChars: Int) = JsonObject().apply {
    addProperty("event", e.index)
    addProperty("kind", e.kind.name.lowercase())
    if (e.thinking) addProperty("thinking", true)
    e.tool?.let { addProperty("tool", it) }
    e.verb?.let { addProperty("verb", it) }
    e.timestamp?.let { addProperty("timestamp", it.toString()) }
    val text = if (e.text.length > maxChars) e.text.take(maxChars) + "… [truncated]" else e.text
    addProperty("text", text)
}
