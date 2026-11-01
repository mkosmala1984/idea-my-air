package dev.myair.folders

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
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
    private fun apply(changes: String, structure: SessionFolders = tree) =
        FolderChanges.apply(structure, changes, scanned = setOf("s1", "s2"), projects = setOf("/app"), newId = { "new${++ids}" })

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
    fun `a created folder binds to a known project once`() {
        val result = apply("""[{"op":"create","path":"shop/app","project":"/app"}]""")
        assertEquals("/app", result.findByPath("shop/app")!!.dirs.single())
        assertThrows<IllegalArgumentException> { apply("""[{"op":"create","path":"x","project":"/nowhere"}]""") }
        assertThrows<IllegalArgumentException> { apply("""[{"op":"create","path":"x","project":"/app"}]""", result) }
        assertThrows<IllegalArgumentException> { apply("""[{"op":"create","path":"x","project":null}]""") }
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
