package dev.myair.sessionpage

import dev.myair.sessionpage.PageOverlay.MESSAGES
import dev.myair.sessionpage.PageOverlay.SEARCH
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PageFocusTest {
    private val focus = PageFocus<String>()

    @Test
    fun `the message field gets the keyboard back when the search it opened closes`() {
        focus.asked("field")
        focus.opened(SEARCH)
        focus.asked(null, taking = false)
        assertEquals("field", focus.closed(SEARCH))
        assertNull(focus.closed(SEARCH))
    }

    @Test
    fun `a search opened in the page leaves the keyboard there, also after one opened from the field`() {
        focus.asked("field")
        focus.opened(SEARCH)
        focus.closed(SEARCH)
        focus.asked(null)
        focus.opened(SEARCH)
        assertNull(focus.closed(SEARCH))
    }

    @Test
    fun `asked for again from the field the open search gives the keyboard back there`() {
        focus.asked(null)
        focus.opened(SEARCH)
        focus.asked("field")
        assertEquals("field", focus.closed(SEARCH))
    }

    @Test
    fun `walking through the matches from the field does not change whom it goes back to`() {
        focus.asked(null)
        focus.opened(SEARCH)
        focus.asked("field", taking = false)
        assertNull(focus.closed(SEARCH))
    }

    @Test
    fun `the field gets the keyboard back after the search and the list took each other's place, and not between them`() {
        focus.asked("field")
        focus.opened(SEARCH)
        focus.asked(null)
        focus.opened(MESSAGES)
        assertNull(focus.closed(SEARCH))
        focus.asked(null)
        focus.opened(SEARCH)
        assertNull(focus.closed(MESSAGES))
        assertEquals("field", focus.closed(SEARCH))
    }
}
