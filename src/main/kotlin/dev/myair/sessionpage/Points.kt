package dev.myair.sessionpage

import com.google.gson.JsonObject
import dev.myair.sessioninput.RunningSettings
import dev.myair.sessionview.Turn
import dev.myair.store.MODE_FLAG
import dev.myair.store.modeFlagValue

/**
 * What the user can do at the messages of a thread: go back to before one, and begin a session from one. [rewind] and
 * [newSession] say why not at any of them, null when it can be done. The messages up to the turn [compacted] claude knows
 * from a summary only: a session can begin there, but this one cannot go back.
 */
data class Points(val rewind: String?, val newSession: String?, val compacted: String?) {
    /** Why this conversation cannot go back to before [turn] of [turns], null when it can. */
    fun rewindOff(turns: List<Turn>, turn: String): String? =
        rewind ?: COMPACTED.takeIf { compacted != null && turns.indexOfFirst { it.id == turn } <= turns.indexOfFirst { it.id == compacted } }

    companion object {
        /** The page says the same (`points.ts`). */
        const val COMPACTED = "The conversation was compacted after this message, and Claude keeps only a summary of it"
    }
}

/**
 * The [Points] of a session. [known]: its claude has said which models there are; [running]: it takes requests;
 * [begun]: the session has a transcript, which one begun from another has only after its first message; [followed]: a
 * background job runs it.
 */
fun pointsOf(known: Boolean, running: Boolean, begun: Boolean, compacted: String?, followed: Boolean = false): Points {
    val off = if (followed) "This session runs in the background" else if (!begun) "This session begins with its first message. Send one first" else null
    return Points(off ?: if (running) null else "Claude is not running", off ?: if (known) null else "Claude is still starting", compacted)
}

fun pointsMessage(points: Points) = JsonObject().apply {
    addProperty("type", "points")
    addProperty("rewind", points.rewind)
    addProperty("newSession", points.newSession)
    addProperty("compacted", points.compacted)
}

private fun count(n: Int, one: String, many: String = one + "s") = if (n == 1) "1 $one" else "$n $many"

/** What going back means: [messages] of the user's leave the conversation, [working] is interrupted, [queued] ones come back, [tasks] end. */
fun rewindConsequences(messages: Int, working: Boolean, queued: Int, tasks: Int, files: Boolean): List<String> = listOfNotNull(
    if (messages == 1) "This message and its answer leave the conversation. They stay in Claude's transcript file, but Claude no longer knows them."
    else "$messages messages, this one and those after it, leave the conversation with their answers. They stay in Claude's transcript file, but Claude no longer knows them.",
    "This message comes back into the message field.",
    if (working) "Claude is working now and will be interrupted." else null,
    if (queued > 0) "${count(queued, "message")} Claude has not read yet ${if (queued == 1) "comes" else "come"} back into the message field too." else null,
    if (tasks > 0) "${count(tasks, "background task")} of this session will be stopped." else null,
    if (files) null else "Files are not changed.",
)

/** The flags of a session that begins from one with the settings [from]: [model] and [effort] as chosen, the mode as it is there. */
fun newSessionSettings(from: RunningSettings, model: String, effort: String?): Map<String, String> =
    listOfNotNull("--model" to model, effort?.let { "--effort" to it }, from.mode?.let { MODE_FLAG to modeFlagValue(it) }).toMap()

/** The effort for a model with [levels] when the one before had [effort]; null leaves it to claude. */
fun keptEffort(levels: List<String>, effort: String?): String? = effort?.takeIf { it in levels }
