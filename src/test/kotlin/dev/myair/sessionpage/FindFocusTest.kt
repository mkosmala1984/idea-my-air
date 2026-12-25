package dev.myair.sessionpage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FindFocusTest {
    private val focus = FindFocus<String>()

    @Test
    fun `the message field gets the keyboard back when the search it opened closes`() {
        focus.asked(FindStep.OPEN, "field")
        focus.opened()
        focus.asked(FindStep.NEXT, null)
        assertEquals("field", focus.closed())
        assertNull(focus.closed())
    }

    @Test
    fun `a search opened in the page leaves the keyboard there, also after one opened from the field`() {
        focus.asked(FindStep.OPEN, "field")
        focus.opened()
        focus.closed()
        focus.asked(FindStep.OPEN, null)
        focus.opened()
        assertNull(focus.closed())
    }

    @Test
    fun `asked for again from the field the open search gives the keyboard back there`() {
        focus.asked(FindStep.OPEN, null)
        focus.opened()
        focus.asked(FindStep.OPEN, "field")
        assertEquals("field", focus.closed())
    }

    @Test
    fun `walking through the matches from the field does not change whom it goes back to`() {
        focus.asked(FindStep.OPEN, null)
        focus.opened()
        focus.asked(FindStep.NEXT, "field")
        assertNull(focus.closed())
    }
}
