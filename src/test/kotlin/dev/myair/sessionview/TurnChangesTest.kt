package dev.myair.sessionview

import com.google.gson.JsonParser
import dev.myair.sessionview.ChangedFile.State.CHANGED
import dev.myair.sessionview.ChangedFile.State.CREATED
import dev.myair.sessionview.ChangedFile.State.DELETED
import dev.myair.store.failOnProblem
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a turn changed: the recording `changes` is a real session, the rest are results as claude writes them. */
class TurnChangesTest {
    @TempDir lateinit var dir: Path

    private val recording = Recording("changes")
    private val history = SessionThread(::failOnProblem).also { it.load(recording.transcript) }
    private val live = SessionThread(::failOnProblem).also { recording.play(it) }

    /** The tools' paths are as claude wrote them, a command's and a notebook's with backslashes. */
    private fun work(name: String) = "C:\\work\\$name"
    private fun big(line3: String) = (1..240).joinToString("") { (if (it == 3) line3 else "line $it of") + " a file too long for the transcript\n" }

    @Test fun `the files of a turn are listed once each with the lines of all their edits, live as from the transcript`() {
        val expected = listOf(
            ChangedFile("C:/work/notes.txt", CHANGED, 2, 2), ChangedFile("C:/work/made.txt", CREATED, 2, 0), ChangedFile("C:/work/big.txt", CHANGED, 1, 1), ChangedFile(work("nb.ipynb"), CHANGED, 1, 1),
            ChangedFile("C:/work/tabs.c", CHANGED, 1, 1), ChangedFile(work("list.txt"), CHANGED, 1, 0), ChangedFile(work("old.txt"), DELETED, 0, 1),
        )
        for (turns in listOf(history.turns, live.turns)) {
            assertEquals(TurnChanges(expected, partial = true), turns[0].changes)
            assertEquals(TurnChanges(listOf(ChangedFile("C:/work/notes.txt", CHANGED, 1, 1), ChangedFile("C:/work/big.txt", CHANGED, 1, 1)), partial = false), turns[1].changes)
            assertNull(turns[2].changes)
        }
    }

    @Test fun `a turn at work lists nothing yet`() {
        val thread = SessionThread(::failOnProblem)
        recording.play(thread, until = { "BETA" in it.toString() && it.string("type") == "user" && it.has("tool_use_result") })
        assertTrue(thread.turns.single().items.any { it is ToolItem && it.changes.isNotEmpty() })
        assertNull(thread.turns.single().changes)
    }

    private fun versions(turn: Int, backups: Path = dir): Map<String, FileVersions> {
        val id = history.turns[turn].id
        return turnVersions(history.turns, id, history.messagesOf(id), listOf(recording.transcript), backups).associateBy { it.file.path.substringAfterLast('\\').substringAfterLast('/') }
    }

    @Test fun `the contents are those around the turn, though a later one changed the file again`() {
        val first = versions(0)
        fun sides(name: String) = first.getValue(name).let { it.before to it.after }
        assertEquals(FileContent("alpha\nbeta\ngamma\ndelta\n") to FileContent("alpha\nBETA\ngamma ray\ndelta\n"), sides("notes.txt"))
        assertEquals(FileContent(null) to FileContent("hello\nworld\n"), sides("made.txt"))
        assertEquals(FileContent("int f() {\n\tint a = 1;\n\treturn a;\n}\n") to FileContent("int f() {\n\tint a = 1;\n\treturn a + 1;\n}\n"), sides("tabs.c"))
        assertEquals(FileContent("bye\n") to FileContent(null), sides("old.txt"))
        assertTrue(sides("nb.ipynb").let { (before, after) -> "print(1)" in before!!.text!! && "print(2)" in after!!.text!! })
        assertEquals(FileContent("alpha\nBETA\ngamma ray\ndelta\n") to FileContent("alpha\nbeta two\ngamma ray\ndelta\n"), versions(1).getValue("notes.txt").let { it.before to it.after })
        assertTrue(first.values.none { it.mixed })
    }

