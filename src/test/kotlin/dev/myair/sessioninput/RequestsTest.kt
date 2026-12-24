package dev.myair.sessioninput

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.myair.sessionview.PermissionRequest
import dev.myair.sessionview.Question
import dev.myair.sessionview.QuestionOption
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RequestsTest {
    private fun json(text: String): JsonObject = JsonParser.parseString(text).asJsonObject

    private fun request(tool: String, input: String, id: String = "r", reason: String? = null, agent: String? = null) =
        PermissionRequest(id, tool, "t", json(input), emptyList(), null, reason, agent, emptyList())

    private fun question(text: String, multi: Boolean, vararg options: String) = Question(text, "", multi, options.map { QuestionOption(it, "") })

    // The queue

    @Test fun `requests wait in the order they came and a withdrawn one leaves its place`() {
        val queue = RequestQueue()
        listOf("a", "b", "c").forEach { queue.add(request("Bash", "{}", it)) }
        queue.remove("b")
        assertEquals("a" to 2, queue.current?.id to queue.size)
        queue.remove("a")
        assertEquals("c", queue.current?.id)
        queue.remove("gone already")
        queue.remove("c")
        assertNull(queue.current)
    }

    // The questions

    @Test fun `every question needs an answer before they can be sent`() {
        val answers = QuestionAnswers(listOf(question("Color?", false, "Red", "Blue"), question("Sizes?", true, "S", "M", "L")))
        assertFalse(answers.complete)
        answers.choose(0, 0)
        answers.choose(0, 1)
        assertThrows<IllegalStateException> { answers.answers() }
        assertTrue(answers.advance())
        assertEquals(1, answers.active)
        answers.choose(1, 2)
        answers.choose(1, 0)
        answers.choose(1, 1)
        answers.choose(1, 1)
        assertFalse(answers.advance())
        assertEquals(mapOf("Color?" to "Blue", "Sizes?" to "S, L"), answers.answers())
    }

    @Test fun `the user's own words replace a single choice and join a multiple one`() {
        val answers = QuestionAnswers(listOf(question("Color?", false, "Red"), question("Sizes?", true, "S")))
        answers.choose(0, 0)
        answers.choose(1, 0)
        answers.answerOwn(0, " Green ")
        answers.answerOwn(1, "XXL")
        assertEquals(mapOf("Color?" to "Green", "Sizes?" to "S, XXL"), answers.answers())
        answers.choose(0, 0)
        assertEquals("Red" to "", answers.answers()["Color?"] to answers.ownAnswer(0))
        answers.answerOwn(1, " ")
        answers.choose(1, 0)
        assertFalse(answers.complete)
    }

    // What a permission says

    @Test fun `a command is shown whole, with everything else that comes with it`() {
        val text = permissionText(request("Bash", """{"command":"rm -rf x\nls","description":"Clean","dangerouslyDisableSandbox":true}""", reason = "Outside"), null)
        assertEquals("Claude wants to run a Bash command", text.title)
        assertEquals("rm -rf x\nls", text.body.text)
        assertEquals(listOf("Clean", "Outside", "dangerouslyDisableSandbox: true"), text.notes)
    }

    @Test fun `an edit shows the lines it changes with those around them`() {
        val file = (1..20).joinToString("\r\n") { "line $it" }
        val edit = request("Edit", """{"file_path":"C:\\work\\A.kt","old_string":"line 10\nline 11","new_string":"line 10\nnew"}""")
        val text = permissionText(edit, file)
        assertEquals("Claude wants to edit A.kt", text.title)
        val body = text.body as PermissionText.FileDiff
        assertEquals(listOf("@@ line 8 @@", " line 8", " line 9", " line 10", "-line 11", "+new", " line 12", " line 13", " line 14"), body.lines)
    }

    @Test fun `replacing every occurrence is told and shown at each`() {
        val text = permissionText(request("Edit", """{"file_path":"a","old_string":"x","new_string":"y","replace_all":true}"""), "x\n1\n2\n3\n4\n5\n6\n7\n8\nx\n")
        assertEquals(2, (text.body as PermissionText.FileDiff).lines.count { it == "+y" })
    }

    @Test fun `an edit of text the file does not hold still shows what it asks for`() {
        val text = permissionText(request("Edit", """{"file_path":"a","old_string":"old","new_string":"new"}"""), "other")
        assertEquals(listOf("-old", "+new"), (text.body as PermissionText.FileDiff).lines)
    }

    @Test fun `a write tells a new file from one it overwrites`() {
        val write = request("Write", """{"file_path":"a.txt","content":"b\nc\n"}""", agent = "agent")
        assertEquals("A subagent wants to create a.txt", permissionText(write, null).title)
        val over = permissionText(write, "a\nc\n")
        assertEquals("A subagent wants to edit a.txt" to "-a\n+b\n c", over.title to over.body.text)
    }

    @Test fun `any other tool shows its whole input`() {
        val text = permissionText(request("mcp__jira__create_issue", """{"title":"T","fields":{"a":[1]}}"""), null)
        assertEquals("Claude wants to use create_issue of jira", text.title)
        assertContains(text.body.text, "title: T")
        assertContains(text.body.text, "\"a\"")
        assertEquals("No input", permissionText(request("Thing", "{}"), null).body.text)
        // An edit without the fields of one is shown as it came.
        assertContains(permissionText(request("Edit", """{"file_path":"a","odd":1}"""), null).body.text, "odd: 1")
    }

    // The changes suggested with it

    private fun rules(tool: String, content: String?, destination: String, behavior: String = "allow") =
        """{"type":"addRules","rules":[{"toolName":"$tool"${content?.let { ",\"ruleContent\":\"$it\"" }.orEmpty()}}],"behavior":"$behavior","destination":"$destination"}"""

    @Test fun `a suggested change says what it allows, where and for how long`() {
        val cases = mapOf(
            """{"type":"setMode","mode":"acceptEdits","destination":"session"}""" to "Allow all edits for this session",
            """{"type":"addDirectories","directories":["C:\\work"],"destination":"session"}""" to "Allow access to C:\\work for this session",
            rules("Bash", "npm run *", "localSettings") to "Always allow npm run * in this project",
            rules("Read", "//c/Users/me/**", "session") to "Allow reading C:/Users/me/** for this session",
            rules("WebFetch", "domain:example.com", "userSettings") to "Always allow pages of example.com in all projects",
            rules("mcp__jira__get", null, "projectSettings") to "Always allow every use of mcp__jira__get in this project for everyone",
        )
        for ((suggestion, words) in cases) assertEquals(words, suggestionText(json(suggestion)))
    }

    @Test fun `a change this build has no words for is shown as claude sent it`() {
        val odd = listOf(
            rules("Bash", "x", "session", behavior = "deny"), rules("Bash", "x", "nowhere"),
            """{"type":"brandNew","destination":"session"}""", """{"type":"addRules","behavior":"allow","rules":[],"destination":"session"}""",
        )
        for (suggestion in odd) assertEquals("Allow and apply $suggestion", suggestionText(json(suggestion)))
    }

    @Test fun `a denial tells claude it was the user, with the reason when there is one`() {
        assertEquals("The user denied this and said: use yarn", denialText(" use yarn "))
        assertContains(denialText(" "), "The user denied this.")
    }
}
