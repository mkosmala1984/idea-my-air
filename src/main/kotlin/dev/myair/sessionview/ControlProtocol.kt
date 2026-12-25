package dev.myair.sessionview

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.util.Base64

/** How a session's process starts: a new session under an id My Air chose, or one with a transcript. */
sealed interface SessionStart {
    val sessionId: String

    data class New(override val sessionId: String) : SessionStart
    data class Resume(override val sessionId: String) : SessionStart

    /**
     * A new session that begins with the conversation of [source] up to its transcript's line [upTo]. Only a stream-json
     * process heeds that line, and it writes the new transcript, with [title], only with the first message.
     */
    data class Fork(override val sessionId: String, val source: String, val upTo: String, val title: String) : SessionStart

    /** How claude's command line names the session. */
    val args: List<String> get() = when (this) {
        is New -> listOf("--session-id", sessionId)
        is Resume -> listOf("--resume", sessionId)
        is Fork -> listOf("--session-id", sessionId, "--resume", source, "--fork-session", "--resume-session-at", upTo, "--name", title)
    }
}

/** The arguments of a stream-json session; [extra] are those of the session's configuration (`--model`, `--append-system-prompt` ...). */
fun streamArgs(start: SessionStart, extra: List<String> = emptyList()): List<String> = listOf(
    "-p", "--input-format", "stream-json", "--output-format", "stream-json", "--verbose", "--include-partial-messages",
    "--permission-prompt-tool", "stdio", "--replay-user-messages",
) + start.args + extra

class ImageAttachment(val mediaType: String, val bytes: ByteArray)

class UserMessage(val text: String, val images: List<ImageAttachment>)

/** What `initialize` answers with: the slash commands and the models. */
data class SessionCapabilities(val commands: List<SlashCommand>, val models: List<ModelChoice>, val permissionMode: String?)

data class SlashCommand(val name: String, val description: String, val argumentHint: String)

/** [value] is what `set_model` takes, [resolved] the model's own name, [efforts] the levels it knows: none when it has no effort. */
data class ModelChoice(val value: String, val displayName: String, val description: String, val resolved: String, val efforts: List<String>)

/** What the session works with now; [effort] is null for a model without one. */
data class AppliedSettings(val model: String, val effort: String?)

/** What `system/init` says at the start of every turn. [terminalCommands] work only in claude's terminal UI. */
data class SessionInfo(val sessionId: String, val model: String, val permissionMode: String, val terminalCommands: List<String>)

/** What claude says of bringing files back: [files] it changed since, or the [problem] that keeps it from doing so. */
data class FilesBack(val files: List<String>, val problem: String?)

data class QuestionOption(val label: String, val description: String)

/** One question of `AskUserQuestion`; [text] is the key of its answer. */
data class Question(val text: String, val header: String, val multiSelect: Boolean, val options: List<QuestionOption>)

/**
 * Claude asks whether [tool] may run with [input], or, when [questions] has any, for answers to them. [suggestions] are
 * changes of the permissions the user may allow together with it, as claude words them. [agentId] is the subagent that asks.
 */
data class PermissionRequest(
    val id: String, val tool: String, val toolUseId: String, val input: JsonObject, val suggestions: List<JsonObject>,
    val description: String?, val reason: String?, val agentId: String?, val questions: List<Question>,
)

/** The JSON of claude's control protocol, which its Agent SDK speaks over stdin and stdout. */
internal object ControlProtocol {
    fun userMessage(uuid: String, text: String, images: List<ImageAttachment>): JsonObject {
        val content = JsonArray()
        if (text.isNotEmpty()) content.add(json("type" to "text", "text" to text))
        for (image in images) {
            val source = json("type" to "base64", "media_type" to image.mediaType, "data" to Base64.getEncoder().encodeToString(image.bytes))
            content.add(json("type" to "image", "source" to source))
        }
        // A slash command is recognised in a plain string.
        val message = json("role" to "user", "content" to if (images.isEmpty()) JsonPrimitive(text) else content)
        return json("type" to "user", "message" to message, "parent_tool_use_id" to null, "uuid" to uuid)
    }

