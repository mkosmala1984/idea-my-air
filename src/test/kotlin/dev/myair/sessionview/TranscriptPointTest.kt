package dev.myair.sessionview

import dev.myair.store.failOnProblem
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TranscriptPointTest {
    @TempDir lateinit var dir: Path
    private var minute = 10

    private fun line(type: String, uuid: String, parent: String?, more: String) =
        """{"type":"$type","uuid":"$uuid","parentUuid":${parent?.let { "\"$it\"" }},"timestamp":"2026-12-24T10:${minute++}:00Z"$more}"""

    private fun user(uuid: String, parent: String?, text: String, more: String = "") = line("user", uuid, parent, ""","promptSource":"sdk","message":{"role":"user","content":"$text"}$more""")

    private fun reply(uuid: String, parent: String, message: String, tokens: Int) =
        line("assistant", uuid, parent, ""","message":{"id":"$message","model":"m","content":[{"type":"text","text":"ok"}],"usage":{"input_tokens":1,"cache_read_input_tokens":$tokens,"output_tokens":2}}""")

    private fun hook(uuid: String, parent: String?) = line("attachment", uuid, parent, ""","attachment":{"type":"hook_success"}""")

    private fun point(messages: List<String>, next: String?, vararg lines: String) =
        transcriptPoint(dir.resolve("t.jsonl").apply { writeText(lines.joinToString("\n", postfix = "\n")) }, messages, next, ::failOnProblem)

    private fun talk() = arrayOf(hook("h0", null), user("a", "h0", "one"), reply("a1", "a", "m1", 10), hook("a2", "a1"), user("b", "a2", "two"), reply("b1", "b", "m2", 20), hook("b2", "b1"))

    @Test fun `a message lies between the last line before it and that of its answer`() {
        val second = assertNotNull(point(listOf("b"), null, *talk()))
        assertEquals(listOf("b", "a2", "b2"), listOf(second.target, second.before, second.after))
        assertEquals(13L to 23L, second.tokensBefore to second.tokensAfter)
        val first = assertNotNull(point(listOf("a"), "b", *talk()))
        assertNull(first.before, "only a hook's line stands before the first message")
        assertEquals("a2" to 13L, first.after to first.tokensAfter)
    }

    @Test fun `what a rewind left behind is no part of an answer`() {
        val back = """{"type":"last-prompt","leafUuid":"a2","explicit":true,"rewound":true,"cutUuid":"b","sessionId":"s"}"""
        assertEquals("a2", point(listOf("a"), null, *talk(), back)?.after)
        assertEquals("c1", point(listOf("a", "c"), null, *talk(), user("c", "a2", "again"), reply("c1", "c", "m3", 5))?.after)
    }

    @Test fun `claude knows messages it read as one by the last of them, and one read in the middle of a turn by the id it was sent with`() {
        val joined = user("y", "b2", "two of them", ""","mergedSendUuids":["x"]""")
        assertEquals("y" to "b2", point(listOf("x", "y"), null, *talk(), joined)!!.let { it.target to it.before })
        val queued = line("attachment", "q1", "b1", ""","attachment":{"type":"queued_command","commandMode":"prompt","source_uuid":"q","prompt":"more"}""")
        assertEquals("q" to "b1", point(listOf("q"), null, *talk(), queued)!!.let { it.target to it.before })
    }

    @Test fun `an answer ends before what woke claude next, whose turn has the id of its answer`() {
        val woken = arrayOf(line("user", "w", "b2", ""","origin":{"kind":"task-notification"},"message":{"role":"user","content":"<task-notification><task-id>1</task-id><status>completed</status><summary>x</summary></task-notification>"}"""), reply("w1", "w", "m9", 30))
        assertEquals("b2", point(listOf("b"), "m9", *talk(), *woken)?.after)
    }

    @Test fun `the images of a message come back as they were sent, and one without an answer has none to keep`() {
        val image = line("user", "i", "b2", ""","promptSource":"sdk","message":{"role":"user","content":[{"type":"text","text":"see"},{"type":"image","source":{"type":"base64","media_type":"image/png","data":"AQID"}}]}""")
        val point = assertNotNull(point(listOf("i"), null, *talk(), image))
        assertContentEquals(byteArrayOf(1, 2, 3), point.images.single().also { assertEquals("image/png", it.mediaType) }.bytes)
        assertNull(point.after)
        assertNull(point(listOf("unknown"), null, *talk()))
    }

    @Test fun `the tokens before a compaction do not count after it`() {
        val compacted = arrayOf("""{"type":"system","subtype":"compact_boundary","uuid":"c","parentUuid":null,"logicalParentUuid":"b2","timestamp":"2026-12-24T11:00:00Z"}""", user("d", "c", "three"), reply("d1", "d", "m4", 7))
        val point = assertNotNull(point(listOf("d"), null, *talk(), *compacted))
        assertEquals(listOf("c", null, 10L), listOf(point.before, point.tokensBefore, point.tokensAfter))
    }
}
