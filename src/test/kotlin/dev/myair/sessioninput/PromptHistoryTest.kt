package dev.myair.sessioninput

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PromptHistoryTest {
    private val history = PromptHistory { listOf("one", "", "two", "two", "three") }

    @Test fun `up from an empty field goes back and down comes forward to an empty one`() {
        assertEquals("three", history.earlier(""))
        assertEquals("two", history.earlier("three"))
        assertEquals("one", history.earlier("two"))
        assertNull(history.earlier("one"))
        assertEquals("two", history.later("one"))
        assertEquals("three", history.later("two"))
        assertEquals("", history.later("three"))
    }

    @Test fun `a draft is never replaced, nor an earlier prompt once it was edited`() {
        assertNull(history.earlier("a draft"))
        history.earlier("")
        assertNull(history.earlier("three and more"))
        assertNull(history.later("three and more"))
    }

    @Test fun `nothing to go back to`() = assertNull(PromptHistory { emptyList() }.earlier(""))
}
