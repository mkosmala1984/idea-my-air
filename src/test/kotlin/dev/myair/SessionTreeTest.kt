package dev.myair

import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SessionTreeTest {
    private fun session(id: String, cwd: String, time: Long) = ClaudeSession(id, Path.of(cwd), "title $id", FileTime.fromMillis(time), emptyList(), emptyList())

    // Newest first, as the scanner returns them.
    private val sessions = listOf(session("s3", "/shop", 3), session("s2", "/tf", 2), session("s1", "/shop", 1))

    private val structure = SessionFolders()
        .createFolder(null, "shop", "shop")
        .createFolder("shop", "fix", "fixes")
        .createFolder(null, "empty", "experiments")
        .assign("s1", "shop").assign("s3", "shop").assign("gone", "fix")

    /** The tree as `item(children), item`, so a whole tree compares in one assertion. */
    private fun shape(node: DefaultMutableTreeNode): String = node.children().toList().joinToString(", ") { child ->
        (child as DefaultMutableTreeNode).let { "${it.userObject}" + if (it.childCount > 0) "(${shape(it)})" else "" }
    }

    @Test
    fun `filed sessions sit in their folder newest first, the rest under sessions, missing ones are not shown`() {
        val root = foldersTree(structure, sessions, "")
        assertEquals("shop(fix, s3, s1), empty, sessions(${Path.of("/tf")}(s2))", shape(root))
    }

    @Test
    fun `a filter keeps matching sessions and their folders, hides empty folders, and always keeps sessions`() {
        assertEquals("shop(s1), sessions", shape(foldersTree(structure, sessions, "title s1")))
    }

    @Test
    fun `a dropped folder goes before the folder it lands in front of, last above sessions, or last inside a folder`() {
        val root = foldersTree(structure, sessions, "")
        val shop = TreePath(arrayOf(root, root.getChildAt(0)))
        fun drop(id: String, path: TreePath, childIndex: Int) = dropChange(structure, listOf(structure.find(id)!!), path, childIndex)
        fun names(drop: Drop?, parentId: String?) = drop!!.change(structure).children(parentId).map { it.name }
        assertEquals(listOf("experiments", "shop"), names(drop("shop", TreePath(root), 2), null))
        assertEquals(listOf("experiments", "shop"), names(drop("empty", TreePath(root), 0), null))
        assertEquals(listOf("fixes", "experiments"), names(drop("empty", shop, -1), "shop"))
        assertEquals(listOf("shop", "fixes", "experiments"), names(drop("fix", TreePath(root), 1), null))
        assertNull(drop("shop", shop, -1))
        assertNull(dropChange(structure.createFolder(null, "f2", "fixes"), listOf(structure.find("fix")!!), TreePath(root), 0))
        assertNull(dropChange(structure.createFolder(null, "f2", "Fixes"), listOf(Folder("f2", "Fixes")), shop, -1))
    }

    @Test
    fun `a folder drop shows where the folder lands, not where the pointer is`() {
        val root = foldersTree(structure, sessions, "")
        val shop = TreePath(arrayOf(root, root.getChildAt(0)))
        fun drop(path: TreePath, childIndex: Int) = dropChange(structure, listOf(structure.find("empty")!!), path, childIndex)!!
        fun shown(path: TreePath, childIndex: Int) = drop(path, childIndex).let { it.path to it.childIndex }
        // Below `sessions` at the end of the tree: the folder goes last above `sessions`, so the line is there too.
        assertEquals(TreePath(root) to 2, shown(TreePath(root), 3))
        assertEquals(listOf("shop", "experiments"), drop(TreePath(root), 3).change(structure).children(null).map { it.name })
        assertEquals(TreePath(root) to 0, shown(TreePath(root), 0))
        // Between shop's sessions: the folder goes after shop's last subfolder.
        assertEquals(shop to 1, shown(shop, 2))
        assertEquals(shop to -1, shown(shop, -1))
    }

    @Test
    fun `dropped sessions are filed in the folder they land on, shown as that folder, refused between top-level rows`() {
        val root = foldersTree(structure, sessions, "")
        val dragged = listOf(sessions[1], sessions[2])
        val shop = TreePath(arrayOf(root, root.getChildAt(0)))
        val onSession = dropChange(structure, dragged, shop.pathByAddingChild(root.getChildAt(0).getChildAt(1)), -1)!!
        assertEquals(listOf("shop", "shop"), dragged.map { onSession.change(structure).folderOf(it.id) })
        assertEquals(shop to -1, onSession.path to onSession.childIndex)
        val unfiled = TreePath(arrayOf(root, root.getChildAt(2)))
        val underSessions = dropChange(structure, dragged, unfiled.pathByAddingChild(root.getChildAt(2).getChildAt(0)), 0)!!
        assertEquals(listOf(null, null), dragged.map { underSessions.change(structure).folderOf(it.id) })
        assertEquals(unfiled to -1, underSessions.path to underSessions.childIndex)
        assertNull(dropChange(structure, dragged, TreePath(root), 1))
    }

    @Test
    fun `new sessions go to the folder of the selected folder or session, and nowhere under sessions`() {
        val root = foldersTree(structure, sessions, "")
        fun pathTo(vararg indices: Int) = TreePath(indices.fold(listOf(root)) { nodes, i -> nodes + nodes.last().getChildAt(i) as DefaultMutableTreeNode }.toTypedArray())
        assertEquals("fix", targetFolder(pathTo(0, 0)))
        assertEquals("shop", targetFolder(pathTo(0, 1)))
        assertEquals("empty", targetFolder(pathTo(1)))
        assertNull(targetFolder(pathTo(2, 0, 0)))
    }
}