    @Test fun `a large file comes from claude's backup, and without one only its changed part is shown`() {
        val without = versions(0).getValue("big.txt")
        assertNull(without.before)
        assertNull(without.after)
        val (before, after) = without.parts!!
        assertEquals(6 to 6, linesOf(before).size to linesOf(after).size)
        assertTrue("line 3 of" in before && "LINE 3 of" in after)

        val session = recording.transcript.fileName.toString().removeSuffix(".jsonl")
        val names = recording.transcript.readText().lineSequence().filter { "\"file-history-" in it }.map { JsonParser.parseString(it).asJsonObject }
        val taken = names.firstNotNullOf { line -> line.takeIf { it.string("trackingPath") == "big.txt" }?.obj("backup")?.string("backupFileName") }
        val again = names.firstNotNullOf { line -> line.obj("snapshot")?.obj("trackedFileBackups")?.obj("big.txt")?.string("backupFileName") }
        val folder = dir.resolve(session).createDirectories()
        folder.resolve(taken).writeText(big("line 3 of").replace("\n", "\r\n"))
        folder.resolve(again).writeText(big("LINE 3 of"))
        assertEquals(FileContent(big("line 3 of")) to FileContent(big("LINE 3 of")), versions(0).getValue("big.txt").let { it.before to it.after })
        assertEquals(FileContent(big("LINE 3 of")) to FileContent(big("Line three of")), versions(1).getValue("big.txt").let { it.before to it.after })
    }

    // Turns made up of single results.

    private fun hunk(from: Int, vararg lines: String) = """{"oldStart":$from,"newStart":$from,"lines":[${lines.joinToString(",") { "\"$it\"" }}]}"""
    private fun edit(path: String, original: String?, old: String, new: String, vararg hunks: String) =
        """{"filePath":"$path","oldString":"$old","newString":"$new","originalFile":${original?.let { "\"$it\"" }},"replaceAll":false,"structuredPatch":[${hunks.joinToString(",")}]}"""
    private fun write(path: String, content: String, original: String?, vararg hunks: String) =
        """{"type":"${if (original == null) "create" else "update"}","filePath":"$path","content":"$content","originalFile":${original?.let { "\"$it\"" }},"structuredPatch":[${hunks.joinToString(",")}]}"""
    private fun bash(diff: String) = """{"stdout":"","bashEditDiff":$diff}"""

    /** A turn of the tools [calls], each with the details of its result, or an error for null; and what [turnVersions] reads for it. */
    private fun turnOf(vararg calls: Pair<String, String?>): Pair<Turn, List<FileVersions>> {
        val lines = ArrayList<String>()
        fun line(type: String, rest: String) { lines += """{"type":"$type","uuid":"u${lines.size}","parentUuid":${if (lines.isEmpty()) "null" else "\"u${lines.size - 1}\""},"timestamp":"2026-12-25T10:00:00Z",$rest}""" }
        line("user", """"message":{"role":"user","content":"Go"}""")
        for ((i, call) in calls.withIndex()) {
            line("assistant", """"message":{"id":"m$i","role":"assistant","content":[{"type":"tool_use","id":"t$i","name":"${call.first}","input":{}}],"stop_reason":"tool_use"}""")
            line("user", """"message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"t$i","content":"x","is_error":${call.second == null}}]},"toolUseResult":${call.second ?: "\"Error: no\""}""")
        }
        line("assistant", """"message":{"id":"last","role":"assistant","content":[{"type":"text","text":"Done"}],"stop_reason":"end_turn"}""")
        val file = dir.resolve("made-up.jsonl").also { it.writeText(lines.joinToString("\n", postfix = "\n")) }
        val turns = SessionThread(::failOnProblem).load(file).turns
        return turns.single() to if (turns.single().changes == null) emptyList() else turnVersions(turns, "u0", listOf("u0"), listOf(file), dir)
    }

    @Test fun `a line changed twice counts once and one put back not at all`() {
        val (twice, seen) = turnOf(
            "Edit" to edit("E:/p/a", "a\\nb\\nc\\n", "b", "x", hunk(1, " a", "-b", "+x", " c")), "Edit" to edit("e:\\\\p\\\\A", "a\\nx\\nc\\n", "x", "y\\nz", hunk(1, " a", "-x", "+y", "+z", " c")),
        )
        assertEquals(listOf(ChangedFile("E:/p/a", CHANGED, 2, 1)), twice.changes!!.files)
        assertEquals("a\ny\nz\nc\n", seen.single().after!!.text)
        val (back, _) = turnOf("Edit" to edit("a", "a\\nb\\n", "b", "x", hunk(1, " a", "-b", "+x")), "Edit" to edit("a", "a\\nx\\n", "x", "b", hunk(1, " a", "-x", "+b")))
        assertNull(back.changes)
    }

