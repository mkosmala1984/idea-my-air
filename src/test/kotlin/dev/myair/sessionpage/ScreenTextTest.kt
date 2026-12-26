package dev.myair.sessionpage

import com.google.gson.JsonObject
import dev.myair.sessionview.PermissionRequest
import dev.myair.sessionview.Prompt
import dev.myair.sessionview.TextItem
import dev.myair.sessionview.ToolItem
import dev.myair.sessionview.ToolState
import dev.myair.sessionview.Turn
import dev.myair.sessionview.TurnState
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class ScreenTextTest {
    private fun turn(prompt: String, vararg texts: String) = Turn(
        prompt, Prompt(prompt, emptyList(), Instant.EPOCH), TurnState.WORKING, Instant.EPOCH, null,
        texts.mapIndexed { i, text -> TextItem("$i", text, false) } + ToolItem("t", "Bash", "ls", ToolState.RUNNING, JsonObject()),
    )
    private val request = PermissionRequest("r", "Bash", "t", JsonObject(), emptyList(), "List files", null, null, emptyList())

    @Test
    fun `the end of the last turn shows, then what waits and what claude asks`() {
        assertEquals(
            listOf("> second", "one", "two", "Bash ls (running)", "Queued: third", "Claude asks to use Bash: List files"),
            screenText(listOf(turn("first", "x"), turn("second", "one\n\ntwo  ")), listOf("third"), listOf(request), 40),
        )
    }

    @Test
    fun `no more lines than asked for, the last ones`() {
        assertEquals(listOf("two", "Bash ls (running)"), screenText(listOf(turn("p", "one\ntwo")), emptyList(), emptyList(), 2))
        assertEquals(emptyList(), screenText(emptyList(), emptyList(), emptyList(), 2))
    }
}
