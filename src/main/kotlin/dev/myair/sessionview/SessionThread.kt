package dev.myair.sessionview

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.myair.claude.ClaudeSessionScanner
import dev.myair.remote.TranscriptFeed
import dev.myair.store.OnProblem
import java.nio.file.Path
import java.time.Instant

/**
 * The turns of one session, read from its transcript ([load]) and continued by the lines of its stream-json process
 * ([sent], [event]). Both give a turn and an item the same id, so an event the transcript already held changes what is
 * there instead of adding to it: a turn has the uuid of the message that started it (without one, the id of its first
 * answer), a text the id of its API message with the number of the text in it, a tool its `tool_use` id, and anything
 * else the uuid of its line. Not thread-safe.
 */
class SessionThread(private val onProblem: OnProblem, private val now: () -> Instant = Instant::now) {
    private val byId = LinkedHashMap<String, Turn>()
    private val toolTurns = HashMap<String, String>()
    private val seenLines = HashSet<String>()
    private val reportedKinds = HashSet<String>()

    /** How many texts of an API message were read whole, by message id. */
    private val textCounts = HashMap<String, Int>()

    /** The messages sent to the process that it has not started on. */
    private val unstarted = LinkedHashMap<String, Prompt>()

    /** The last message claude echoed, with its uuid: before the turn it starts when taken up in the middle of another one, else after. */
    private var echo: Pair<String, Prompt>? = null

    /** The turn of a message that joined another one's, by the uuid of the message. */
    private val merged = HashMap<String, String>()

    private var current: String? = null

    /** How [current] ends if nothing more comes: null while claude owes an answer. */
    private var ending: TurnState? = null
    private var lastTime: Instant? = null
    private var stream: StreamedMessage? = null

    private val dirty = LinkedHashSet<String>()
    private var delta: ThreadChange.Delta? = null
    private var reset = false

    /** The API message being streamed; [open] is the item of the block being written, [unfinished] those not read whole yet. */
    private class StreamedMessage(val id: String) {
        var texts = 0
        var open: String? = null
        val unfinished = LinkedHashSet<String>()
    }

    val turns: List<Turn> get() = byId.values.toList()

    /** Whether claude works on a turn. */
    val working: Boolean get() = current != null

    /** The messages sent while claude worked and not taken up yet, by uuid; they are no turns before that. */
    val queued: Map<String, Prompt> get() = unstarted.toMap()

    /** Reads the whole transcript [file] of a session no process runs: a turn without an end counts as interrupted. */
    fun load(file: Path): ThreadChange.Reset {
        check(byId.isEmpty()) { "the thread already has turns" }
        ClaudeSessionScanner.forEachCompleteLine(file, 0) { line ->
            if (HISTORY_TYPES.none { it in line }) return@forEachCompleteLine
            try {
                historyLine(JsonParser.parseString(line).asJsonObject)
            } catch (e: RuntimeException) {
                onProblem("cannot read a line of $file: ${line.take(200)}", e)
            }
        }
        endHistoryTurn()
        dirty.clear()
        return ThreadChange.Reset(turns)
    }

