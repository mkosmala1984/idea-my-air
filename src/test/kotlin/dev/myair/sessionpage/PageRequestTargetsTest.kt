package dev.myair.sessionpage

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PageRequestTargetsTest {
    @Test
    fun `only web addresses go to the browser`() {
        for (url in listOf("https://x.dev/a?b=c", "http://localhost:3000")) assertTrue(isWebUrl(url), url)
        for (url in listOf("file:///C:/Windows/system32/calc.exe", "javascript:alert(1)", "ms-settings:", "https:", "not a url", "")) assertFalse(isWebUrl(url), url)
    }

    @Test
    fun `a file opens by its absolute path or from the session's directory, and only one that exists`(@TempDir dir: Path) {
        val file = dir.resolve("src").createDirectories().resolve("a.kt").also { it.writeText("x") }
        assertEquals(file, sessionFile("src/a.kt", dir))
        assertEquals(file, sessionFile("./src/../src/a.kt", dir))
        assertEquals(file, sessionFile(file.toString(), dir.resolve("elsewhere")))
        for (path in listOf("src/b.kt", "src", "a\u0000b", "src/a.kt:12:3?")) assertNull(sessionFile(path, dir), path)
    }

    @Test
    fun `a file on another machine is not looked for`(@TempDir dir: Path) {
        val asked = System.nanoTime()
        assertNull(sessionFile("//myair.invalid/share/a.kt", dir))
        assertTrue(System.nanoTime() - asked < 200_000_000, "it asked the network")
    }
}
