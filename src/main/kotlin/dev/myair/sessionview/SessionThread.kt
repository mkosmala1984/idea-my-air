package dev.myair.sessionview

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.myair.claude.ClaudeSessionScanner
import dev.myair.remote.TranscriptFeed
import dev.myair.store.OnProblem
import java.nio.file.Path
import java.time.Instant

/** The cause given for news of claude's this build does not know that carry nothing said in the conversation: for the log, not for the user. */
class UnknownNews(line: String) : RuntimeException(line)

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
    private val merged = LinkedHashMap<String, String>()

    /** The last turn whose message claude knows only from the summary a compaction made of it, null when there is none. */
    var compacted: String? = null
        private set

    /** A `/compact` of the transcript, whose own line comes after what it did. */
    private var compactCommand = false

    private val backgroundTasks = HashSet<String>()

    /** What background tasks were started with, by task id. */
    private val taskNames = HashMap<String, String>()

    /** Finished background tasks no turn has told of yet. claude may also take note of one without a word. */
    private val finished = ArrayList<FinishedTask>()

    /** Messages of other sessions that claude read in the middle of a turn: they start none. */
    private val absorbed = HashSet<String>()

    /** A `/model` of the transcript whose output has not come yet: that tells a changed setting from a message. */
    private var modelCommand: ModelCommand? = null

    /** Model changes made while claude worked, which it records after the turn. */
    private val modelNotices = ArrayList<NoticeItem>()

    private var current: String? = null

    /** How [current] ends if nothing more comes: null while claude owes an answer. */
    private var ending: TurnState? = null

    /** [current] shows as ended ([rest]), but a line of the transcript may still go on with it. */
    private var resting = false
    private var lastTime: Instant? = null
    private var stream: StreamedMessage? = null

    private val dirty = LinkedHashSet<String>()
    private var delta: ThreadChange.Delta? = null
    private var reset = false

    private class ModelCommand(val turnId: String, val prompt: Prompt, val time: Instant)

    /** [noted] once claude took note of it without an answer: a later answer without a prompt may still be about it. */
    private class FinishedTask(val wake: Wake.Task, var noted: Boolean = false)

    /** The API message being streamed; [open] is the item of the block being written, [unfinished] those not read whole yet. */
    private class StreamedMessage(val id: String) {
        var texts = 0
        var open: String? = null
        val unfinished = LinkedHashSet<String>()
    }

    val turns: List<Turn> get() = byId.values.toList()

    /** Whether claude works on a turn. */
    val working: Boolean get() = current != null && !resting

    /** The messages sent while claude worked and not taken up yet, by uuid; they are no turns before that. */
    val queued: Map<String, Prompt> get() = unstarted.toMap()

    /**
     * Reads the whole transcript [file] of a session no process runs: a turn without an end counts as interrupted, and what
     * was rewound is left out. With [upTo] the conversation ends at that line, whatever was said after it.
     */
    fun load(file: Path, upTo: String? = null): ThreadChange.Reset {
        follow(file, upTo)
        openModelCommand()
        endHistoryTurn()
        finished.clear()
        dirty.clear()
        return ThreadChange.Reset(turns)
    }

    /**
     * Reads the transcript [file] of a session another process may still write to: its last turn goes on with [written] until
     * claude [rest]s. Returns where the lines read end.
     */
    fun follow(file: Path, upTo: String? = null): Long {
        check(byId.isEmpty()) { "the thread already has turns" }
        val rewound = rewoundLines(file, onProblem, upTo)
        val end = ClaudeSessionScanner.forEachCompleteLine(file, 0) { writtenLine(it, file, rewound) }
        dirty.clear()
        return end
    }

    /** Takes a [line] the process of another host added to the transcript [file]. */
    fun written(line: String, file: Path): List<ThreadChange> = changes { writtenLine(line, file, emptySet()) }

    /** The process that writes the transcript is idle, which no line of it tells: the turn ends as [load] would end it, unless more of it comes. */
    fun rest(): List<ThreadChange> = changes {
        val turn = current ?: return@changes
        val state = historyEnding(answerDue = true)
        val shown = byId.getValue(turn)
        // Also when it rests already: a command may have told its outcome since.
        if (!resting || shown.state != state || shown.ended != lastTime) showEnd(turn, state)
        resting = true
    }

    private fun writtenLine(line: String, file: Path, rewound: Set<String>) {
        if (HISTORY_TYPES.none { it in line } && "\"parentUuid\"" !in line) return
        try {
            val json = JsonParser.parseString(line).asJsonObject
            if (json.string("uuid") !in rewound) historyLine(json)
        } catch (e: RuntimeException) {
            onProblem("cannot read a line of $file: ${line.take(200)}", e)
        }
    }

    /** What claude says or does in the turn that seemed to have ended goes on with it. */
    private fun wakeResting() {
        val turn = current
        if (!resting || turn == null) return
        resting = false
        edit(turn) { it.copy(state = TurnState.WORKING, ended = null) }
    }

    private fun historyLine(line: JsonObject) {
        if (line.flag("isSidechain") || line.flag("isCompactSummary") || line.flag("isVisibleInTranscriptOnly")) return
        val type = line.string("type")
        if (type != "user" && type != "assistant" && type != "system" && type != "attachment") {
            // claude keeps much of its own there; only a line of the conversation's tree with a message may be a part of the talk.
            if (line.has("parentUuid") && line.obj("message") != null) unknown("line/$type", line)
            return
        }
        val uuid = line.required("uuid")
        if (!seenLines.add(uuid)) return
        val time = Instant.parse(line.required("timestamp"))
        if (modelCommand != null) {
            val output = if (type == "user") line.obj("message")?.get("content")?.let { UserText.ofContent(it, UserText.isTyped(line)) } as? UserText.Output else null
            if (output != null) {
                modelCommand = null
                modelNotice(output, uuid)?.let { addNotice(it.id, it.level, it.text, time) }
                return
            }
            openModelCommand()
        }
        when (type) {
            "assistant" -> {
                wakeResting()
                assistant(line, uuid, time)
            }
            "system" -> when (val subtype = line.required("subtype")) {
                "local_command" -> userText(UserText.of(line.required("content")), emptyList(), uuid, uuid, time)
                "compact_boundary", "informational", "model_refusal_fallback" -> systemNotice(line, uuid, time)
                !in KNOWN_SYSTEM -> unknownSystem(subtype, line)
            }
            "attachment" -> {
                val command = checkNotNull(line.obj("attachment")) { "attachment line without one: $uuid" }
                if (command.string("type") != "queued_command" || command.string("commandMode") != "prompt" || command.flag("isMeta")) return
                val content = checkNotNull(command["prompt"]) { "queued command without a prompt: $uuid" }
                reportUnknownBlocks(content)
                val text = UserText.ofContent(content, typed = true) as? UserText.Typed ?: return
                val id = command.string("source_uuid") ?: uuid
                takeUp(id, Prompt.of(text.text, promptImages(content, id, command), time), time)
            }
            "user" -> {
                if (line.obj("message")?.objects("content").orEmpty().any { it.string("type") == "tool_result" }) wakeResting()
                toolResults(line, "toolUseResult", time) { denial(line.string("toolDenialKind"), line.string("toolCallEnded")) }
                // Claude was idle: what comes while it works is an attachment.
                val typed = UserText.isTyped(line)
                if (!typed) wakeOf(line)?.let { return woken(it, uuid, time) }
                if (line.flag("isMeta")) return
                val content = checkNotNull(line.obj("message")?.get("content")) { "no content in user line $uuid" }
                reportUnknownBlocks(content)
                val text = UserText.ofContent(content, typed) ?: return
                val joined = line["mergedSendUuids"]?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString }.orEmpty() + uuid
                joined.drop(1).forEach { merged[it] = joined.first() }
                userText(text, promptImages(content, uuid, line), joined.first(), uuid, time, line["sentAtMs"]?.asLong?.let(Instant::ofEpochMilli))
            }
        }
    }

    private fun userText(text: UserText, images: List<PromptImage>, turnId: String, uuid: String, time: Instant, sent: Instant? = null) {
        when (text) {
            is UserText.Typed -> {
                val prompt = Prompt.of(text.text, images, sent ?: time)
                if (MODEL_COMMAND.matches(text.text)) {
                    modelCommand = ModelCommand(turnId, prompt, time)
                    return
                }
                endHistoryTurn()
                open(turnId, prompt, time)
            }
            is UserText.Output -> output(text, uuid, time)
            UserText.Interrupted -> interrupted(time)
            UserText.Injected -> {}
        }
    }

    /** The `/model` was a message, or its claude ended before answering it. */
    private fun openModelCommand() {
        val command = modelCommand ?: return
        modelCommand = null
        endHistoryTurn()
        open(command.turnId, command.prompt, command.time)
    }

    private fun woken(wake: Wake, uuid: String, time: Instant) {
        endHistoryTurn(answerDue = false)
        when (wake) {
            is Wake.Task -> finished += FinishedTask(wake, noted = true)
            is Wake.Message -> openWoken(uuid, wake, time)
        }
    }

    /** [answerDue] is false when claude went on to something else, so a message it left without an answer needed none. */
    private fun endHistoryTurn(answerDue: Boolean = true) {
        if (current != null) end(historyEnding(answerDue))
    }

    private fun historyEnding(answerDue: Boolean): TurnState {
        val turn = byId.getValue(checkNotNull(current))
        val unanswered = turn.prompt == null && turn.items.all { it is NoticeItem }
        return ending ?: if (unanswered && !answerDue) TurnState.DONE else TurnState.INTERRUPTED
    }

    private fun openWoken(uuid: String, wake: Wake.Message, time: Instant) {
        if (current != uuid) open(uuid, null, time)
        put(uuid, NoticeItem("wake-$uuid", NoticeLevel.WAKE, wake.text))
    }

    /** Takes note of a message written to the process; it becomes a turn when claude starts on it. */
    fun sent(uuid: String, text: String, images: Int, time: Instant) {
        check(unstarted.put(uuid, Prompt.of(text.trim(), List(images) { PromptImage(uuid, it, images, null) }, time)) == null) { "message $uuid was already sent" }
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
                "compact_boundary", "informational", "model_refusal_fallback" -> systemNotice(line, line.required("uuid"), time(line))
                "local_command_output" -> output(UserText.Output(line.required("content")), line.required("uuid"), time(line))
                "session_writes_lost" -> if (line["lost"]?.asJsonArray?.any { it.asString == "transcript" } == true) {
                    addNotice(line.required("uuid"), NoticeLevel.ERROR, "The disk is full: Claude could not save a part of this session", time(line))
                }
                "task_started" -> line.string("description")?.let { taskNames[line.required("task_id")] = it }
                "background_tasks_changed" -> line.objects("tasks").forEach { backgroundTasks += it.required("task_id") }
                "task_notification" -> {
                    // A command claude waited for is told of as well; it wakes nobody.
                    val task = line.required("task_id")
                    if (backgroundTasks.remove(task)) finished += FinishedTask(taskWake(line, taskNames[task]))
                }
                !in KNOWN_SYSTEM -> unknownSystem(subtype, line)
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
        showModelNotices()
    }

    private fun lifecycle(line: JsonObject) {
        val uuid = line.required("command_uuid")
        when (val state = line.required("state")) {
            "queued", "completed" -> {}
            "cancelled" -> unstarted.remove(uuid)
            "started" -> if (uuid !in absorbed) takeUp(uuid, unstarted.remove(uuid) ?: echo?.takeIf { it.first == uuid }?.second, time(line))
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
            merged[id] = turn.id
            edit(turn.id) { it.copy(prompt = turn.prompt + prompt) }
            return
        }
        if (turn != null && turn.id != id) end(TurnState.DONE)
        open(id, prompt, time)
    }

    /** Starts the turn of a message; claude read what it only took note of before. */
    private fun open(id: String, prompt: Prompt?, time: Instant) {
        finished.removeAll { it.noted }
        begin(id, prompt, time)
    }

    /** The uuids of the messages the turn [id] began with, in the order claude read them. */
    fun messagesOf(id: String): List<String> = listOf(id) + merged.filterValues { it == id }.keys

    /** How many of the background tasks claude told of still run. */
    val runningTasks: Int get() = backgroundTasks.size

    /** claude forgot the turn [id] and all after it, and stopped what they left running. */
    fun rewound(id: String): List<ThreadChange> = changes {
        val gone = byId.keys.dropWhile { it != id }.toSet()
        check(gone.isNotEmpty()) { "no turn $id to go back to" }
        byId.keys -= gone
        toolTurns.values.removeAll { it in gone }
        merged.values.removeAll { it in gone }
        if (current in gone) {
            current = null
            ending = null
        }
        stream = null
        echo = null
        finished.clear()
        backgroundTasks.clear()
        modelNotices.clear()
        reset = true
    }

    private fun begin(id: String, prompt: Prompt?, time: Instant) {
        if (compactCommand && prompt != null) {
            compactCommand = false
            if (prompt.text.startsWith("/compact")) compacted = id
        }
        lastTime = time
        ending = null
        resting = false
        current = id
        val known = byId[id]
        byId[id] = known?.copy(state = TurnState.WORKING, ended = null) ?: Turn(id, prompt, TurnState.WORKING, time, null, emptyList())
        dirty += id
    }

    private fun end(state: TurnState) {
        val id = checkNotNull(current) { "no turn to end" }
        dropUnfinished()
        showEnd(id, state)
        current = null
        ending = null
        resting = false
    }

    private fun showEnd(id: String, state: TurnState) = edit(id) { turn ->
        turn.copy(
            state = state,
            ended = lastTime ?: now(),
            items = turn.items.map { if (it is ToolItem && it.state == ToolState.RUNNING) it.copy(state = ToolState.ERROR) else it },
        )
    }

    /** The turn an answer belongs to; one that comes while claude was idle starts a turn without a prompt. */
    private fun turnFor(messageId: String, time: Instant): String {
        if (current == null) {
            begin(messageId, null, time)
            finished.forEachIndexed { i, task -> put(messageId, NoticeItem("wake-$messageId-$i", NoticeLevel.TASK, task.wake.text, task.wake.short)) }
            finished.clear()
        }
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
        // What claude records instead of an answer it was not asked for, as after resuming an interrupted turn.
        if (synthetic && message.objects("content").all { it.string("text") == NO_RESPONSE }) return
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
                // The marks of a changed model and of a compaction, which `system` lines tell of.
                "fallback", "compaction" -> {}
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
        // What this host sent is the user's, whatever it begins with.
        val typed = line.flag("isReplay") && (uuid in unstarted || byId[merged[uuid] ?: uuid]?.prompt != null)
        when (val wake = if (typed) null else wakeOf(line)) {
            is Wake.Message -> {
                if (current == null || current == uuid) openWoken(uuid, wake, time) else absorbed += uuid
                return
            }
            // Only one read in the middle of a turn has a line.
            is Wake.Task -> {
                finished.removeAll { it.wake.taskId == wake.taskId }
                return
            }
            null -> {}
        }
        val content = checkNotNull(line.obj("message")?.get("content")) { "no content in user line $uuid" }
        if (!line.flag("isSynthetic")) reportUnknownBlocks(content)
        when (val text = UserText.ofContent(content, typed)) {
            is UserText.Output -> if (seenLines.add(uuid)) {
                if (line.obj("local_command_run")?.string("command") == "model") modelNotice(text, uuid)?.let { modelNotices += it } else output(text, uuid, time)
                if (current == null) showModelNotices()
            }
            UserText.Interrupted -> if (seenLines.add(uuid)) interrupted(time)
            // The echo of a message (--replay-user-messages) tells the text of one this host did not send.
            is UserText.Typed -> if (line.flag("isReplay")) {
                val prompt = Prompt.of(text.text, promptImages(content, uuid), time)
                echo = uuid to prompt
                val shown = byId[uuid] ?: return
                if (shown.prompt == null) edit(uuid) { it.copy(prompt = prompt) }
                // claude records an alias as the command it stands for, /cost as /usage.
                else if (text.text.startsWith("/") && text.text != shown.prompt.text) edit(uuid) { it.copy(prompt = shown.prompt.copy(text = prompt.text, pastes = prompt.pastes)) }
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
        val result = Result.of(block)
        val state = when {
            denied -> ToolState.DENIED
            block.flag("is_error") -> ToolState.ERROR
            else -> ToolState.DONE
        }
        put(
            toolTurns.getValue(id),
            known.copy(
                state = state,
                result = result.text, truncated = result.truncated, patch = details?.let(::patch), images = result.images,
                changes = if (state == ToolState.DONE && details != null) fileChanges(known.name, known.input, details) else emptyList(),
            ),
        )
        if (toolTurns[id] == current) ending = null
    }

    private fun output(output: UserText.Output, uuid: String, time: Instant) {
        val outside = current == null
        if (output.text.isNotEmpty()) {
            val turn = turnFor(uuid, time)
            // Of a /compact that compacted nothing claude tells no boundary.
            put(turn, if (turn == compacted && byId.getValue(turn).prompt?.text?.startsWith("/compact") == true) NoticeItem(uuid, NoticeLevel.COMPACT, output.text) else TextItem(uuid, output.text, false))
        }
        if (current == null) return
        ending = TurnState.DONE
        // Claude was idle and stays so: no result will end this turn.
        if (outside) end(TurnState.DONE)
    }

    private fun modelNotice(output: UserText.Output, uuid: String): NoticeItem? =
        output.text.replace("`", "").ifEmpty { null }?.let { NoticeItem(uuid, NoticeLevel.INFO, it) }

    private fun showModelNotices() {
        modelNotices.forEach { addNotice(it.id, it.level, it.text, now()) }
        modelNotices.clear()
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
        explainWake(line.obj("origin"))
        if (current != null) end(if (failed) TurnState.FAILED else if (aborted || ending == TurnState.INTERRUPTED) TurnState.INTERRUPTED else TurnState.DONE)
        showModelNotices()
    }

    /** The stream tells of some wakes only here, as of a hook's. */
    private fun explainWake(origin: JsonObject?) {
        val kind = origin?.string("kind") ?: return
        val turn = current?.let(byId::getValue)
        if (turn == null) {
            if (kind == "task-notification") finished.firstOrNull { !it.noted }?.noted = true
            return
        }
        val first = turn.items.firstOrNull()
        if (turn.prompt != null || first is NoticeItem && first.level in setOf(NoticeLevel.WAKE, NoticeLevel.TASK)) return
        val id = "wake-${turn.id}-0"
        val notice = messageWake(origin)?.let { NoticeItem(id, NoticeLevel.WAKE, it.text) } ?: if (kind == "task-notification") NoticeItem(id, NoticeLevel.TASK, UNNAMED_WAKE) else return
        edit(turn.id) { it.copy(items = listOf(notice) + it.items) }
    }

    /** `/clear`: the process goes on in a new session, whose transcript starts with the turn of the command. */
    private fun cleared() {
        val kept = current?.let(byId::getValue)
        byId.clear()
        toolTurns.clear()
        textCounts.clear()
        seenLines.clear()
        merged.clear()
        finished.clear()
        absorbed.clear()
        modelNotices.clear()
        compacted = null
        compactCommand = false
        if (kept != null) byId[kept.id] = kept.copy(items = emptyList())
        reset = true
    }

    private fun systemNotice(line: JsonObject, uuid: String, time: Instant) {
        if (line.string("subtype") == "compact_boundary") {
            // After /compact the command's own output says so.
            val metadata = line.obj("compactMetadata") ?: line.obj("compact_metadata")
            val manual = metadata?.string("trigger") == "manual"
            if (!manual) addNotice(uuid, NoticeLevel.COMPACT, "Conversation compacted", time)
            compacted = current ?: byId.keys.lastOrNull()
            compactCommand = manual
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

    private fun reportUnknownBlocks(content: JsonElement) {
        if (!content.isJsonArray) return
        for (block in content.asJsonArray.map { it.asJsonObject }) block.required("type").let { if (it !in USER_BLOCKS) unknown("content/$it", block) }
    }

    private fun unknownSystem(subtype: String, line: JsonObject) {
        if (reportedKinds.add("system/$subtype")) onProblem("unknown claude stream message system/$subtype", UnknownNews(line.toString().take(500)))
    }

    /** A kind this build does not know, as a new claude brings, is told once and shows nothing: it may be a part of the conversation. */
    private fun unknown(kind: String, line: JsonObject) {
        if (reportedKinds.add(kind)) onProblem("unknown claude stream message $kind", IllegalStateException(line.toString().take(500)))
    }

    private fun time(line: JsonObject): Instant = (line.string("timestamp") ?: line.string("written_at"))?.let(Instant::parse) ?: now()

    private fun textId(message: String, number: Int) = "$message:$number"

    /** A tool's result as a [ToolItem] has it. */
    private class Result(val text: String, val truncated: Boolean, val images: List<Int?>) {
        companion object {
            fun of(block: JsonObject): Result {
                val content = block["content"] ?: return cut("")
                if (content.isJsonPrimitive) return cut(content.asString)
                if (!content.isJsonArray) return cut("[${content.asJsonObject.string("type")}]")
                val text = StringBuilder()
                val images = ArrayList<Int>()
                content.asJsonArray.map { it.asJsonObject }.forEachIndexed { i, part ->
                    if (i > 0) text.append('\n')
                    when (val type = part.required("type")) {
                        "text" -> text.append(part.required("text"))
                        "tool_reference" -> text.append("[tool ${part.string("tool_name")}]")
                        "image" -> {
                            images += text.length
                            text.append(RESULT_IMAGE)
                        }
                        else -> text.append("[$type]")
                    }
                }
                return cut(text.toString(), images)
            }

            private fun cut(text: String, images: List<Int> = emptyList()): Result {
                // No half of an image's mark is left.
                val end = images.firstOrNull { it < MAX_RESULT_CHARS && it + RESULT_IMAGE.length > MAX_RESULT_CHARS } ?: MAX_RESULT_CHARS
                return Result(text.take(end), text.length > end, images.map { at -> at.takeIf { it < end } })
            }
        }
    }

    companion object {
        private const val SYNTHETIC = "<synthetic>"
        private const val NO_RESPONSE = "No response requested."
        private val MODEL_COMMAND = Regex("/model( .*)?")
        private val HISTORY_TYPES = listOf("user", "assistant", "system", "attachment").map { "\"type\":\"$it\"" }

        /** Stream messages with nothing for the thread; the `control_` ones are the process's. */
        private val KNOWN_TYPES = setOf(
            "control_request", "control_response", "control_cancel_request", "keep_alive", "rate_limit_event", "tool_progress",
            "tool_use_summary", "auth_status", "prompt_suggestion", "active_goal",
        )
        private val USER_BLOCKS = setOf("text", "image", "tool_result")

        /** The last two rows are those of the transcript alone. */
        private val KNOWN_SYSTEM = setOf(
            "init", "status", "thinking_tokens", "commands_changed", "hook_started", "hook_progress", "hook_response", "task_progress",
            "task_updated", "api_retry", "session_state_changed", "session_title_changed", "files_persisted",
            "vcs_state_changed", "task_list_status", "shell_cwd", "per_turn_effort_changed", "permission_check_status", "permission_denied", "memory_recall", "notification",
            "model_refusal_no_fallback", "control_request_progress", "elicitation_complete", "plugin_install", "worker_shutting_down", "mirror_error",
            "stop_hook_summary", "turn_duration", "local_command", "away_summary",
            "api_error", "agents_killed", "scheduled_task_fire", "voice_call_talk",
        )

        /**
         * Whether a tool with an error for a result was kept from running, by [kind] of refusal. claude calls one stopped while it
         * ran refused by the user as well, and `interrupted` is one whose process ended.
         */
        private fun denial(kind: String?, callEnded: String?) = kind != null && kind != "interrupted" && callEnded != "stopped_during_run"

        internal fun toolSummary(input: JsonObject): String =
            TranscriptFeed.summarizeToolInput(input) ?: input.objects("questions").firstOrNull()?.string("question").orEmpty()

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