    private fun historyLine(line: JsonObject) {
        if (line.flag("isSidechain") || line.flag("isCompactSummary") || line.flag("isVisibleInTranscriptOnly")) return
        val type = line.string("type")
        if (type != "user" && type != "assistant" && type != "system" && type != "attachment") return
        val uuid = line.required("uuid")
        if (!seenLines.add(uuid)) return
        val time = Instant.parse(line.required("timestamp"))
        when (type) {
            "assistant" -> assistant(line, uuid, time)
            "system" -> when (line.string("subtype")) {
                "local_command" -> userText(UserText.of(line.required("content")), 0, uuid, uuid, time)
                "compact_boundary", "informational" -> systemNotice(line, uuid, time)
            }
            "attachment" -> {
                val command = checkNotNull(line.obj("attachment")) { "attachment line without one: $uuid" }
                if (command.string("type") != "queued_command" || command.string("commandMode") != "prompt" || command.flag("isMeta")) return
                val content = checkNotNull(command["prompt"]) { "queued command without a prompt: $uuid" }
                val text = UserText.ofContent(content) as? UserText.Typed ?: return
                val id = command.string("source_uuid") ?: uuid
                takeUp(id, Prompt(text.text, UserText.imageCount(content), time), time)
            }
            "user" -> {
                toolResults(line, "toolUseResult", time) { denial(line.string("toolDenialKind"), line.string("toolCallEnded")) }
                if (line.flag("isMeta")) {
                    // A message of another session or a continuation after a usage limit wakes an idle claude, as a finished task does.
                    if (line.obj("origin")?.string("kind") in WAKING_ORIGINS) woken()
                    return
                }
                val content = checkNotNull(line.obj("message")?.get("content")) { "no content in user line $uuid" }
                val text = UserText.ofContent(content) ?: return
                val joined = line["mergedSendUuids"]?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString }.orEmpty() + uuid
                joined.drop(1).forEach { merged[it] = joined.first() }
                userText(text, UserText.imageCount(content), joined.first(), uuid, time, line["sentAtMs"]?.asLong?.let(Instant::ofEpochMilli))
            }
        }
    }

    private fun userText(text: UserText, images: Int, turnId: String, uuid: String, time: Instant, sent: Instant? = null) {
        when (text) {
            is UserText.Typed -> {
                endHistoryTurn()
                open(turnId, Prompt(text.text, images, sent ?: time), time)
            }
            is UserText.Output -> output(text, uuid, time)
            UserText.Interrupted -> interrupted(time)
            UserText.Injected -> woken()
        }
    }

    private fun woken() {
        if (ending != null) endHistoryTurn()
    }

    private fun endHistoryTurn() {
        if (current != null) end(ending ?: TurnState.INTERRUPTED)
    }

    /** Takes note of a message written to the process; it becomes a turn when claude starts on it. */
    fun sent(uuid: String, text: String, images: Int, time: Instant) {
        check(unstarted.put(uuid, Prompt(text.trim(), images, time)) == null) { "message $uuid was already sent" }
    }

    /** Takes one line of the process's stdout. */
    fun event(line: JsonObject): List<ThreadChange> = changes {
        when (val type = line.required("type")) {
            // What a subagent says and does stays in its tool's result, as in the transcript.
            "assistant", "user", "stream_event" -> if (line.string("parent_tool_use_id") == null) when (type) {
                "assistant" -> liveAssistant(line)
                "user" -> liveUser(line)
                else -> streamed(checkNotNull(line.obj("event")) { "stream_event without an event" }, time(line))
            }
            "command_lifecycle" -> lifecycle(line)
            "conversation_reset" -> cleared()
            "result" -> result(line)
            "system" -> when (val subtype = line.required("subtype")) {
                "compact_boundary", "informational" -> systemNotice(line, line.required("uuid"), time(line))
                !in KNOWN_SYSTEM -> unknown("system/$subtype", line)
            }
            !in KNOWN_TYPES -> unknown(type, line)
        }
    }

    /** Shows something of the host's own in the running turn, or in the last one. */
    fun notice(id: String, level: NoticeLevel, text: String): List<ThreadChange> = changes { addNotice(id, level, text, now()) }

    /** The process ended; [problem] says why when nobody asked for it. */
    fun processEnded(id: String, problem: String?): List<ThreadChange> = changes {
        unstarted.clear()
        if (problem != null) addNotice(id, NoticeLevel.ERROR, problem, now())
        if (current != null) end(if (problem != null) TurnState.FAILED else TurnState.INTERRUPTED)
    }

    private fun lifecycle(line: JsonObject) {
        val uuid = line.required("command_uuid")
        when (val state = line.required("state")) {
            "queued", "completed" -> {}
            "cancelled" -> unstarted.remove(uuid)
            "started" -> takeUp(uuid, unstarted.remove(uuid) ?: echo?.takeIf { it.first == uuid }?.second, time(line))
            else -> unknown("command_lifecycle/$state", line)
        }
    }

    /**
     * Claude takes up a message. One sent while it worked starts a turn of its own where claude read it, which ends the
     * turn before. Messages taken up at once, with nothing between them, are one turn, as they are one message for the model.
     */
    private fun takeUp(message: String, prompt: Prompt?, time: Instant) {
        val id = merged[message] ?: message
        val turn = current?.let(byId::getValue)
        if (turn != null && turn.id != id && turn.items.isEmpty() && turn.prompt != null && prompt != null && ending == null) {
            val both = Prompt("${turn.prompt.text}\n${prompt.text}", turn.prompt.images + prompt.images, turn.prompt.time)
            merged[id] = turn.id
            edit(turn.id) { it.copy(prompt = both) }
            return
        }
        if (turn != null && turn.id != id) end(TurnState.DONE)
        open(id, prompt, time)
    }

    private fun open(id: String, prompt: Prompt?, time: Instant) {
        lastTime = time
        ending = null
        current = id
        val known = byId[id]
        byId[id] = known?.copy(state = TurnState.WORKING, ended = null) ?: Turn(id, prompt, TurnState.WORKING, time, null, emptyList())
        dirty += id
    }

    private fun end(state: TurnState) {
        val id = checkNotNull(current) { "no turn to end" }
        dropUnfinished()
        edit(id) { turn ->
            turn.copy(
                state = state,
                ended = lastTime ?: now(),
                items = turn.items.map { if (it is ToolItem && it.state == ToolState.RUNNING) it.copy(state = ToolState.ERROR) else it },
            )
        }
        current = null
        ending = null
    }

    /** The turn an answer belongs to; one that comes while claude was idle starts a turn without a prompt. */
    private fun turnFor(messageId: String, time: Instant): String {
        if (current == null) open(messageId, null, time)
        lastTime = time
        return checkNotNull(current)
    }

    private fun liveAssistant(line: JsonObject) {
        val uuid = line.required("uuid")
        val new = seenLines.add(uuid)
        val streamed = stream?.takeIf { it.id == line.obj("message")?.string("id") }?.open
        // One read before comes again only as the whole of what is being streamed; a synthetic one has its line's id anyway.
        if (new || streamed != null || line.obj("message")?.string("model") == SYNTHETIC) assistant(line, uuid, time(line), streamed)
    }

    /** One line of an answer; [streamed] is the item its block was shown as while it was written. */
    private fun assistant(line: JsonObject, uuid: String, time: Instant, streamed: String? = null) {
        val message = checkNotNull(line.obj("message")) { "assistant line $uuid without a message" }
        val messageId = message.required("id")
        val synthetic = message.string("model") == SYNTHETIC
        val turn = turnFor(messageId, time)
        val stop = message.string("stop_reason")
        for (block in message.objects("content")) {
            when (val type = block.required("type")) {
                "text" -> {
                    val text = block.required("text")
                    if (line.flag("isApiErrorMessage") || line.flag("is_api_error_message")) {
                        put(turn, NoticeItem(uuid, NoticeLevel.ERROR, text))
                        ending = TurnState.FAILED
                        continue
                    }
                    // What claude records instead of an answer it was not asked for, as after resuming an interrupted turn.
                    if (synthetic && text == NO_RESPONSE) continue
                    val number = textCounts.merge(messageId, 1, Int::plus)!! - 1
                    val id = streamed ?: if (synthetic) uuid else textId(messageId, number)
                    if (text.isNotBlank()) put(turn, TextItem(id, text, false))
                    stream?.unfinished?.remove(id)
                    ending = if (stop == "tool_use") null else TurnState.DONE
                }
                "tool_use", "server_tool_use", "mcp_tool_use" -> {
                    val id = block.required("id")
                    val input = block.obj("input") ?: JsonObject()
                    val known = tool(id)
                    put(toolTurns[id] ?: turn, (known ?: newTool(block)).copy(input = input, summary = toolSummary(input)))
                    toolTurns.putIfAbsent(id, turn)
                    stream?.unfinished?.remove(id)
                    ending = null
                }
                "thinking", "redacted_thinking" -> ending = if (stop == null || stop == "tool_use") null else TurnState.DONE
                else -> if (type.endsWith("_tool_result")) toolResult(block, null, false) else unknown("content/$type", block)
            }
        }
    }

    private fun streamed(event: JsonObject, time: Instant) {
        when (event.required("type")) {
            "message_start" -> {
                dropUnfinished()
                val id = checkNotNull(event.obj("message")) { "message_start without a message" }.required("id")
                stream = StreamedMessage(id)
                turnFor(id, time)
                ending = null
            }
            "content_block_start" -> {
                val message = streamedMessage()
                val block = checkNotNull(event.obj("content_block")) { "content_block_start without a block" }
                when (block.required("type")) {
                    "text" -> {
                        message.open = textId(message.id, message.texts++)
                        block.string("text")?.let(::streamText)
                    }
                    "tool_use", "server_tool_use", "mcp_tool_use" -> {
                        val id = block.required("id")
                        message.open = id
                        if (tool(id) != null) return
                        val turn = turnFor(message.id, time)
                        toolTurns[id] = turn
                        message.unfinished += id
                        put(turn, newTool(block))
                    }
                    else -> message.open = null
                }
            }
            "content_block_delta" -> event.obj("delta")?.takeIf { it.string("type") == "text_delta" }?.let { streamText(it.required("text")) }
            "content_block_stop" -> streamedMessage().open = null
            "message_stop" -> {
                dropUnfinished()
                stream = null
            }
        }
    }

    private fun streamedMessage() = checkNotNull(stream) { "a content block outside a message" }

    private fun streamText(text: String) {
        if (text.isEmpty()) return
        val message = streamedMessage()
        val id = checkNotNull(message.open) { "a text delta outside a text block" }
        val turn = checkNotNull(current) { "a text delta outside a turn" }
        if (message.unfinished.add(id)) return put(turn, TextItem(id, text, true))
        val before = byId.getValue(turn).items.first { it.id == id } as TextItem
        val wasDirty = turn in dirty
        put(turn, before.copy(markdown = before.markdown + text))
        if (!wasDirty) {
            dirty -= turn
            delta = ThreadChange.Delta(turn, id, text)
        }
    }

    /** Takes away what a broken-off message began and never finished: the transcript does not hold it either. */
    private fun dropUnfinished() {
        val gone = stream?.unfinished?.toSet().orEmpty()
        val turn = current
        if (gone.isEmpty() || turn == null) return
        edit(turn) { it.copy(items = it.items.filterNot { item -> item.id in gone }) }
        toolTurns.keys -= gone
        stream?.unfinished?.clear()
    }

    private fun liveUser(line: JsonObject) {
        val uuid = line.required("uuid")
        val time = time(line)
        toolResults(line, "tool_use_result", time) { id ->
            line.objects("tool_result_meta").firstOrNull { it.string("id") == id }?.let { denial(it.string("non_execution_kind"), it.string("call_ended")) }
        }
        val content = checkNotNull(line.obj("message")?.get("content")) { "no content in user line $uuid" }
        when (val text = UserText.ofContent(content)) {
            is UserText.Output -> if (seenLines.add(uuid)) output(text, uuid, time)
            UserText.Interrupted -> if (seenLines.add(uuid)) interrupted(time)
            // The echo of a message (--replay-user-messages) tells the text of one this host did not send.
            is UserText.Typed -> if (line.flag("isReplay")) {
                val prompt = Prompt(text.text, UserText.imageCount(content), time)
                echo = uuid to prompt
                if (uuid in byId && byId.getValue(uuid).prompt == null) edit(uuid) { it.copy(prompt = prompt) }
            }
            UserText.Injected, null -> {}
        }
    }

    private fun toolResults(line: JsonObject, resultField: String, time: Instant, denied: (String) -> Boolean?) {
        val results = (line.obj("message") ?: return).objects("content").filter { it.string("type") == "tool_result" }
        for (block in results) {
            lastTime = time
            toolResult(block, line.obj(resultField), denied(block.required("tool_use_id")) == true)
        }
    }

    private fun toolResult(block: JsonObject, details: JsonObject?, denied: Boolean) {
        val id = block.required("tool_use_id")
        val known = tool(id) ?: return onProblem("a result of the unknown tool call $id", IllegalStateException(block.toString().take(300)))
        val text = resultText(block)
        put(
            toolTurns.getValue(id),
            known.copy(
                state = when {
                    denied -> ToolState.DENIED
                    block.flag("is_error") -> ToolState.ERROR
                    else -> ToolState.DONE
                },
                result = text.take(MAX_RESULT_CHARS), truncated = text.length > MAX_RESULT_CHARS, patch = details?.let(::patch),
            ),
        )
        if (toolTurns[id] == current) ending = null
    }

    private fun output(output: UserText.Output, uuid: String, time: Instant) {
        if (output.text.isNotEmpty()) put(turnFor(uuid, time), TextItem(uuid, output.text, false))
        if (current != null) ending = TurnState.DONE
    }

    private fun interrupted(time: Instant) {
        if (current == null) return
        lastTime = time
        ending = TurnState.INTERRUPTED
    }

    private fun result(line: JsonObject) {
        stream = null
        val aborted = line.string("terminal_reason")?.startsWith("aborted") == true
        val failed = line.flag("is_error") && !aborted && ending != TurnState.INTERRUPTED
        if (failed && ending != TurnState.FAILED) {
            val errors = line["errors"]?.takeIf { it.isJsonArray }?.asJsonArray?.joinToString("\n") { it.asString }?.ifBlank { null }
            addNotice(line.required("uuid"), NoticeLevel.ERROR, errors ?: line.string("result")?.ifBlank { null } ?: line.required("subtype"), now())
        }
        if (current != null) end(if (failed) TurnState.FAILED else if (aborted || ending == TurnState.INTERRUPTED) TurnState.INTERRUPTED else TurnState.DONE)
    }

    /** `/clear`: the process goes on in a new session, whose transcript starts with the turn of the command. */
    private fun cleared() {
        val kept = current?.let(byId::getValue)
        byId.clear()
        toolTurns.clear()
        textCounts.clear()
        seenLines.clear()
        merged.clear()
        if (kept != null) byId[kept.id] = kept.copy(items = emptyList())
        reset = true
    }

    private fun systemNotice(line: JsonObject, uuid: String, time: Instant) {
        if (line.string("subtype") == "compact_boundary") {
            // After /compact the command's own output says so.
            val metadata = line.obj("compactMetadata") ?: line.obj("compact_metadata")
            if (metadata?.string("trigger") != "manual") addNotice(uuid, NoticeLevel.INFO, "Conversation compacted", time)
        } else addNotice(uuid, NoticeLevel.INFO, line.required("content"), time)
    }

    private fun addNotice(id: String, level: NoticeLevel, text: String, time: Instant) {
        val turn = current ?: byId.keys.lastOrNull() ?: id.also {
            byId[it] = Turn(it, null, TurnState.DONE, time, time, emptyList())
        }
        put(turn, NoticeItem(id, level, text))
    }

    private fun tool(id: String): ToolItem? = toolTurns[id]?.let { turn -> byId.getValue(turn).items.first { it.id == id } as ToolItem }

    private fun newTool(block: JsonObject) = ToolItem(block.required("id"), block.required("name"), "", ToolState.RUNNING, JsonObject())

    private fun put(turn: String, item: Item) = edit(turn) { t ->
        val index = t.items.indexOfLast { it.id == item.id }
        t.copy(items = if (index < 0) t.items + item else t.items.toMutableList().also { it[index] = item })
    }

    private fun edit(turn: String, change: (Turn) -> Turn) {
        byId[turn] = change(byId.getValue(turn))
        dirty += turn
    }

    private fun changes(action: () -> Unit): List<ThreadChange> {
        try {
            action()
            return when {
                reset -> listOf(ThreadChange.Reset(turns))
                dirty.isNotEmpty() -> dirty.map { ThreadChange.TurnChanged(byId.getValue(it)) }
                else -> listOfNotNull(delta)
            }
        } finally {
            reset = false
            dirty.clear()
            delta = null
        }
    }

    /** A kind this build does not know, as a new claude brings, is told once and shows nothing. */
    private fun unknown(kind: String, line: JsonObject) {
        if (reportedKinds.add(kind)) onProblem("unknown claude stream message $kind", IllegalStateException(line.toString().take(500)))
    }

    private fun time(line: JsonObject): Instant = (line.string("timestamp") ?: line.string("written_at"))?.let(Instant::parse) ?: now()

    private fun textId(message: String, number: Int) = "$message:$number"

    companion object {
        private const val SYNTHETIC = "<synthetic>"
        private const val NO_RESPONSE = "No response requested."
        private val HISTORY_TYPES = listOf("user", "assistant", "system", "attachment").map { "\"type\":\"$it\"" }
        private val WAKING_ORIGINS = setOf("peer", "auto-continuation", "task-notification")

        /** Stream messages with nothing for the thread; the `control_` ones are the process's. */
        private val KNOWN_TYPES = setOf(
            "control_request", "control_response", "control_cancel_request", "keep_alive", "rate_limit_event", "tool_progress",
            "tool_use_summary", "auth_status", "prompt_suggestion",
        )
        private val KNOWN_SYSTEM = setOf(
            "init", "status", "thinking_tokens", "commands_changed", "hook_started", "hook_progress", "hook_response", "background_tasks_changed",
            "task_started", "task_progress", "task_updated", "task_notification", "api_retry", "session_state_changed", "files_persisted",
            "stop_hook_summary", "turn_duration", "local_command", "away_summary",
        )

        /**
         * Whether a tool with an error for a result was kept from running, by [kind] of refusal. claude calls one stopped while it
         * ran refused by the user as well, and `interrupted` is one whose process ended.
         */
        private fun denial(kind: String?, callEnded: String?) = kind != null && kind != "interrupted" && callEnded != "stopped_during_run"

        internal fun toolSummary(input: JsonObject): String =
            TranscriptFeed.summarizeToolInput(input) ?: input.objects("questions").firstOrNull()?.string("question").orEmpty()

        private fun resultText(block: JsonObject): String {
            val content = block["content"] ?: return ""
            if (content.isJsonPrimitive) return content.asString
            if (!content.isJsonArray) return "[${content.asJsonObject.string("type")}]"
            return content.asJsonArray.map { it.asJsonObject }.joinToString("\n") {
                when (val type = it.required("type")) {
                    "text" -> it.required("text")
                    "tool_reference" -> "[tool ${it.string("tool_name")}]"
                    else -> "[$type]"
                }
            }
        }

        private fun patch(details: JsonObject): Patch? {
            val hunks = details.objects("structuredPatch").ifEmpty { return null }
            return Patch(
                details.required("filePath"),
                hunks.map { hunk ->
                    // "\ No newline at end of file" is no line of the file.
                    Hunk(hunk["oldStart"].asInt, hunk["newStart"].asInt, hunk["lines"].asJsonArray.map { it.asString }.filterNot { it.startsWith("\\") })
                },
            )
        }
    }
}
