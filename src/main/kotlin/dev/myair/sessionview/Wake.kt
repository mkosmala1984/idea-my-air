package dev.myair.sessionview

import com.google.gson.JsonObject

/** What made claude work without a message of the user; [text] is the notice its turn starts with. */
internal sealed interface Wake {
    val text: String

    /** A `<task-notification>`; its line in the transcript has a uuid the stream never tells. */
    data class Task(val taskId: String?, override val text: String) : Wake

    /** A line of its own in both the stream and the transcript, with the same uuid. */
    data class Message(override val text: String) : Wake
}

/** For a wake that says nothing of itself, as a hook that woke claude: the stream only tells that there was one. */
internal const val UNNAMED_WAKE = "Woken by a hook or a background task"

private const val MAX_NAME_CHARS = 120
private val QUOTED = Regex("^[^\"]*\"([\\s\\S]*)\"")

/** The wake a `user` line of a transcript or a stream stands for, or null. */
internal fun wakeOf(line: JsonObject): Wake? {
    val origin = line.obj("origin")
    val kind = origin?.string("kind")
    messageWake(origin)?.let { return it }
    val content = line.obj("message")?.get("content") ?: return null
    val text = if (content.isJsonPrimitive) content.asString else content.asJsonArray.firstNotNullOfOrNull { it.asJsonObject.string("text") } ?: return null
    if (kind != "task-notification" && !text.startsWith("<task-notification>")) return null
    val status = UserText.tag(text, "status") ?: return Wake.Task(null, UNNAMED_WAKE)
    return Wake.Task(UserText.tag(text, "task-id"), taskText(status, UserText.tag(text, "summary")?.let(::quoted)?.let(::unescape)))
}

/** The wake by a message [origin] tells of, or null. */
internal fun messageWake(origin: JsonObject?): Wake.Message? = when (origin?.string("kind")) {
    "peer" -> {
        val name = origin.string("name")?.let(::oneLine)?.ifEmpty { null }
        val sender = if (origin.string("senderTaskId") != null) "subagent" else "session"
        Wake.Message(if (name == null) "Message from another $sender" else "Message from $sender \"$name\"")
    }
    "auto-continuation" -> Wake.Message("Continued after the usage limit reset")
    else -> null
}

/** The wake a `system` / `task_notification` line announces; [description] is what the task was started with. */
internal fun taskWake(line: JsonObject, description: String?) =
    Wake.Task(line.required("task_id"), taskText(line.required("status"), line.string("summary")?.let(::quoted) ?: description))

private fun taskText(status: String, name: String?): String {
    val how = when (status) {
        "completed" -> "finished"
        "failed" -> "failed"
        "killed", "stopped" -> "stopped"
        else -> "ended"
    }
    return "Background task $how" + name?.let { ": ${oneLine(it)}" }.orEmpty()
}

/** The name claude quotes in `Background command "name" completed (exit code 0)`. */
private fun quoted(summary: String): String? = QUOTED.find(summary)?.groupValues?.get(1)

private fun unescape(text: String) = text.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&amp;", "&")

private fun oneLine(text: String): String {
    val line = text.trim().replace(Regex("\\s+"), " ")
    return if (line.length > MAX_NAME_CHARS) line.take(MAX_NAME_CHARS - 1).trimEnd() + "…" else line
}