    @Test fun `edits above and below an earlier one are counted at their places`() {
        val (turn, _) = turnOf(
            "Edit" to edit("a", null, "l50", "x", hunk(49, " l49", "-l50", "+x", " l51")),
            "Edit" to edit("a", null, "l1", "n\\nl1", hunk(1, "+n", " l1", " l2")),
            "Edit" to edit("a", null, "x", "y", hunk(50, " l49", "-x", "+y", " l51")),
        )
        assertEquals(listOf(ChangedFile("a", CHANGED, 2, 1)), turn.changes!!.files)
    }

    @Test fun `a failed edit is none, and a file made and edited in one turn is new`() {
        assertNull(turnOf("Edit" to null).first.changes)
        val (turn, seen) = turnOf("Edit" to null, "Write" to write("a", "1\\n2\\n", null), "Edit" to edit("a", "1\\n2\\n", "2", "3\\n4", hunk(1, " 1", "-2", "+3", "+4")))
        assertEquals(TurnChanges(listOf(ChangedFile("a", CREATED, 3, 0)), partial = false), turn.changes)
        assertEquals(FileContent(null) to FileContent("1\n3\n4\n"), seen.single().let { it.before to it.after })
    }

    @Test fun `what else changed the file between two edits is seen and said`() {
        val (turn, seen) = turnOf("Edit" to edit("a", "a\\nb\\n", "b", "x", hunk(1, " a", "-b", "+x")), "Bash" to "{}", "Edit" to edit("a", "new\\nq\\nx\\n", "x", "y", hunk(1, " new", " q", "-x", "+y")))
        assertEquals(TurnChanges(listOf(ChangedFile("a", CHANGED, null, null)), partial = true), turn.changes)
        val file = seen.single()
        assertEquals(FileContent("a\nb\n") to FileContent("new\nq\ny\n"), file.before to file.after)
        assertTrue(file.mixed)
    }

    @Test fun `a line without a break at its end stays so`() {
        val (_, seen) = turnOf("Edit" to edit("a", "a\\nb", "b", "c", hunk(1, " a", "-b", "\\\\ No newline at end of file", "+c", "\\\\ No newline at end of file")))
        assertEquals("a\nc", seen.single().after!!.text)
    }

    @Test fun `content before a large write is not made up from a patch that may have lost its tabs`() {
        val rest = "\"originalFile\":null"
        fun update(removed: String) = turnOf("Write" to write("a", "a\\nb\\n", "", hunk(1, " a", "-$removed", "+b")).replace("\"originalFile\":\"\"", rest)).second.single()
        assertEquals("a\nold\n", update("old").before!!.text)
        val unsure = update("  old")
        assertNull(unsure.before)
        assertEquals("a\n  old\n" to "a\nb\n", unsure.parts)
    }

    @Test fun `a command's changes count as far as claude vouches for them`() {
        val hunks = hunk(1, " a", "+b")
        fun files(rest: String) = turnOf("Bash" to bash("""{"files":[{"filePath":"C:/w/a","hunks":[$hunks]}],"changedFiles":["C:/w/a","C:/w/b"],"createdFiles":["C:/w/b"],"moreFiles":1,$rest}""")).first.changes
        assertEquals(listOf(ChangedFile("C:/w/a", CHANGED, 1, 0), ChangedFile("C:/w/b", CREATED, null, null)), files("\"screened\":false")!!.files)
        assertEquals(listOf(ChangedFile("C:/w/a", CHANGED, null, null), ChangedFile("C:/w/b", CREATED, null, null)), files("\"screened\":true")!!.files)
        assertNull(files("\"screened\":false,\"shared\":true"))
    }

    @Test fun `only a tool whose changes claude does not record leaves the list open`() {
        val made = "Write" to write("a", "1", null)
        fun partial(tool: String) = turnOf(made, tool to "{}").first.changes!!.partial
        assertFalse(partial("Read"))
        for (tool in listOf("Bash", "PowerShell", "Agent", "mcp__x__y")) assertTrue(partial(tool), tool)
    }

    @Test fun `a file in the session's directory is named from there, any other whole`() {
        assertEquals("src/A.kt", shownPath("C:\\Work\\p\\src\\A.kt", Path.of("c:/work/p")))
        assertEquals("C:/work/pq/A.kt", shownPath("C:\\work\\pq\\A.kt", Path.of("C:/work/p")))
        assertEquals("//host/share/a", shownPath("\\\\host\\share\\a", Path.of("C:/work")))
    }
}
