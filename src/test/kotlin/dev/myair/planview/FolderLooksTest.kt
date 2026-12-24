package dev.myair.planview

import dev.myair.editor.SessionLook
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FolderLooksTest {
    @Test
    fun `a manager started for the first time shows as the user chose for sessions`() {
        for (chosen in SessionLook.entries) assertEquals(chosen, managerLook(kept = null, first = true, chosen))
    }

    @Test
    fun `a manager from before looks were kept stays in its terminal`() {
        for (chosen in SessionLook.entries) assertEquals(SessionLook.TERMINAL, managerLook(kept = null, first = false, chosen))
    }

    @Test
    fun `the look kept for the folder wins over the setting`() {
        for (kept in SessionLook.entries) for (first in listOf(true, false)) assertEquals(kept, managerLook(kept, first, kept.other))
    }

    @Test
    fun `the look of a folder is there for the next IDE, and the last one chosen counts`(@TempDir dir: Path) {
        val file = dir.resolve("home/folder-looks.json")
        assertTrue(FolderLookStore(file).read().isEmpty())
        FolderLookStore(file).keep("plan", SessionLook.VIEW)
        FolderLookStore(file).keep("canvas", SessionLook.VIEW)
        FolderLookStore(file).keep("plan", SessionLook.TERMINAL)
        assertEquals(mapOf("plan" to SessionLook.TERMINAL, "canvas" to SessionLook.VIEW), FolderLookStore(file).read())
    }

    @Test
    fun `an unknown look is refused and the file left as it is`(@TempDir dir: Path) {
        val file = dir.resolve("folder-looks.json").apply { writeText("""{"plan":"hologram"}""") }
        assertThrows<IllegalStateException> { FolderLookStore(file).read() }
        assertThrows<IllegalStateException> { FolderLookStore(file).keep("plan", SessionLook.VIEW) }
        assertEquals("""{"plan":"hologram"}""", file.readText())
    }
}
