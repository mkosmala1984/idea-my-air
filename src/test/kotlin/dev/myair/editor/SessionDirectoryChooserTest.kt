package dev.myair.editor

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SessionDirectoryChooserTest {
    @Test
    fun `nearestExistingAncestor walks up until an existing directory is found`(@TempDir root: Path) {
        val parent = root.resolve("worktrees/air").createDirectories()
        val missing = parent.resolve("ABC-1012/sub")
        assertEquals(parent, nearestExistingAncestor(missing))
        assertEquals(parent, nearestExistingAncestor(parent))
    }

    @Test
    fun `nearestExistingAncestor returns null when nothing exists`() {
        val path = Path.of("E:/nonexistent/a/b")
        assertNull(nearestExistingAncestor(path) { false })
    }

    @Test
    fun `initialSessionDirectory prefers existing preferred directory over fallback and projectBase`(@TempDir root: Path) {
        val project = root.resolve("air").createDirectories()
        val worktreeParent = root.resolve("worktrees/air").createDirectories()
        val ideBase = root.resolve("ide").createDirectories()

        assertEquals(project, initialSessionDirectory(project, worktreeParent.resolve("gone"), ideBase))
    }

    @Test
    fun `initialSessionDirectory falls back to nearest existing ancestor of fallback when preferred is missing`(@TempDir root: Path) {
        val missingPreferred = root.resolve("missing-project")
        val worktreeParent = root.resolve("worktrees/air").createDirectories()
        val missingWorktree = worktreeParent.resolve("ABC-1012")
        val ideBase = root.resolve("ide").createDirectories()

        assertEquals(worktreeParent, initialSessionDirectory(missingPreferred, missingWorktree, ideBase))
    }

    @Test
    fun `initialSessionDirectory falls back to projectBase when neither preferred nor fallback has an existing ancestor`(@TempDir root: Path) {
        val ideBase = root.resolve("ide").createDirectories()
        val missing = Path.of("Z:/definitely-missing/sub")
        val existing = setOf(ideBase)

        assertEquals(ideBase, initialSessionDirectory(missing, missing, ideBase) { it in existing })
    }
}
