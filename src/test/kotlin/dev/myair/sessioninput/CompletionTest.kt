package dev.myair.sessioninput

import dev.myair.sessionview.SlashCommand
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createParentDirectories
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CompletionTest {
    /** The token at the `|` in [marked]. */
    private fun at(marked: String) = completionToken(marked.replace("|", ""), marked.indexOf('|'))

    private fun commands(vararg names: String) = names.map { SlashCommand(it, "", "") }

    @Test fun `a slash completes a command only at the start of the message`() {
        assertEquals(CompletionToken.Command("com", 4), at("/com|"))
        assertEquals(CompletionToken.Command("", 1), at("/|"))
        assertEquals(CompletionToken.Command("co", 8), at("/co|mpact now"))
        assertNull(at("/compact |"))
        assertNull(at("see /com|"))
        assertNull(at("|/com"))
    }

    @Test fun `an at sign completes a file wherever a word may begin`() {
        assertEquals(CompletionToken.File("src/Ma", 4, 11), at("see @src/Ma|"))
        assertEquals(CompletionToken.File("a", 2, 4), at("x\n@a| y"))
        assertEquals(CompletionToken.File("src/a", 0, 6), at("@src\\a|"))
        assertNull(at("mail me@home|"))
        assertNull(at("plain|"))
        assertNull(at("|"))
    }

    @Test fun `a choice replaces its token and leaves the caret after a space`() {
        assertEquals("/compact " to 9, completed("/co", CompletionToken.Command("co", 3), "/compact"))
        assertEquals("see @a.kt now" to 10, completed("see @a now", CompletionToken.File("a", 4, 6), "@a.kt"))
        assertEquals("@\"my file.txt\"", fileChoice("my file.txt"))
    }

    @Test fun `an inserted reference stands apart from the words around it and changes none`() {
        fun put(before: String, after: String): String {
            val (inserted, caret) = apart(before + after, before.length, "@a.kt")
            return (before + inserted + after).let { it.substring(0, caret) + "|" + it.substring(caret) }
        }
        assertEquals("@a.kt |", put("", ""))
        assertEquals("see @a.kt |", put("see", ""))
        assertEquals("see @a.kt |", put("see ", ""))
        assertEquals("see @a.kt |now", put("see", " now"))
        assertEquals("see @a.kt |now", put("see ", "now"))
        assertEquals("one\n@a.kt |\ntwo", put("one\n", "\ntwo"))
    }

    @Test fun `commands that begin with the query come first, then those with such a word`() {
        val all = commands("preview", "code-review", "clear", "review")
        assertEquals(listOf("review", "code-review", "preview"), matchingCommands(all, "Rev").map { it.name })
        assertEquals(all, matchingCommands(all, ""))
        assertEquals(emptyList(), matchingCommands(all, "e/dev/projects"))
    }

    @Test fun `a message calls a command only by its whole name`() {
        assertEquals("doctor", calledCommand("/doctor now", setOf("doctor")))
        assertNull(calledCommand("/doctors", setOf("doctor")))
        assertNull(calledCommand("run /doctor", setOf("doctor")))
    }

    @Test fun `files match by name before path and short before long`() {
        val paths = listOf("main/other/x.kt", "a/b/Domain.kt", "Main.kt", "src/deep/Main.kt")
        assertEquals(listOf("main/", "Main.kt", "src/deep/Main.kt", "a/b/Domain.kt", "main/other/x.kt"), matchingFiles(listOf("main/") + paths, "main"))
        assertEquals(MAX_FILES, matchingFiles((1..200).map { "f$it" }, "f").size)
    }

    @Test fun `directories can be chosen too`() = assertEquals(listOf("a/b/", "a/", "a/b/c.kt", "a/d.kt"), withDirectories(listOf("a/b/c.kt", "a/d.kt")))

    @Test fun `outside a repository the files are walked, hidden directories left out`(@TempDir dir: Path) {
        dir.resolve("src/A.kt").createParentDirectories().writeText("")
        dir.resolve(".git-less/x").createParentDirectories().writeText("")
        dir.resolve("empty").createDirectories()
        assertEquals(listOf("src/A.kt"), projectFiles(dir))
        dir.resolve("b").writeText("")
        assertEquals(1, projectFiles(dir, limit = 1).size)
    }

    @Test fun `in a repository ignored files are left out and new ones are not`(@TempDir dir: Path) {
        dev.myair.actions.Git.run(dir, "init")
        dir.resolve(".gitignore").writeText("out\n")
        dir.resolve("out").writeText("")
        dir.resolve("nowy plik ą.txt").writeText("")
        assertEquals(setOf(".gitignore", "nowy plik ą.txt"), projectFiles(dir).toSet())
    }
}
