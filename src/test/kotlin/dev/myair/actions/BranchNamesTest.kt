package dev.myair.actions

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BranchNamesTest {
    @Test
    fun `the ticket key is the first Jira key in the text`() {
        assertEquals("ABC-1234", ticketKey("ABC-1234"))
        assertEquals("ABC-7000", ticketKey("Fix the flex search, see ABC-7000 and XYZ-12"))
        assertEquals("AB2-5", ticketKey("(AB2-5)"))
        assertNull(ticketKey("fix the login timeout, utf-8 only"))
        assertNull(ticketKey("abc-1234"))
    }

    @Test
    fun `the key goes before the slug, which stands alone without one`() {
        assertEquals("ABC-1234-fix-login-timeout", branchName("ABC-1234", "fix-login-timeout\n"))
        assertEquals("fix-login-timeout", branchName(null, "  fix-login-timeout "))
    }

    @Test
    fun `an answer that is not one slug line fails with the answer`() {
        for (answer in listOf("", "Fix-Login", "fix login", "fix-login\nsecond line", "`fix-login`", "fix--login", "-fix")) {
            val error = assertThrows<IllegalStateException> { branchName("ABC-1", answer) }
            assert(answer in error.message!!) { error.message!! }
        }
    }

    @Test
    fun `the prompt holds the task`() {
        assert("ABC-7000 flex search" in namingPrompt("ABC-7000 flex search"))
    }
}
