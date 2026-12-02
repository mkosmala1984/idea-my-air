package dev.myair.folders

import dev.myair.claude.ClaudeSession
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.LocalDate
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SessionFoldersTest {
    /** shop(migration, fixes), store — the user's own order, not alphabetical. */
    private val tree = SessionFolders()
        .createFolder(null, "shop", "shop")
        .createFolder("shop", "mig", "shop migration")
        .createFolder("shop", "fix", "fixes")
        .createFolder(null, "tf", "store")

    private fun SessionFolders.names(parentId: String? = null) = children(parentId).map { it.name }

    @Test
    fun `new folders go last among their siblings`() {
        assertEquals(listOf("shop", "store"), tree.names())
        assertEquals(listOf("shop migration", "fixes"), tree.names("shop"))
    }

    @Test
    fun `a session is filed in one folder at a time and returns to sessions when unassigned`() {
        val filed = tree.assign("s1", "mig").assign("s1", "fix")
        assertEquals("fix", filed.folderOf("s1"))
        assertTrue(filed.find("mig")!!.items.isEmpty())
        assertNull(filed.assign("s1", null).folderOf("s1"))
    }

    @Test
    fun `deleting a folder returns every session of its subtree to sessions`() {
        val filed = tree.assign("s1", "shop").assign("s2", "fix").assign("s3", "tf")
        assertEquals(2, filed.sessionCount("shop"))
        val deleted = filed.delete("shop")
        assertEquals(listOf("store"), deleted.names())
        assertNull(deleted.folderOf("s1"))
        assertNull(deleted.folderOf("s2"))
        assertEquals("tf", deleted.folderOf("s3"))
    }

    @Test
    fun `a folder moves to a position counted before the move, within and across parents`() {
        assertEquals(listOf("fixes", "shop migration"), tree.moveFolder("mig", "shop", 2).names("shop"))
        assertEquals(listOf("fixes", "shop migration"), tree.moveFolder("fix", "shop", 0).names("shop"))
        val moved = tree.moveFolder("fix", null, 1)
        assertEquals(listOf("shop", "fixes", "store"), moved.names())
        assertEquals(listOf("shop migration"), moved.names("shop"))
        val nested = tree.moveFolder("shop", "tf", 0)
        assertEquals(listOf("store"), nested.names())
        assertEquals(listOf("shop"), nested.names("tf"))
        assertEquals(listOf("shop migration", "fixes"), nested.names("shop"))
    }

    @Test
    fun `a folder cannot move into itself or its descendant`() {
        assertThrows<IllegalArgumentException> { tree.moveFolder("shop", "shop", 0) }
        assertThrows<IllegalArgumentException> { tree.moveFolder("shop", "fix", 0) }
    }

    @Test
    fun `sibling names are unique ignoring case, and names are trimmed and non-blank`() {
        assertThrows<IllegalArgumentException> { tree.createFolder("shop", "x", "Fixes") }
        assertThrows<IllegalArgumentException> { tree.rename("tf", "Shop") }
        assertThrows<IllegalArgumentException> { tree.createFolder("tf", "y", "fixes").moveFolder("y", "shop", 0) }
        assertThrows<IllegalArgumentException> { tree.createFolder(null, "x", " ") }
        assertThrows<IllegalArgumentException> { tree.createFolder(null, "x", " padded") }
        assertTrue(tree.nameTaken("shop", " FIXES "))
        assertTrue(!tree.nameTaken("shop", "fixes", except = "fix"))
    }

    @Test
    fun `operations on a folder another IDE deleted change nothing`() {
        assertSame(tree, tree.createFolder("gone", "x", "x"))
        assertSame(tree, tree.rename("gone", "x"))
        assertSame(tree, tree.delete("gone"))
        assertSame(tree, tree.moveFolder("gone", null, 0))
        assertSame(tree, tree.moveFolder("shop", "gone", 0))
        assertSame(tree, tree.assign("s1", "gone"))
    }

    @Test
    fun `clear carries the folder over to a session no scan has seen, resume does not move anything`() {
        val filed = tree.assign("old", "fix").assign("elsewhere", "tf")
        assertEquals("fix", filed.carryOver("old", "new", scanned = setOf("old")).folderOf("new"))
        assertSame(filed, filed.carryOver("old", "resumed", scanned = setOf("old", "resumed")))
        assertSame(filed, filed.carryOver("old", "elsewhere", scanned = setOf("old")))
        assertSame(filed, filed.carryOver("unfiled", "new", scanned = emptySet()))
    }

    @Test
    fun `json round-trips in the user's order`() {
        val filed = tree.assign("s1", "fix")
        assertEquals(filed, SessionFolders.parse(filed.toJson()))
    }

    @Test
    fun `a project binds to one folder, which holds its sessions filed nowhere else`() {
        val bound = tree.createFolder("tf", "app", "app", dirs = listOf(Path.of("/app").toString())).assign("s2", "fix")
        fun at(id: String) = bound.placeOf(ClaudeSession(id, Path.of("/app"), id, java.time.Instant.EPOCH, emptyList(), emptyList()))
        assertEquals("app", at("s1"))
        assertEquals("fix", at("s2"))
        assertEquals(bound, SessionFolders.parse(bound.toJson()))
        assertThrows<IllegalArgumentException> { bound.createFolder(null, "x", "x", dirs = listOf(Path.of("/app").toString())) }
        assertEquals("x", bound.createFolder(null, "x", "x", dirs = listOf(Path.of("/APP").toString())).projectFolder(Path.of("/APP"))?.id)
        assertNull(bound.delete("tf").placeOf(ClaudeSession("s1", Path.of("/app"), "s1", java.time.Instant.EPOCH, emptyList(), emptyList())))
    }

    @Test
    fun `a bound folder holds the sessions of directories under its project, the most specific binding winning`() {
        val app = Path.of("/app")
        val worktree = app.resolve(".claude/worktrees/a5bbab5e")
        val bound = tree.createFolder(null, "app", "app", dirs = listOf(app.toString()))
        fun at(structure: SessionFolders, cwd: Path) = structure.placeOf(ClaudeSession("s", cwd, "s", java.time.Instant.EPOCH, emptyList(), emptyList()))
        assertEquals("app", at(bound, worktree))
        assertEquals("app", at(bound, worktree.resolve("taskbar")))
        assertNull(at(bound, Path.of("/application")))
        assertNull(at(bound, Path.of("/")))
        assertEquals("wt", at(bound.createFolder(null, "wt", "wt", dirs = listOf(worktree.toString())), worktree))
        assertEquals("wt", at(SessionFolders().createFolder(null, "wt", "wt", dirs = listOf(worktree.toString())).createFolder(null, "app", "app", dirs = listOf(app.toString())), worktree))
        val outside = ClaudeSession("s", Path.of("/worktrees/a5bbab5e"), "s", java.time.Instant.EPOCH, emptyList(), emptyList(), project = app)
        assertEquals("app", bound.placeOf(outside))
    }

    @Test
    fun `a new plan goes into the folder bound to its project, beside a plan bound there, else at the top level`() {
        val app = Path.of("/app")
        val bound = tree.createFolder(null, "app", "app", dirs = listOf(app.toString()))
            .createFolder("shop", "p", "p", dirs = listOf(Path.of("/q").toString()), plan = Plan())
            .createFolder(null, "top", "top", dirs = listOf(Path.of("/t").toString()), plan = Plan())
        assertEquals("app", bound.planParentFor(app))
        assertEquals("app", bound.planParentFor(app.resolve(".claude/worktrees/x")))
        assertEquals("shop", bound.planParentFor(Path.of("/q")))
        assertNull(bound.planParentFor(Path.of("/t")))
        assertNull(bound.planParentFor(Path.of("/elsewhere")))
    }

    @Test
    fun `a version 1 file reads as folders without projects`() {
        assertEquals(SessionFolders().createFolder(null, "a", "a"), SessionFolders.parse("""{"version":1,"folders":[{"id":"a","name":"a","folders":[],"items":[]}]}"""))
    }

    @Test
    fun `a malformed file throws rather than being skipped or repaired`() {
        val folder = """{"id":"a","name":"a","folders":[],"items":[]}"""
        listOf(
            """{"folders":[]}""",
            """{"version":8,"nextId":1,"folders":[],"unfiled":[]}""",
            """{"version":4,"nextId":1,"folders":[]}""",
            """{"version":1,"folders":[{"id":"a","name":"a","folders":[]}]}""",
            """{"version":1,"folders":[{"id":"a","name":"a","folders":[],"items":[{"type":"jira","id":"XYZ-1"}]}]}""",
            """{"version":1,"folders":[$folder,$folder]}""",
            """{"version":1,"folders":[{"id":"a","name":"a","folders":[],"items":[{"type":"session","id":"s"}]},""" +
                """{"id":"b","name":"b","folders":[],"items":[{"type":"session","id":"s"}]}]}""",
            "not json",
        ).forEach { text -> assertThrows<Exception>(text) { SessionFolders.parse(text) } }
    }

    @Test
    fun `the store reads a missing file as empty and keeps a change another IDE wrote in between`(@TempDir root: Path) {
        val file = root.resolve("my-air/structure.json")
        val mine = StructureStore(file)
        assertEquals(SessionFolders(), mine.read())
        mine.update(ChangeSource.UI) { it.createFolder(null, "a", "a") }
        StructureStore(file).update(ChangeSource.UI) { it.createFolder(null, "b", "b") }
        mine.update(ChangeSource.UI) { it.assign("s1", "a") }
        assertEquals(listOf("a", "b"), mine.read().names())
        assertEquals("a", mine.read().folderOf("s1"))
        assertEquals(emptyList(), file.parent.listDirectoryEntries("*.tmp"))
    }

    @Test
    fun `the store refuses to write over a file it cannot read`(@TempDir root: Path) {
        val file = root.resolve("structure.json")
        file.writeText("broken")
        assertThrows<Exception> { StructureStore(file).update(ChangeSource.UI) { it.createFolder(null, "a", "a") } }
        assertEquals("broken", file.toFile().readText())
    }

    private fun briefed(id: String, folder: String?) =
        ClaudeSession(id, Path.of("/app"), id, java.time.Instant.EPOCH, emptyList(), emptyList(), brief = dev.myair.claude.Brief("g", emptyList(), folder = folder))

    private val appTree = tree.createFolder(null, "app", "app", dirs = listOf(Path.of("/app").toString()))

    @Test
    fun `placeOf follows the brief's folder below hand filing and nowhere, above the project`() {
        val s = briefed("s", "fix")
        assertEquals("fix", appTree.placeOf(s))
        assertEquals("shop", appTree.assign("s", "shop").placeOf(s))
        val nowhere = appTree.assign("s", "shop").unfile("s")
        assertNull(nowhere.placeOf(s))
        assertEquals(listOf("s"), nowhere.unfiled)
        assertNull(nowhere.folderOf("s"))
        val refiled = nowhere.assign("s", "fix")
        assertEquals("fix", refiled.placeOf(s))
        assertEquals(emptyList(), refiled.unfiled)
        assertEquals(listOf("s"), nowhere.assign("s", null).unfiled)
        assertEquals("app", appTree.placeOf(briefed("s", null)))
    }

    @Test
    fun `a brief's folder deleted or in a plan folder is ignored, and a renamed one keeps the session`() {
        val s = briefed("s", "fix")
        assertEquals("app", appTree.delete("fix").placeOf(s))
        assertEquals("app", appTree.addPlan("tf").moveFolder("fix", "tf", 0).placeOf(s))
        assertEquals("fix", appTree.rename("fix", "bugs").placeOf(s))
    }

    @Test
    fun `briefFolder finds a folder or creates one level below an existing one`() {
        val (same, found) = tree.briefFolder("Shop/Fixes") { "new" }
        assertSame(tree, same)
        assertEquals("fix", found.id)
        val (created, made) = tree.briefFolder("shop/new") { "n1" }
        assertEquals("n1", made.id)
        assertEquals("shop/new", created.pathOf("n1"))
        listOf("top", "shop/a/b", "shop/").forEach { assertThrows<IllegalArgumentException>(it) { tree.briefFolder(it) { "x" } } }
        val planned = tree.addPlan("shop")
        listOf("shop", "shop/fixes", "shop/new").forEach { assertThrows<IllegalArgumentException>(it) { planned.briefFolder(it) { "x" } } }
    }

    @Test
    fun `version 4 round-trips the unfiled sessions, and version 3 reads with none`() {
        val unfiled = tree.unfile("s1")
        assertEquals(unfiled, SessionFolders.parse(unfiled.toJson()))
        assertEquals(SessionFolders(nextId = 3), SessionFolders.parse("""{"version":3,"nextId":3,"folders":[]}"""))
    }

    @Test
    fun `clear carries a session kept in sessions by hand`() {
        val kept = appTree.unfile("old")
        assertEquals(listOf("old", "new"), kept.carryOver("old", "new", emptySet()).unfiled)
        assertSame(kept, kept.carryOver("old", "seen", setOf("seen")))
    }

    @Test
    fun `a folder name with a control character is refused`() {
        assertThrows<IllegalArgumentException> { tree.briefFolder("shop/a\nb") { "x" } }
    }

    @Test
    fun `a session both filed and unfiled throws`() {
        assertThrows<IllegalArgumentException> { SessionFolders(listOf(Folder("f", "f", items = listOf(Item(SessionFolders.SESSION, "s")))), unfiled = listOf("s")) }
        assertThrows<IllegalArgumentException> { SessionFolders(unfiled = listOf("s", "s")) }
    }

    @Test
    fun `version 4 round-trips a working directory and writes none when unset`() {
        val set = tree.setWorkdir("fix", "/dev/shop")
        assertEquals(set, SessionFolders.parse(set.toJson()))
        assertFalse("workdir" in tree.toJson())
    }

    @Test
    fun `a working directory may repeat and may equal a bound directory, but not be blank`() {
        val shared = tree.bind("shop", "/dev/shop").setWorkdir("fix", "/dev/shop").setWorkdir("tf", "/dev/shop")
        assertEquals("/dev/shop", shared.find("fix")!!.workdir)
        assertThrows<IllegalArgumentException> { tree.setWorkdir("fix", " ") }
    }

    @Test
    fun `the nearest folder with a working directory or a bound one decides, its working directory first`() {
        val f = tree.bind("shop", "/bound").createFolder("fix", "deep", "deep")
        assertEquals("/bound", f.startFolder("deep")!!.startDir)
        val w = f.setWorkdir("fix", "/work")
        assertEquals("fix", w.startFolder("deep")!!.id)
        assertEquals("/work", w.setWorkdir("shop", "/other").startFolder("deep")!!.startDir)
        assertEquals("/other", w.setWorkdir("shop", "/other").startFolder("shop")!!.startDir)
        assertEquals("/gone", tree.setWorkdir("tf", "/gone").startFolder("tf")!!.startDir)
        assertNull(tree.startFolder("tf"))
    }

    /** Plan p holds M1 with T2, plan q holds M3 with T4. */
    private val plans = SessionFolders()
        .createFolder(null, "p", "p").addPlan("p").addMilestone("p", "m").addTask("M1", "t")
        .createFolder(null, "q", "q").addPlan("q").addMilestone("q", "m").addTask("M3", "t")

    private val today = LocalDate.of(2026, 11, 18)

    private fun SessionFolders.plan(id: String) = find(id)!!.plan!!

    @Test
    fun `requirements, decisions and blockers are numbered per plan and prefix, never reused after a delete`() {
        val two = plans.addRequirement("p", "a", EvalKind.CODE).addRequirement("p", "b", EvalKind.JUDGE)
        assertEquals(listOf("R1", "R2"), two.plan("p").requirements.map { it.id })
        val again = two.deleteEntry("p", "R2").addRequirement("p", "c", EvalKind.ASSERT)
        assertEquals(listOf("R1", "R3"), again.plan("p").requirements.map { it.id })
        assertEquals(listOf("D1"), again.addDecision("p", "d", today).plan("p").decisions.map { it.id })
        val q = again.addQuestion("p", "q1?", today).deleteEntry("p", "Q1").addQuestion("p", "q2?", today)
        assertEquals(listOf("Q2"), q.plan("p").questions.map { it.id })
        assertEquals(listOf("R1"), again.addRequirement("q", "x", EvalKind.CODE).plan("q").requirements.map { it.id })
    }

    @Test
    fun `restore keeps the higher next of each plan and prefix`() {
        val snapshot = plans
        val later = plans.addRequirement("p", "a", EvalKind.CODE).addRequirement("p", "b", EvalKind.CODE)
        val restored = later.restore(snapshot)
        assertTrue(restored.plan("p").requirements.isEmpty())
        assertEquals(listOf("R3"), restored.addRequirement("p", "c", EvalKind.CODE).plan("p").requirements.map { it.id })
    }

    @Test
    fun `deleting a task drops it from requirements`() {
        val required = plans.addRequirement("p", "a", EvalKind.CODE, listOf("T2"))
        assertEquals(listOf("T2"), required.plan("p").requirements.single().tasks)
        assertEquals(emptyList(), required.deletePlanItem("T2").plan("p").requirements.single().tasks)
        val closed = required.editTask("T2") { it.copy(status = PlanStatus.DONE) }.deletePlanItem("M1")
        assertEquals(emptyList(), closed.plan("p").requirements.single().tasks)
    }

    @Test
    fun `a requirement may name only tasks of its plan`() {
        assertThrows<IllegalArgumentException> { plans.addRequirement("p", "x", EvalKind.CODE, listOf("T4")) }
        val required = plans.addRequirement("p", "x", EvalKind.CODE, listOf("T2"))
        assertThrows<IllegalArgumentException> { required.editRequirement("p", "R1") { it.copy(tasks = listOf("T9")) } }
    }

    @Test
    fun `entry edits on a gone folder or entry change nothing`() {
        val full = plans.addRequirement("p", "a", EvalKind.CODE).addDecision("p", "d", today).addBlocker("p", "b", today)
        listOf("R9", "D9", "B9").forEach { assertSame(full, full.deleteEntry("p", it), it) }
        assertSame(full, full.editRequirement("p", "R9") { it.copy(text = "x") })
        assertSame(full, full.editDecision("p", "D9") { it.copy(text = "x") })
        assertSame(full, full.editBlocker("p", "B9") { it.copy(resolved = true) })
        assertSame(full, full.editBlocker("q", "B1") { it.copy(resolved = true) })
        assertSame(full, full.addRequirement("gone", "a", EvalKind.CODE))
        assertSame(full, full.deleteEntry("gone", "R1"))
        assertThrows<IllegalArgumentException> { full.deleteEntry("p", "T2") }
    }

    @Test
    fun `an entry edit naming an id of another kind throws`() {
        val full = plans.addRequirement("p", "a", EvalKind.CODE).addDecision("p", "d", today)
        assertThrows<IllegalArgumentException> { full.editBlocker("p", "R1") { it.copy(resolved = true) } }
        assertThrows<IllegalArgumentException> { full.editRequirement("p", "D1") { it.copy(text = "x") } }
        assertThrows<IllegalArgumentException> { full.editDecision("p", "R1") { it.copy(text = "x") } }
    }

    @Test
    fun `a blocker on a plan with no review starts one not done`() {
        val blocked = plans.addBlocker("p", "b", today)
        assertEquals(Review(ReviewStatus.NOT_DONE, null, "2026-11-18", listOf(Blocker("B1", "b"))), blocked.plan("p").review)
        assertEquals(Review(ReviewStatus.DONE, "abc1234", "2026-11-18", listOf(Blocker("B1", "b"))), blocked.setReview("p", ReviewStatus.DONE, "abc1234", today).plan("p").review)
    }

    @Test
    fun `a structure without new plan fields is written as version 4 and reads back equal`() {
        val json = plans.toJson()
        assertEquals(plans, SessionFolders.parse(json))
        assertTrue("\"version\": 4" in json, json)
        listOf("constraints", "decisions", "requirements", "review", "next\"").forEach { assertFalse("\"$it" in json, it) }
        val v4 = json.replace("\"milestones\"", "\"constraints\": \"c\", \"milestones\"")
        assertThrows<IllegalArgumentException> { SessionFolders.parse(v4) }
    }

    @Test
    fun `a plan with new fields is written as version 5 and reads back equal`() {
        val full = plans.setConstraints("p", "no new deps").addDecision("p", "Gson", today, "s1")
            .addRequirement("p", "a", EvalKind.QUESTIONS, listOf("T2")).editRequirement("p", "R1") { it.copy(evidence = listOf("commit abc1234")) }
            .addBlocker("p", "b", today).editBlocker("p", "B1") { it.copy(resolved = true) }
        val json = full.toJson()
        assertEquals(full, SessionFolders.parse(json))
        assertTrue("\"version\": 5" in json, json)
        assertTrue(full.plan("p").usesVersion5)
        assertFalse(full.plan("q").usesVersion5)
    }

    @Test
    fun `version 5 rejects unknown plan keys`() {
        val text = """{"version":5,"nextId":2,"folders":[{"id":"p","name":"p","folders":[],"items":[],"dirs":[],"plan":{"milestones":[],"extra":1}}],"unfiled":[]}"""
        val e = assertThrows<IllegalArgumentException> { SessionFolders.parse(text) }
        assertTrue("extra" in e.message!!, e.message)
    }

    @Test
    fun `a plan with questions or a revoked decision is written as version 7 and reads back equal`() {
        val withQuestion = plans.addQuestion("p", "Use SQLite?", today, "s1").editQuestion("p", "Q1") { it.copy(resolved = true) }
        val qJson = withQuestion.toJson()
        assertEquals(withQuestion, SessionFolders.parse(qJson))
        assertTrue("\"version\": 7" in qJson, qJson)
        assertTrue(withQuestion.plan("p").usesVersion7)
        assertFalse(withQuestion.plan("q").usesVersion7)
        assertTrue("\"version\": 7" in withQuestion.toExternalJson())

        val revoked = plans.addDecision("p", "Use XML", today).editDecision("p", "D1") { it.copy(status = DecisionStatus.REVOKED) }
        val rJson = revoked.toJson()
        assertEquals(revoked, SessionFolders.parse(rJson))
        assertTrue("\"version\": 7" in rJson, rJson)
        assertTrue("\"status\": \"revoked\"" in rJson, rJson)
        assertEquals(revoked.plan("p"), PlanFilesStore.parsePlan(PlanFilesStore.serializePlan(revoked.plan("p"))))

        val activeOnly = plans.addDecision("p", "Use Gson", today)
        val aJson = activeOnly.toJson()
        assertTrue("\"version\": 5" in aJson, aJson)
        assertTrue("\"version\": 6" in activeOnly.toExternalJson())
        assertFalse("\"status\": \"active\"" in aJson, aJson)
        assertFalse("\"status\": \"active\"" in PlanFilesStore.serializePlan(activeOnly.plan("p")))
        assertEquals(DecisionStatus.ACTIVE, SessionFolders.parse(aJson).plan("p").decisions.single().status)
    }
}
