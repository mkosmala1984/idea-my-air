package dev.myair.folders

import org.junit.jupiter.api.Test
import dev.myair.mcp.treeJson
import com.google.gson.Gson
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FolderChangesTest {
    private val tree = SessionFolders()
        .createFolder(null, "shop", "shop")
        .createFolder("shop", "mig", "shop migration")
        .createFolder("shop", "fix", "fixes")
        .createFolder(null, "tf", "store")
        .assign("s1", "fix")

    private var ids = 0
    private fun applied(changes: String, structure: SessionFolders = tree, reviews: Set<String> = emptySet(), canvases: Set<String> = emptySet()) =
        FolderChanges.apply(structure, changes, scanned = setOf("s1", "s2"), projects = setOf("/app", "/web"), reviews, canvases, newId = { "new${++ids}" })

    private fun apply(changes: String, structure: SessionFolders = tree) = applied(changes, structure).folders

    private fun SessionFolders.names(path: String? = null) = (path?.let { findByPath(it)!!.folders } ?: folders).map { it.name }

    @Test
    fun `changes apply in order, later ones addressing what earlier ones created or renamed`() {
        val result = apply(
            """[{"op":"create","path":"experiments"},
                {"op":"create","path":"experiments/spikes"},
                {"op":"assign","session":"s2","path":"Experiments/SPIKES"},
                {"op":"rename","path":"shop/fixes","name":"bugs"},
                {"op":"assign","session":"s1","path":"shop/bugs"}]""",
        )
        assertEquals(listOf("shop", "store", "experiments"), result.names())
        assertEquals("experiments/spikes", result.pathOf(result.folderOf("s2")!!))
        assertEquals("shop/bugs", result.pathOf(result.folderOf("s1")!!))
    }

    @Test
    fun `a created folder binds known directories, each to one folder`() {
        val result = apply("""[{"op":"create","path":"shop/app","dirs":["/app","/web"]}]""")
        assertEquals(listOf("/app", "/web"), result.findByPath("shop/app")!!.dirs)
        assertThrows<IllegalArgumentException> { apply("""[{"op":"create","path":"x","dirs":["/nowhere"]}]""") }
        assertThrows<IllegalArgumentException> { apply("""[{"op":"create","path":"x","dirs":["/app"]}]""", result) }
        assertThrows<IllegalArgumentException> { apply("""[{"op":"create","path":"x","dirs":"/app"}]""") }
        assertThrows<IllegalArgumentException> { apply("""[{"op":"create","path":"x","project":"/app"}]""") }
    }

    @Test
    fun `set_workdir sets, replaces and clears an existing directory, as Path spells it`(@TempDir dir: Path) {
        fun json(path: Any) = Gson().toJson(path.toString())
        val set = apply("""[{"op":"set_workdir","path":"shop","dir":${json("$dir${File.separator}")}},{"op":"set_workdir","path":"store","dir":${json(dir)}}]""")
        assertEquals(dir.toString(), set.findByPath("shop")!!.workdir)
        assertEquals(dir.toString(), set.findByPath("store")!!.workdir)
        assertNull(apply("""[{"op":"set_workdir","path":"shop","dir":null}]""", set).findByPath("shop")!!.workdir)
        assertThrows<IllegalArgumentException> { apply("""[{"op":"set_workdir","path":"shop","dir":${json(dir.resolve("gone"))}}]""") }
        assertThrows<IllegalArgumentException> { apply("""[{"op":"set_workdir","path":"nope","dir":null}]""") }
        assertThrows<IllegalArgumentException> { apply("""[{"op":"set_workdir","path":"shop"}]""") }
    }

    @Test
    fun `set_workdir refuses a relative directory, though one resolves against the IDE's own`() {
        assertThrows<IllegalArgumentException> { apply("""[{"op":"set_workdir","path":"shop","dir":"src"}]""") }
    }

    @Test
    fun `bind and unbind move a directory between folders`() {
        val bound = apply("""[{"op":"bind","path":"shop","dir":"/app"},{"op":"unbind","dir":"/app"},{"op":"bind","path":"store","dir":"/app"}]""")
        assertEquals(listOf("/app"), bound.findByPath("store")!!.dirs)
        assertTrue(bound.findByPath("shop")!!.dirs.isEmpty())
        assertThrows<IllegalArgumentException> { apply("""[{"op":"unbind","dir":"/app"}]""") }
        assertThrows<IllegalArgumentException> { apply("""[{"op":"bind","path":"shop","dir":"/nowhere"}]""") }
    }

    @Test
    fun `a plan folder is created or added, never inside another`() {
        val planned = apply("""[{"op":"create","path":"p","plan":true},{"op":"add_plan","path":"shop"}]""")
        assertEquals(Plan(), planned.findByPath("p")!!.plan)
        assertEquals(Plan(), planned.findByPath("shop")!!.plan)
        listOf(
            """[{"op":"create","path":"shop/fixes/x","plan":true}]""" to "lies in a plan folder",
            """[{"op":"add_plan","path":"shop/fixes"}]""" to "has a plan, lies in a plan folder or holds one",
            """[{"op":"move","path":"p","to":"shop"}]""" to "holds another plan folder",
        ).forEach { (changes, message) ->
            val error = assertThrows<IllegalArgumentException>(changes) { apply(changes, planned) }
            assertTrue(message in error.message!!, "'$message' not in '${error.message}'")
        }
    }

    @Test
    fun `a canvas folder is created or added, its id returned, while the plain folders stay plain`() {
        val result = applied("""[{"op":"create","path":"shop/board","canvas":true},{"op":"create","path":"shop/plain"},{"op":"add_canvas","path":"store"}]""")
        val board = result.folders.findByPath("shop/board")!!.id
        assertEquals(setOf(board, "tf"), result.canvases)
        // What my_air_folders_get shows once their canvas.json is written: kind canvas on those two only.
        val kinds = Regex(""""path":\s*"([^"]+)",\s*"kind":\s*"(\w+)"""").findAll(result.folders.treeJson(canvases = result.canvases)).associate { it.groupValues[1] to it.groupValues[2] }
        assertEquals(mapOf("shop/board" to "canvas", "store" to "canvas"), kinds)
        assertEquals(emptySet(), applied("""[{"op":"create","path":"x","canvas":false}]""").canvases)
        // A canvas created and deleted in the same list leaves no canvas behind.
        assertEquals(emptySet(), applied("""[{"op":"create","path":"x","canvas":true},{"op":"delete","path":"x"}]""").canvases)
    }

    @Test
    fun `a canvas folder goes where the tree's New Canvas may put one, in a plan folder but never in a review or canvas folder, holding no other kind`() {
        val base = tree.createFolder(null, "p", "plan", plan = Plan()).createFolder(null, "r", "Review: a").createFolder(null, "c", "Canvas: a")
            .createFolder("c", "cin", "inside").createFolder("shop", "np", "nested plan", plan = Plan())
        fun kinds(changes: String) = applied(changes, base, reviews = setOf("r"), canvases = setOf("c"))
        assertEquals(1, kinds("""[{"op":"create","path":"plan/board","canvas":true}]""").canvases.size)
        listOf(
            """[{"op":"create","path":"Review: a/x","canvas":true}]""" to "would lie in review folder 'Review: a'",
            """[{"op":"create","path":"Canvas: a/x","canvas":true}]""" to "would lie in canvas folder 'Canvas: a'",
            """[{"op":"create","path":"x","canvas":true,"plan":true}]""" to "would be a plan in canvas folder 'x'",
            """[{"op":"add_canvas","path":"plan"}]""" to "would be a plan in canvas folder 'plan'",
            """[{"op":"add_canvas","path":"shop"}]""" to "would be a plan in canvas folder 'shop'",
            """[{"op":"add_canvas","path":"Canvas: a/inside"}]""" to "would lie in canvas folder 'Canvas: a'",
            """[{"op":"add_canvas","path":"Review: a"}]""" to "'Review: a' is a review or canvas folder",
            """[{"op":"add_canvas","path":"Canvas: a"}]""" to "'Canvas: a' is a review or canvas folder",
            """[{"op":"create","path":"x","canvas":true},{"op":"create","path":"x/y","canvas":true}]""" to "would lie in canvas folder 'x'",
            """[{"op":"create","path":"x","canvas":"yes"}]""" to "'canvas' must be true or false",
        ).forEach { (changes, message) ->
            val error = assertThrows<IllegalArgumentException>(changes) { kinds(changes) }
            assertTrue(message in error.message!!, "'$message' not in '${error.message}'")
        }
    }

    @Test
    fun `a move puts the folder at the final index among its new siblings, last by default`() {
        assertEquals(listOf("fixes", "shop migration"), apply("""[{"op":"move","path":"shop/shop migration","to":"shop","index":1}]""").names("shop"))
        assertEquals(listOf("fixes", "shop migration"), apply("""[{"op":"move","path":"shop/fixes","to":"shop","index":0}]""").names("shop"))
        assertEquals(listOf("shop", "store", "fixes"), apply("""[{"op":"move","path":"shop/fixes","to":null}]""").names())
        assertEquals(listOf("fixes", "shop", "store"), apply("""[{"op":"move","path":"shop/fixes","to":null,"index":0}]""").names())
    }

    @Test
    fun `delete returns sessions to sessions and assign with null path unfiles`() {
        assertNull(apply("""[{"op":"delete","path":"shop"}]""").folderOf("s1"))
        assertNull(apply("""[{"op":"assign","session":"s1","path":null}]""").folderOf("s1"))
    }

    @Test
    fun `any invalid change rejects the whole list, naming the change`() {
        listOf(
            """not json""" to "not JSON",
            """{"op":"delete"}""" to "JSON array",
            """[{"op":"explode","path":"shop"}]""" to "unknown op",
            """[{"op":"delete","path":"shop","force":true}]""" to "unknown fields [force]",
            """[{"op":"delete","path":"nowhere"}]""" to "no folder 'nowhere'",
            """[{"op":"create","path":"a/b"}]""" to "no folder 'a'",
            """[{"op":"create","path":"shop/FIXES"}]""" to "already exists",
            """[{"op":"assign","session":"ghost","path":"shop"}]""" to "no session 'ghost'",
            """[{"op":"assign","session":"s1"}]""" to "'path' is missing",
            """[{"op":"move","path":"shop","to":"shop/fixes"}]""" to "cannot move into itself",
            """[{"op":"move","path":"shop","to":null,"index":5}]""" to "index 5 outside 0..1",
            """[{"op":"rename","path":"shop","name":"a/b"}]""" to "bad folder name",
            """[{"op":"rename","path":"shop","name":"store"}]""" to "duplicate folder names",
            """[{"op":"create","path":"ok"},{"op":"delete","path":"missing"}]""" to "change 2",
        ).forEach { (changes, message) ->
            val error = assertThrows<IllegalArgumentException>(changes) { apply(changes) }
            assertTrue(message in error.message!!, "'$message' not in '${error.message}'")
        }
    }
}