    fun request(id: String, request: JsonObject) = json("type" to "control_request", "request_id" to id, "request" to request)

    fun rewind(target: String, last: String) = json(
        "subtype" to "rewind_conversation", "target_message_uuid" to target, "last_seen_user_message_uuid" to last,
        "interrupt_if_running" to true, "replaces_restart" to true,
    )

    /** A refusal comes as a success that rewound nothing. */
    fun rewound(response: JsonObject) {
        if (response.flag("rewound")) return
        val reason = response.string("reason")
        throw RewindRefused(REFUSALS[reason] ?: "Claude refused: ${response.string("error") ?: reason ?: response}")
    }

    private val REFUSALS = mapOf(
        "stale_target" to "Claude has read another message meanwhile. Try again.",
        "target_not_found" to "Claude does not have this message any more.",
        "turn_running" to "Claude still works on an answer. Try again when it has stopped.",
        "commands_queued" to "Claude still has messages waiting. Try again when it has read them.",
        "open_elsewhere" to "Another program has this session open.",
        "persist_failed" to "Claude could not write to the session's transcript.",
        "state_changed" to "The conversation has changed meanwhile. Try again.",
    )

    fun cancelled(response: JsonObject): List<String> = response["cancelled"]?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString }.orEmpty()

    fun filesBack(response: JsonObject) = FilesBack(
        response["filesChanged"]?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString }.orEmpty(),
        if (response.flag("canRewind")) null else response.string("error") ?: "Claude does not say why",
    )

    fun answer(id: String, response: JsonObject) =
        json("type" to "control_response", "response" to json("subtype" to "success", "request_id" to id, "response" to response))

    fun refusal(id: String, error: String) =
        json("type" to "control_response", "response" to json("subtype" to "error", "request_id" to id, "error" to error))

    fun allow(input: JsonObject, permissions: List<JsonObject>) = json("behavior" to "allow", "updatedInput" to input).apply {
        if (permissions.isNotEmpty()) add("updatedPermissions", JsonArray().also { permissions.forEach(it::add) })
    }

    fun deny(message: String) = json("behavior" to "deny", "message" to message)

    fun permissionRequest(id: String, request: JsonObject): PermissionRequest {
        val tool = request.required("tool_name")
        val input = checkNotNull(request.obj("input")) { "can_use_tool $id without an input" }
        return PermissionRequest(
            id, tool, request.required("tool_use_id"), input, request.objects("permission_suggestions"),
            request.string("description"), request.string("decision_reason"), request.string("agent_id"),
            if (tool == "AskUserQuestion") questions(input) else emptyList(),
        )
    }

    private fun questions(input: JsonObject): List<Question> = input.objects("questions").map { question ->
        Question(
            question.required("question"), question.string("header").orEmpty(), question.flag("multiSelect"),
            question.objects("options").map { QuestionOption(it.required("label"), it.string("description").orEmpty()) },
        )
    }.also { check(it.isNotEmpty()) { "AskUserQuestion without questions: $input" } }

    fun capabilities(response: JsonObject) = SessionCapabilities(
        response.objects("commands").map { SlashCommand(it.required("name"), it.string("description").orEmpty(), it.string("argumentHint").orEmpty()) },
        response.objects("models").map { modelChoice(it) },
        response.string("current_permission_mode"),
    )

    private fun modelChoice(model: JsonObject) = ModelChoice(
        model.required("value"), model.required("displayName"), model.string("description").orEmpty(), model.required("resolvedModel"),
        model["supportedEffortLevels"]?.asJsonArray?.map { it.asString }.orEmpty(),
    )

    fun appliedSettings(response: JsonObject): AppliedSettings {
        val applied = checkNotNull(response.obj("applied")) { "get_settings without the applied ones: ${response.toString().take(300)}" }
        return AppliedSettings(applied.required("model"), applied.string("effort"))
    }

    fun sessionInfo(init: JsonObject) = SessionInfo(
        init.required("session_id"), init.required("model"), init.required("permissionMode"),
        init["terminal_slash_commands"]?.asJsonArray?.map { it.asString }.orEmpty(),
    )
}
