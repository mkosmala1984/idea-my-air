package dev.myair.sessionview

import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import dev.myair.store.failOnProblem
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionThreadTest {
    @TempDir lateinit var dir: Path

    private fun thread() = SessionThread(::failOnProblem)

    private fun live(name: String) = thread().also { Recording(name).play(it) }.turns

    private fun history(name: String) = thread().also { it.load(Recording(name).transcript) }.turns

    /** A live turn begins when claude says so, a transcript's when its line was written: some milliseconds apart. */
    private fun List<Turn>.withoutTimes() = map { it.copy(prompt = it.prompt?.copy(time = Instant.EPOCH), started = Instant.EPOCH, ended = it.ended?.let { Instant.EPOCH }) }

    @ParameterizedTest @MethodSource("recordings")
    fun `the thread watched live is the one the transcript gives`(name: String) = assertEquals(history(name).withoutTimes(), live(name).withoutTimes())

    @ParameterizedTest @MethodSource("recordings")
    fun `an answer has the same time live and from the transcript`(name: String) {
        for ((read, seen) in history(name) zip live(name)) assertTrue(Duration.between(read.ended!!, seen.ended!!).abs() < Duration.ofSeconds(2), "${read.id}: ${read.ended} and ${seen.ended}")
    }

    @ParameterizedTest @MethodSource("recordings")
    fun `events the transcript already held add nothing`(name: String) {
        // After /clear the stream tells of two sessions and the transcript holds the second.
        val thread = thread()
        val history = thread.load(Recording(name).transcript).turns
        Recording(name).play(thread)
        assertEquals(history.withoutTimes(), thread.turns.withoutTimes())
    }

    @ParameterizedTest @MethodSource("recordings")
    fun `a page that applies every change shows the thread`(name: String) {
        val thread = thread()
        val page = LinkedHashMap<String, Turn>()
        Recording(name).play(thread) { changes ->
            for (change in changes) when (change) {
                is ThreadChange.Reset -> { page.clear(); change.turns.associateByTo(page) { it.id } }
                is ThreadChange.TurnChanged -> page[change.turn.id] = change.turn
                is ThreadChange.Delta -> {
                    val turn = page.getValue(change.turn)
                    page[change.turn] = turn.copy(items = turn.items.map { if (it.id == change.item) (it as TextItem).copy(markdown = it.markdown + change.text) else it })
                }
            }
            assertEquals(thread.turns, page.values.toList())
        }
    }

    @Test fun `text grows while claude writes it`() {
        val thread = thread()
        val seen = mutableListOf<TextItem>()
        val deltas = mutableListOf<ThreadChange.Delta>()
        Recording("mid-turn").play(thread) { changes ->
            thread.turns.lastOrNull()?.items?.filterIsInstance<TextItem>()?.lastOrNull()?.let(seen::add)
            deltas += changes.filterIsInstance<ThreadChange.Delta>()
        }
        val poem = seen.filter { it.markdown.startsWith("Rain") && it.streaming }.map { it.markdown }.distinct()
        assertTrue(poem.size > 2, "$poem")
        poem.zipWithNext().forEach { (before, after) -> assertTrue(after.startsWith(before)) }
        assertTrue(deltas.isNotEmpty())
    }

    @Test fun `a tool shows its input, result, patch and how it ended`() {
        val turns = history("permissions")
        val tools = turns.flatMap { it.items }.filterIsInstance<ToolItem>()
        val edit = tools.first { it.name == "Edit" }
        assertEquals("beta", edit.input.string("old_string"))
        assertEquals("C:\\work\\notes.txt", edit.summary)
        assertEquals(Patch("C:\\work\\notes.txt", listOf(Hunk(1, 1, listOf(" alpha", "-beta", "+delta", " gamma")))), edit.patch)
        assertContains(assertNotNull(edit.result), "updated successfully")
        val denied = tools.first { it.summary == "mkdir denied-dir" }
        assertEquals(ToolState.DENIED to "Not now, thanks", denied.state to denied.result)
        assertEquals(ToolState.ERROR, tools.first { it.name == "Read" && it.summary.endsWith("missing.txt") }.state)
        val question = tools.first { it.name == "AskUserQuestion" }
        assertEquals(ToolState.DONE to question.input.objects("questions").first().string("question"), question.state to question.summary)
        val interrupted = turns.first { it.prompt?.text == "Run `mkdir other-dir` with the Bash tool." }
        assertEquals(TurnState.INTERRUPTED, interrupted.state)
        assertEquals(ToolState.DENIED, interrupted.items.filterIsInstance<ToolItem>().single().state)
        assertEquals("Which color do I like? One word.", turns.last().prompt?.text)
    }

    @Test fun `a tool stopped while it ran is an error, not a refusal`() {
        val transcript = Recording("permissions").transcript.toFile().readText()
        val file = dir.resolve("t.jsonl").apply { writeText(transcript.replace("stopped_before_run", "stopped_during_run")) }
        assertEquals(ToolState.ERROR, thread().load(file).turns.flatMap { it.items }.filterIsInstance<ToolItem>().first { it.summary == "mkdir other-dir" }.state)
    }

    @Test fun `a tool is shown while claude still writes its input, and while it runs`() {
        val thread = thread()
        val states = mutableListOf<Pair<ToolState, Boolean>>()
        Recording("mid-turn").play(thread) {
            thread.turns.firstOrNull()?.items?.filterIsInstance<ToolItem>()?.firstOrNull()?.let { states += it.state to (it.input.size() > 0) }
        }
        assertEquals(listOf(ToolState.RUNNING to false, ToolState.RUNNING to true, ToolState.DONE to true), states.distinct())
    }

    @Test fun `a message sent while a tool ran is a turn from where claude read it`() {
        val thread = thread()
        val recording = Recording("mid-turn")
        var waited = false
        recording.play(thread, until = { it.string("type") == "result" }) {
            if (thread.queued.values.any { it.text.startsWith("Also add") }) {
                waited = true
                assertEquals(1, thread.turns.size)
            }
        }
        assertTrue(waited)
        assertEquals(listOf("Run `sleep 6`", "Also add the "), thread.turns.map { it.prompt!!.text.take(13) })
        assertEquals(listOf(TurnState.DONE, TurnState.DONE), thread.turns.map { it.state })
        assertIs<ToolItem>(thread.turns[0].items.single())
        assertEquals("finished banana", (thread.turns[1].items.single() as TextItem).markdown)
        assertFalse(thread.working)
        assertTrue(thread.queued.isEmpty())
    }

    @Test fun `messages claude took up together are one turn`() {
        val turns = live("queued")
        assertEquals("Now say only one.\nNow say only two.", turns[1].prompt?.text)
        assertEquals(listOf(TurnState.DONE, TurnState.DONE, TurnState.INTERRUPTED, TurnState.DONE), turns.map { it.state })
        assertEquals("Now say only three.", turns[3].prompt?.text)
    }

    @Test fun `after clear only the new session is shown`() {
        val turns = live("clear")
        assertEquals("/clear", turns.first().prompt?.text)
        assertFalse(turns.any { "kiwi" in it.prompt?.text.orEmpty() })
        val context = turns.first { it.prompt?.text == "/context" }
        assertContains((context.items.single() as TextItem).markdown, "## Context Usage")
        assertFalse(turns.any { turn -> turn.items.any { it is TextItem && "continued from a previous" in it.markdown } })
    }

    @Test fun `a turn a finished background task started has no prompt`() {
        val woken = live("background")[1]
        assertNull(woken.prompt)
        assertEquals(TurnState.DONE, woken.state)
        assertEquals("Background task finished: Run sleep 5 then echo tick in background", (woken.items.first() as NoticeItem).text)
        assertIs<TextItem>(woken.items.last())
    }

    /** The notices of every turn without a prompt; "-" is a turn with one, which has none. */
    private fun wakes(turns: List<Turn>) = turns.map { turn ->
        if (turn.prompt != null) "-".also { assertFalse(turn.items.any { it.id.startsWith("wake-") }) }
        else turn.items.takeWhile { it is NoticeItem }.joinToString("; ") { (it as NoticeItem).text }
    }

    @Test fun `a turn nobody prompted says what woke claude`() {
        val expected = mapOf(
            "peer-idle" to listOf("-", "Message from session \"Other work\""),
            "task-while-writing" to listOf("-", "Background task finished: job one; Background task finished: job two"),
            "task-and-prompt" to listOf("-", "-", "Background task finished: job one"),
            "agent-reports" to listOf("-", "Message from subagent \"general-purpose\"", "Message from subagent \"general-purpose\""),
            "hook-wake" to listOf("-", UNNAMED_WAKE),
        )
        for ((name, wakes) in expected) {
            assertEquals(wakes, wakes(live(name)), "$name live")
            assertEquals(wakes, wakes(history(name)), "$name from the transcript")
        }
    }

    @Test fun `a task that ended is told apart from a message, and a long command has a short name`() {
        fun first(name: String, turn: Int) = listOf(live(name), history(name)).map { it[turn].items.first() as NoticeItem }
        assertEquals(setOf(NoticeLevel.WAKE to null), first("peer-idle", 1).map { it.level to it.short }.toSet())
        assertEquals(setOf(NoticeLevel.TASK to null), (first("task-and-prompt", 2) + first("hook-wake", 1)).map { it.level to it.short }.toSet())
        val file = dir.resolve("t.jsonl")
        val command = "cd E:/dev/a &amp;&amp; env -u A ./gradlew test &gt; log 2&gt;&amp;1"
        val lines = Recording("task-and-prompt").transcript.toFile().readText().replace("\\\"job one\\\"", "\\\"$command\\\"")
        val notice = thread().load(file.apply { writeText(lines) }).turns[2].items.first() as NoticeItem
        assertEquals("Background task finished: cd E:/dev/a && env -u A ./gradlew test > log 2>&1", notice.text)
        assertEquals("Background task finished: ./gradlew test", notice.short)
    }

    @ParameterizedTest @ValueSource(strings = ["peer-mid-turn", "task-mid-turn"])
    fun `what claude reads in the middle of a turn starts none`(name: String) = assertTrue(wakes(live(name)).all { it == "-" })

    @Test fun `a turn after a usage limit says it was continued`() {
        val file = dir.resolve("t.jsonl")
        val lines = Recording("peer-idle").transcript.toFile().readText().replace(Regex("\"origin\":\\{\"kind\":\"peer\"[^}]*}"), "\"origin\":{\"kind\":\"auto-continuation\"}")
        assertEquals(listOf("-", "Continued after the usage limit reset"), wakes(thread().load(file.apply { writeText(lines) }).turns))
    }

    @Test fun `a rewound message is gone with its answer`() {
        assertContains(Recording("rewound").transcript.toFile().readText(), "banana")
        val turns = history("rewound")
        assertEquals(listOf("Remember the word apple. Answer only: ok one.", "Which fruits did I tell you to remember? Names only."), turns.map { it.prompt?.text })
        assertEquals(listOf("ok one", "apple"), turns.map { (it.items.single() as TextItem).markdown })
    }

    private var lineNumber = 0

    private fun line(uuid: String, parent: String?, text: String, more: String = "") =
        """{"type":"user","uuid":"$uuid","parentUuid":${parent?.let { "\"$it\"" }},"timestamp":"2026-12-24T10:00:${10 + lineNumber++}Z","message":{"role":"user","content":"$text"}$more}"""

    private fun boundary(uuid: String, logicalParent: String) =
        """{"type":"system","subtype":"compact_boundary","uuid":"$uuid","parentUuid":null,"logicalParentUuid":"$logicalParent","timestamp":"2026-12-24T10:00:${10 + lineNumber++}Z","compactMetadata":{"trigger":"manual"}}"""

    private fun prompts(vararg lines: String) =
        thread().load(dir.resolve("t.jsonl").apply { writeText(lines.joinToString("\n", postfix = "\n")) }).turns.map { it.prompt?.text }

    @Test fun `a compaction hides nothing said before it, and a rewind behind it takes it back`() {
        val before = arrayOf(line("a", null, "one"), line("b", "a", "two"), boundary("c", "b"), line("d", "c", "three"))
        assertEquals(listOf("one", "two", "three"), prompts(*before))
        assertEquals(listOf("one", "four"), prompts(*before, line("e", "a", "four")))
        // Part of the talk was kept, and the boundary names a line written after it.
        assertEquals(listOf("one", "two", "three"), prompts(line("a", null, "one"), line("b", "a", "two"), boundary("c", "d"), line("d", "c", "three")))
    }

    private fun rewound(leaf: String?, cut: String) =
        """{"type":"last-prompt","lastPrompt":"x","leafUuid":${leaf?.let { "\"$it\"" }},"explicit":true,"rewound":true,"cutUuid":"$cut","sessionId":"s"}"""

    @Test fun `a rewind nobody has written after yet has taken the messages out, also the first one`() {
        val before = arrayOf(line("a", null, "one"), line("b", "a", "two"), line("c", "b", "three"))
        assertEquals(listOf("one"), prompts(*before, rewound("a", "b")))
        assertEquals(emptyList(), prompts(*before, rewound(null, "a")))
        assertEquals(listOf("one", "four"), prompts(*before, rewound("a", "b"), line("d", "a", "four")))
        assertEquals(listOf("one", "two"), prompts(*before, """{"type":"last-prompt","lastPrompt":"x","leafUuid":"c","sessionId":"s"}""", line("d", "b", "/clear").replace("/clear", "<local-command-caveat>x</local-command-caveat>")))
    }

    @Test fun `a session begun from a point of another shows it up to there`() {
        val file = dir.resolve("s.jsonl").apply { writeText(listOf(line("a", null, "one"), line("b", "a", "two"), line("c", "b", "three")).joinToString("\n", postfix = "\n")) }
        assertEquals(listOf("one", "two"), thread().apply { load(file, upTo = "b") }.turns.map { it.prompt?.text })
        org.junit.jupiter.api.assertThrows<IllegalStateException> { thread().load(file, upTo = "gone") }
    }

    @Test fun `going back takes the turn and all after it out, and the thread goes on`() {
        val thread = thread()
        Recording("queued").play(thread)
        val turns = thread.turns
        assertTrue(turns.size > 1 && turns.last().items.isNotEmpty(), "a recording with a second turn")
        val change = assertIs<ThreadChange.Reset>(thread.rewound(turns[1].id).single())
        assertEquals(turns.take(1), change.turns)
        assertFalse(thread.working)
        thread.sent("new", "Again", 0, Instant.EPOCH)
        thread.event(JsonParser.parseString("""{"type":"command_lifecycle","command_uuid":"new","state":"started"}""").asJsonObject)
        assertEquals(listOf(turns[0].prompt?.text, "Again"), thread.turns.map { it.prompt?.text })
    }

    @Test fun `going back while claude works on a tool forgets the tool with its turn`() {
        val thread = thread()
        fun event(json: String) = thread.event(JsonParser.parseString(json).asJsonObject)
        thread.sent("u", "Do it", 0, Instant.EPOCH)
        event("""{"type":"command_lifecycle","command_uuid":"u","state":"started"}""")
        event("""{"type":"assistant","uuid":"l","message":{"id":"m","content":[{"type":"tool_use","id":"t","name":"Bash","input":{}}]}}""")
        assertTrue(thread.working)
        assertEquals(emptyList(), assertIs<ThreadChange.Reset>(thread.rewound("u").single()).turns)
        assertFalse(thread.working)
    }

    @Test fun `the last turn a compaction covers is known, the command itself among them`() {
        val thread = thread()
        val command = line("e", "d", "<command-name>/compact</command-name>")
        thread.load(dir.resolve("t.jsonl").apply { writeText(listOf(line("a", null, "one"), line("b", "a", "two"), boundary("c", "b"), line("d", "c", "sum", ""","isCompactSummary":true"""), command, line("f", "e", "three")).joinToString("\n", postfix = "\n")) })
        assertEquals("e", thread.compacted)
        val automatic = thread()
        automatic.load(dir.resolve("u.jsonl").apply { writeText(listOf(line("a", null, "one"), line("b", "a", "two"), boundary("c", "b").replace("manual", "auto"), line("f", "c", "three")).joinToString("\n", postfix = "\n")) })
        assertEquals("b", automatic.compacted)
        assertEquals(listOf(NoticeLevel.COMPACT), automatic.turns[1].items.map { (it as NoticeItem).level })
    }

    @Test fun `a compaction the user asked for is marked in the turn of the command, and one that did nothing is not`() {
        val turns = history("compact")
        assertEquals(listOf("Say only: one", "/compact", "Say only: two"), turns.map { it.prompt?.text })
        assertEquals(listOf("Compacted" to NoticeLevel.COMPACT), turns[1].items.map { (it as NoticeItem).text to it.level })
        val nothing = thread()
        nothing.load(dir.resolve("n.jsonl").apply { writeText(listOf(line("a", null, "one"), line("b", "a", "<command-name>/compact</command-name>"), line("c", "b", "<local-command-stdout>Not enough messages to compact.</local-command-stdout>")).joinToString("\n", postfix = "\n")) })
        assertIs<TextItem>(nothing.turns.last().items.single())
    }

    @Test fun `parallel tools stay whole though only one of them leads on`() {
        val tools = history("task-while-writing").first().items.filterIsInstance<ToolItem>()
        assertEquals(listOf(ToolState.DONE, ToolState.DONE), tools.map { it.state })
    }

    @Test fun `a transcript whose tree is broken is reported and shown whole`() {
        val problems = mutableListOf<String>()
        val file = dir.resolve("t.jsonl").apply { writeText(line("a", null, "one") + "\n" + line("b", "lost", "two") + "\n") }
        assertEquals(2, SessionThread({ problem, _ -> problems += problem }).load(file).turns.size)
        assertEquals(1, problems.size)
    }

    private fun notices(turn: Turn) = turn.items.filterIsInstance<NoticeItem>().map { it.text }

    @Test fun `changing model, effort or mode of an idle claude starts no work`() {
        val thread = thread()
        val replies = Recording("settings-idle").outputs().count { it.string("type") == "control_response" }
        assertTrue(replies > 12, "$replies")
        var idle = true
        Recording("settings-idle").play(thread, until = { line ->
            when (line.string("type")) {
                "command_lifecycle" -> if (line.string("state") == "started") idle = false
                "result" -> idle = true
            }
            assertEquals(!idle, thread.working, line.toString().take(200))
            false
        })
        for (turns in listOf(thread.turns, history("settings-idle"))) {
            assertEquals(listOf("Say only: one.", "Say only: two."), turns.map { it.prompt?.text })
            assertEquals(listOf("Set model to sonnet (claude-sonnet-5-6)", "Set model to haiku (claude-haiku-5-5)"), notices(turns[0]))
            assertEquals(emptyList(), notices(turns[1]))
        }
    }

    @Test fun `a model changed while claude works is told after the turn, which goes on`() {
        val thread = thread()
        Recording("settings-working").play(thread, until = { "local_command_run" in it.toString() })
        assertTrue(thread.working)
        for (turns in listOf(live("settings-working"), history("settings-working"))) {
            assertEquals(listOf("Run `sleep 6", "Say only: th"), turns.map { it.prompt!!.text.take(12) })
            assertEquals(listOf(true, false, true, true), turns[0].items.map { it !is TextItem })
            assertEquals(listOf("Set model to claude-haiku-4-5-20251001", "Set model to haiku (claude-haiku-5-5)"), notices(turns[0]))
        }
    }

    @Test fun `a command answered without the model is a finished turn with its output`() {
        for (turns in listOf(live("commands"), history("commands"))) {
            val outputs = turns.filter { it.prompt!!.text.startsWith("/") }.associate { it.prompt!!.text to (it.items.single() as TextItem).markdown }
            assertContains(outputs.getValue("/context"), "## Context Usage")
            assertContains(outputs.getValue("/model sonnet"), "Set model to")
            assertContains(outputs.getValue("/effort low"), "Set effort level to low")
            assertTrue(turns.all { it.state == TurnState.DONE })
        }
    }

    @Test fun `output of an idle claude is shown and leaves it idle`() {
        val thread = thread()
        fun event(json: String) = thread.event(JsonParser.parseString(json).asJsonObject)
        event("""{"type":"user","uuid":"u","isReplay":true,"message":{"role":"user","content":"<local-command-stdout>Done so</local-command-stdout>"}}""")
        event("""{"type":"assistant","uuid":"a","message":{"id":"m","model":"<synthetic>","content":[{"type":"text","text":"No response requested."}]}}""")
        assertFalse(thread.working)
        assertEquals(listOf(TurnState.DONE to "Done so"), thread.turns.map { it.state to (it.items.single() as TextItem).markdown })
    }

    @Test fun `images count and need no text`() = assertEquals(listOf(1 to false, 1 to true), live("image").map { it.prompt!!.images.size to it.prompt!!.text.isEmpty() })

    @Test fun `an API error fails the turn`() {
        val turn = live("api-error").single()
        assertEquals(TurnState.FAILED, turn.state)
        assertEquals(NoticeLevel.ERROR, (turn.items.single() as NoticeItem).level)
    }

    @Test fun `what a subagent does stays in its tool`() {
        val tools = live("subagent").first().items.filterIsInstance<ToolItem>()
        assertEquals(listOf("Agent"), tools.map { it.name })
    }

    @Test fun `a message broken off before it was read whole leaves nothing`() {
        val thread = thread()
        fun event(json: String) = thread.event(JsonParser.parseString(json).asJsonObject)
        fun stream(json: String) = event("""{"type":"stream_event","parent_tool_use_id":null,"event":$json}""")
        thread.sent("u1", "hi", 0, Instant.EPOCH)
        event("""{"type":"command_lifecycle","command_uuid":"u1","state":"started"}""")
        stream("""{"type":"message_start","message":{"id":"m1"}}""")
        stream("""{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""")
        stream("""{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hal"}}""")
        assertEquals("Hal", (thread.turns.single().items.single() as TextItem).markdown)
        stream("""{"type":"message_start","message":{"id":"m2"}}""")
        assertEquals(emptyList(), thread.turns.single().items)
    }

    @Test fun `a transcript whose claude was killed in the middle ends interrupted`() {
        val lines = Recording("permissions").transcript.toFile().readLines()
        val file = dir.resolve("t.jsonl").apply { writeText(lines.take(lines.indexOfFirst { "\"tool_use\"" in it } + 1).joinToString("\n", postfix = "\n")) }
        val turn = thread().load(file).turns.single()
        assertEquals(TurnState.INTERRUPTED, turn.state)
        assertEquals(ToolState.ERROR, (turn.items.single() as ToolItem).state)
    }

    @Test fun `a damaged line is reported and the others are read`() {
        val problems = mutableListOf<String>()
        val file = dir.resolve("t.jsonl").apply { writeText("{\"type\":\"user\",broken\n" + Recording("image").transcript.toFile().readText()) }
        val turns = SessionThread({ problem, _ -> problems += problem }).load(file).turns
        assertEquals(2 to 1, turns.size to problems.size)
    }

    @Test fun `a message kind this build does not know is reported once`() {
        val problems = mutableListOf<String>()
        val thread = SessionThread({ problem, _ -> problems += problem })
        repeat(2) { assertEquals(emptyList(), thread.event(JsonParser.parseString("""{"type":"brand_new"}""").asJsonObject)) }
        assertEquals(listOf("unknown claude stream message brand_new"), problems)
    }

    private fun problemsOf(read: (SessionThread) -> Unit): List<Pair<String, Boolean>> {
        val problems = mutableListOf<Pair<String, Boolean>>()
        read(SessionThread({ problem, cause -> problems += problem.substringAfterLast(' ') to (cause is UnknownNews) }))
        return problems
    }

    private fun SessionThread.eventOf(json: String) = event(JsonParser.parseString(json).asJsonObject)

    @Test fun `news of claude's own nobody knows are no lost part of the conversation`() {
        val live = problemsOf { thread -> repeat(2) { thread.eventOf("""{"type":"system","subtype":"brand_new","uuid":"u"}""") } }
        val file = dir.resolve("t.jsonl").apply { writeText("""{"type":"system","subtype":"brand_new","uuid":"u","parentUuid":null,"timestamp":"2026-12-24T10:00:00Z"}""" + "\n") }
        assertEquals(listOf("system/brand_new" to true), live)
        assertEquals(live, problemsOf { it.load(file) })
    }

    @Test fun `a permission check of a tool changes nothing and is no problem`() {
        val check = """{"type":"system","subtype":"permission_check_status","tool_use_id":"toolu_1","status":"checking","uuid":"u","session_id":"s"}"""
        assertEquals(emptyList(), problemsOf { thread -> assertEquals(emptyList(), thread.eventOf(check)) })
    }

    @Test fun `what may be something said is a lost part of the conversation`() {
        val assistant = """{"type":"assistant","uuid":"a","timestamp":"2026-12-24T10:00:00Z","message":{"id":"m","content":[{"type":"hologram"}]}"""
        val user = """{"type":"user","uuid":"b","timestamp":"2026-12-24T10:00:00Z","message":{"role":"user","content":[{"type":"text","text":"see"},{"type":"document"}]}"""
        val bystander = """{"type":"bystander","uuid":"c","timestamp":"2026-12-24T10:00:00Z","message":{"role":"bystander","content":"hi"}"""
        assertEquals(
            listOf("content/hologram" to false, "content/document" to false, "bystander" to false),
            problemsOf { thread -> listOf(assistant, user, bystander).forEach { thread.eventOf("$it}") } },
        )
        val file = dir.resolve("t.jsonl").apply { writeText("$assistant,\"parentUuid\":null}\n$user,\"parentUuid\":\"a\"}\n$bystander,\"parentUuid\":\"b\"}\n") }
        assertEquals(listOf("content/hologram" to false, "content/document" to false, "line/bystander" to false), problemsOf { it.load(file) })
    }

    @Test fun `a file claude read into the talk by itself is no lost part of it`() {
        val read = """{"type":"user","uuid":"d","isSynthetic":true,"timestamp":"2026-12-24T10:00:00Z","message":{"role":"user","content":[{"type":"document"}]}}"""
        assertEquals(emptyList(), problemsOf { it.eventOf(read) })
    }

    @Test fun `another model that answers after a refusal is told`() {
        val line = """{"type":"system","subtype":"model_refusal_fallback","uuid":"r","parentUuid":null,"timestamp":"2026-12-24T10:00:00Z","content":"Opus 4.8 is answering instead"}"""
        val live = thread().apply { eventOf(line) }.turns
        assertEquals(listOf("Opus 4.8 is answering instead"), notices(live.single()))
        assertEquals(notices(live.single()), notices(thread().load(dir.resolve("t.jsonl").apply { writeText(line + "\n") }).turns.single()))
    }

    @Test fun `lines claude could not save are told, other lost writes are not`() {
        fun lost(what: String) = thread().apply { eventOf("""{"type":"system","subtype":"session_writes_lost","uuid":"l","error_code":"ENOSPC","lost":["$what"]}""") }.turns
        assertEquals(NoticeLevel.ERROR, (lost("transcript").single().items.single() as NoticeItem).level)
        assertEquals(emptyList(), lost("global_config"))
    }

    @Test fun `output of a command told as a system message is shown`() {
        val turn = thread().apply { eventOf("""{"type":"system","subtype":"local_command_output","uuid":"o","content":"All well"}""") }.turns.single()
        assertEquals(TurnState.DONE to "All well", turn.state to (turn.items.single() as TextItem).markdown)
    }

    @Test fun `a process that ends by itself fails the running turn and says why`() {
        val thread = thread()
        Recording("mid-turn").play(thread, until = { it.string("type") == "assistant" })
        thread.processEnded("end", "it crashed")
        val turn = thread.turns.last()
        assertEquals(TurnState.FAILED, turn.state)
        assertEquals("it crashed", (turn.items.last() as NoticeItem).text)
    }

    @Test fun `the page gets the turn as the contract says`() {
        val time = Instant.parse("2026-12-24T10:00:00Z")
        val long = "x".repeat(MAX_RESULT_CHARS)
        val turn = Turn(
            "t", Prompt("hi", listOf(PromptImage("t", 0, 2, 5), PromptImage("t", 1, 2, null)), time, listOf(Paste(1, 2))), TurnState.WORKING, time, null,
            listOf(
                TextItem("a", "**b**", true),
                ToolItem("c", "Edit", "f", ToolState.DONE, json("k" to 1), long, true, Patch("f", listOf(Hunk(3, 4, listOf(" a", "+b"))))),
                ToolItem("d", "Bash", "", ToolState.RUNNING, json()),
                NoticeItem("e", NoticeLevel.INFO, "n"),
            ),
        )
        val expected = """{"type":"turn","turn":{"id":"t","prompt":{"text":"hi","images":[5,null],"time":"2026-12-24T10:00:00Z","pastes":[{"from":1,"to":2}]},"state":"working",
            "started":"2026-12-24T10:00:00Z","ended":null,"items":[
            {"kind":"text","id":"a","markdown":"**b**","streaming":true},
            {"kind":"tool","id":"c","name":"Edit","summary":"f","state":"done","input":{"k":1},"result":"$long","truncated":true,"images":[],
             "patch":{"file":"f","hunks":[{"oldStart":3,"newStart":4,"lines":[" a","+b"]}]}},
            {"kind":"tool","id":"d","name":"Bash","summary":"","state":"running","input":{},"result":null,"truncated":false,"patch":null,"images":[]},
            {"kind":"notice","id":"e","level":"info","text":"n","short":null}],"changes":null}}"""
        val sent = pageMessage(ThreadChange.TurnChanged(turn), dark = true, look = json("fontSize" to 13), dir).toString()
        assertEquals(JsonParser.parseString(expected), JsonParser.parseString(sent))
        assertEquals("""{"type":"reset","turns":[],"dark":true,"look":{"fontSize":13}}""", pageMessage(ThreadChange.Reset(emptyList()), true, json("fontSize" to 13), dir).toString())
        assertEquals("""{"type":"delta","turn":"t","item":"a","text":"<b>"}""", pageMessage(ThreadChange.Delta("t", "a", "<b>"), true, json(), dir).toString())
    }

    @Test fun `a message that begins like words of claude's own is shown, live and after reopening`() {
        val log = listOf("[Request interrupted by user] was in my log", "<local-command-stdout>x</local-command-stdout> what is it?", "<task-notification> <status>completed</status>?")
        val time = "2026-12-25T07:36:55.697Z"
        val lines = log.flatMapIndexed { i, text ->
            val message = """"message":{"role":"user","content":${JsonPrimitive(text)}}"""
            listOf(
                """{"type":"user","uuid":"u$i","timestamp":"$time","promptSource":"sdk",$message}""",
                """{"type":"assistant","uuid":"a$i","timestamp":"$time","message":{"id":"m$i","role":"assistant","stop_reason":"end_turn","content":[{"type":"text","text":"Yes"}]}}""",
            )
        }
        val read = thread().load(dir.resolve("t.jsonl").apply { writeText(lines.joinToString("\n", postfix = "\n")) }).turns
        assertEquals(log.map { it to TurnState.DONE }, read.map { it.prompt?.text to it.state })

        val thread = thread()
        log.forEachIndexed { i, text ->
            thread.sent("u$i", text, 0, Instant.parse(time))
            thread.event(JsonParser.parseString("""{"type":"command_lifecycle","command_uuid":"u$i","state":"started"}""").asJsonObject)
            thread.event(JsonParser.parseString("""{"type":"user","uuid":"u$i","isReplay":true,"message":{"role":"user","content":${JsonPrimitive(text)}}}""").asJsonObject)
            thread.event(JsonParser.parseString("""{"type":"result","uuid":"r$i","subtype":"success","result":"Yes"}""").asJsonObject)
        }
        assertEquals(log.map { it to TurnState.DONE }, thread.turns.map { it.prompt?.text to it.state })
    }

    @Test fun `messages read as one keep the places of what was pasted`() {
        val time = Instant.EPOCH
        val pasted = Prompt.of("see\n\n<pasted_content id=\"1a2b\">\nlog\n</pasted_content id=\"1a2b\">", listOf(PromptImage("u", 0, 1, null)), time)
        val both = pasted + pasted
        assertEquals("see\n\nlog\nsee\n\nlog", both.text)
        assertEquals(listOf("log", "log"), both.pastes.map { both.text.substring(it.from, it.to) })
        assertEquals(2, both.images.size)
    }

    @Test fun `a long result is cut`() {
        val text = "y".repeat(MAX_RESULT_CHARS + 1)
        val transcript = Recording("permissions").transcript.toFile().readText().replace("Not now, thanks\",\"is_error", "$text\",\"is_error")
        val tool = thread().load(dir.resolve("t.jsonl").apply { writeText(transcript) }).turns.flatMap { it.items }.filterIsInstance<ToolItem>().first { it.truncated }
        assertEquals(MAX_RESULT_CHARS, tool.result!!.length)
    }

    companion object {
        @JvmStatic fun recordings() = Recording.NAMES
    }
}
