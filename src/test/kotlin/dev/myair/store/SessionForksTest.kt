package dev.myair.store

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SessionForksTest {
    @TempDir lateinit var dir: Path

    @Test fun `where a session began is known after a restart, and of others nothing`() {
        val origin = ForkOrigin("s1", "line", "Fork: \"a\"", ownPrompt = true)
        SessionForkStore(dir.resolve("forks")).write("s2", origin)
        assertEquals(origin, SessionForkStore(dir.resolve("forks")).read("s2"))
        assertNull(SessionForkStore(dir.resolve("forks")).read("s1"))
    }

    @Test fun `a file of another version stops the start`() {
        dir.resolve("s2.json").writeText("""{"version":2}""")
        assertThrows<IllegalStateException> { SessionForkStore(dir).read("s2") }
    }
}
