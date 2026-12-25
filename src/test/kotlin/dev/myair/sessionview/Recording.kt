package dev.myair.sessionview

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.readLines
import kotlin.io.path.toPath

/** A stream of claude 2.1.358 recorded with everything written to it, and the transcript claude wrote meanwhile. */
class Recording(private val name: String) {
    val transcript: Path = resource("transcript")
    private val lines by lazy { resource("stream").readLines().map { JsonParser.parseString(it).asJsonObject } }

    /** Feeds the messages sent and the lines received to [thread], in the order they were recorded. */
    fun play(thread: SessionThread, until: (JsonObject) -> Boolean = { false }, changed: (List<ThreadChange>) -> Unit = {}) {
        for (entry in lines) {
            val line = checkNotNull(entry.obj("line"))
            if (entry.string("dir") == "out") changed(thread.event(line))
            else if (line.string("type") == "user") {
                val content = checkNotNull(line.obj("message"))["content"]
                val text = if (content.isJsonPrimitive) content.asString else content.asJsonArray.firstNotNullOfOrNull { it.asJsonObject.string("text") }.orEmpty()
                thread.sent(line.required("uuid"), text, UserText.imageCount(content), Instant.EPOCH)
            }
            if (until(line)) return
        }
    }

    fun outputs(): List<JsonObject> = lines.filter { it.string("dir") == "out" }.map { checkNotNull(it.obj("line")) }

    private fun resource(kind: String) = checkNotNull(javaClass.getResource("/sessionview/$name.$kind.jsonl")) { "no recording $name" }.toURI().toPath()

    override fun toString() = name

    companion object {
        val NAMES = listOf(
            "permissions", "mid-turn", "queued", "clear", "image", "background", "api-error", "subagent", "skill",
            "peer-idle", "peer-mid-turn", "task-mid-turn", "task-while-writing", "task-and-prompt", "agent-reports", "hook-wake",
            "settings-idle", "settings-working", "commands", "commit", "compact", "changes", "tool-images",
        )
    }
}
