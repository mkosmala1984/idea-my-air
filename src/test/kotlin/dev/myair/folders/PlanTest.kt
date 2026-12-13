package dev.myair.folders

import dev.myair.claude.Brief
import dev.myair.claude.ClaudeSession
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PlanTest {
    /** Plan folder shop (bound to /shop, /shop-front) with a subfolder; M1 holds T2 and T3, M4 is empty. */
    private val structure = SessionFolders()
        .createFolder(null, "shop", "shop", dirs = listOf(Path.of("/shop").toString(), Path.of("/shop-front").toString()))
        .createFolder("shop", "sub", "sub")
        .createFolder(null, "other", "other")
        .addPlan("shop")
        .addMilestone("shop", "Export")
        .addTask("M1", "Fields")
        .addTask("M1", "Checks")
        .addMilestone("shop", "Import")

    private fun SessionFolders.plan() = find("shop")!!.plan!!
    private fun SessionFolders.tasksOf(milestone: String) = findMilestone(milestone)!!.second.tasks.map { it.id }

    private fun session(id: String, cwd: String, planTask: String? = null) =
        ClaudeSession(id, Path.of(cwd), id, Instant.EPOCH, emptyList(), emptyList(), Brief("g", emptyList(), planTask))

    @Test
    fun `milestones and tasks take ids from one counter that never goes back`() {
        assertEquals(listOf("M1", "M4"), structure.plan().milestones.map { it.id })
        assertEquals(listOf("T2", "T3"), structure.tasksOf("M1"))
        val again = structure.deletePlanItem("T3").addTask("M1", "New")
        assertEquals(listOf("T2", "T5"), again.tasksOf("M1"))
        assertEquals(6, again.nextId)
    }

    @Test
    fun `restoring an older snapshot keeps the counter, so no id comes back`() {
        val before = SessionFolders().createFolder(null, "shop", "shop")
        val restored = structure.restore(before)
        assertEquals(before.folders, restored.folders)
        assertEquals("M5", restored.addPlan("shop").addMilestone("shop", "x").find("shop")!!.plan!!.milestones.single().id)
    }

    @Test
    fun `tasks and milestones move to their final index, tasks across milestones of one plan`() {
        assertEquals(listOf("T3", "T2"), structure.moveTask("T2", "M1", 1).tasksOf("M1"))
        val moved = structure.moveTask("T3", "M4", 0)
        assertEquals(listOf("T2"), moved.tasksOf("M1"))
        assertEquals(listOf("T3"), moved.tasksOf("M4"))
        assertEquals(listOf("M4", "M1"), structure.moveMilestone("M1", 1).plan().milestones.map { it.id })
        val elsewhere = structure.addPlan("other").addMilestone("other", "x")
        assertThrows<IllegalArgumentException> { elsewhere.moveTask("T2", "M5", 0) }
    }

    @Test
    fun `a milestone is deleted only once its tasks are closed, and a plan removed only when empty`() {
        assertThrows<IllegalArgumentException> { structure.deletePlanItem("M1") }
        val closed = structure.editTask("T2") { it.copy(status = PlanStatus.DONE) }.editTask("T3") { it.copy(status = PlanStatus.CANCELED) }
        assertEquals(listOf("M4"), closed.deletePlanItem("M1").plan().milestones.map { it.id })
        assertThrows<IllegalArgumentException> { structure.removePlan("shop") }
        assertNull(structure.deletePlanItem("T2").deletePlanItem("T3").deletePlanItem("M1").deletePlanItem("M4").removePlan("shop").find("shop")!!.plan)
    }

    @Test
    fun `a plan with constraints, decisions, requirements or a review is not removed`() {
        val empty = structure.deletePlanItem("T2").deletePlanItem("T3").deletePlanItem("M1").deletePlanItem("M4")
        assertTrue(empty.plan().removable)
        listOf(
            empty.setConstraints("shop", "c"),
            empty.addDecision("shop", "d", LocalDate.of(2026, 11, 18)),
            empty.addQuestion("shop", "q?", LocalDate.of(2026, 11, 18)),
            empty.addRequirement("shop", "r", EvalKind.CODE),
            empty.setReview("shop", ReviewStatus.NOT_DONE, null, LocalDate.of(2026, 11, 18)),
        ).forEach { folders ->
            assertFalse(folders.plan().removable)
            val error = assertThrows<IllegalArgumentException> { folders.removePlan("shop") }
            assertTrue("not empty" in error.message!!, error.message)
        }
    }

    @Test
    fun `requirement and blocker texts are one line, constraints not blank and a requirement's tasks distinct`() {
        val milestones = listOf(Milestone("M1", "m", tasks = listOf(PlanTask("T2", "t"))))
        fun review(text: String) = Review(ReviewStatus.DONE, null, "2026-11-18", listOf(Blocker("B1", text)))
        Plan(milestones = milestones, constraints = "c", requirements = listOf(Requirement("R1", "r", EvalKind.CODE, listOf("T2"))), review = review("b"), next = mapOf("R" to 2, "B" to 2))
        listOf(
            { Plan(requirements = listOf(Requirement("R1", "a\nb", EvalKind.CODE)), next = mapOf("R" to 2)) },
            { Plan(requirements = listOf(Requirement("R1", "a\rb", EvalKind.CODE)), next = mapOf("R" to 2)) },
            { Plan(review = review("a\nb"), next = mapOf("B" to 2)) },
            { Plan(constraints = " ") },
            { Plan(milestones = milestones, requirements = listOf(Requirement("R1", "r", EvalKind.CODE, listOf("T2", "T2"))), next = mapOf("R" to 2)) },
        ).forEach { assertThrows<IllegalArgumentException> { it() } }
    }

    @Test
    fun `a plan folder cannot lie in another`() {
        assertFalse(structure.canAddPlan("sub"))
        assertThrows<IllegalArgumentException> { structure.addPlan("sub") }
        val planned = structure.addPlan("other")
        assertFalse(planned.canHold("shop", planned.find("other")!!))
        assertThrows<IllegalArgumentException> { planned.moveFolder("other", "sub", 0) }
        assertTrue(planned.canHold("shop", planned.find("sub")!!))
        assertFalse(structure.createFolder("sub", "inner", "inner").let { it.canAddPlan("shop") })
    }

    @Test
    fun `a session shows under the task its brief names, in that plan folder, whatever folder it is filed in`() {
        val filed = structure.assign("s1", "other")
        assertEquals("shop" to "T2", filed.taskOf(session("s1", "/x", "T2"))?.let { it.first.id to it.second.id })
        assertEquals("shop", filed.placeOf(session("s1", "/x", "T2")))
        assertEquals("other", filed.placeOf(session("s1", "/x", "T99")))
        assertEquals("shop", filed.placeOf(session("s2", "/shop-front/wt")))
        assertEquals(listOf("shop"), filed.planFoldersOf(Path.of("/shop-front")).map { it.id })
        assertEquals(listOf("shop"), filed.bind("sub", Path.of("/shop/sub").toString()).planFoldersOf(Path.of("/shop/sub")).map { it.id })
        assertEquals(emptyList(), filed.planFoldersOf(Path.of("/elsewhere")))
    }

    @Test
    fun `a directory has every plan folder inside its bound folder, in tree order`() {
        val air = SessionFolders()
            .createFolder(null, "air", "air", dirs = listOf(Path.of("/air").toString()))
            .createFolder("air", "a", "a", plan = Plan(null, emptyList()))
            .createFolder("air", "fixes", "fixes")
            .createFolder("fixes", "b", "b", plan = Plan(null, emptyList()))
            .createFolder(null, "c", "c", plan = Plan(null, emptyList()))
        assertEquals(listOf("a", "b"), air.planFoldersOf(Path.of("/air/.claude/worktrees/x")).map { it.id })
        assertEquals(emptyList(), air.unbind(Path.of("/air").toString()).planFoldersOf(Path.of("/air")))
    }

    @Test
    fun `a directory also has the plan folders working in it, after those of its bound folder`() {
        val air = SessionFolders()
            .createFolder(null, "air", "air", dirs = listOf(Path.of("/air").toString()))
            .createFolder("air", "a", "a", plan = Plan(null, emptyList()))
            .createFolder(null, "p", "p", plan = Plan(null, emptyList())).setWorkdir("p", Path.of("/air").toString())
            .createFolder(null, "q", "q", plan = Plan(null, emptyList())).setWorkdir("q", Path.of("/air-web").toString())
            .createFolder(null, "plain", "plain").setWorkdir("plain", Path.of("/air").toString())
        assertEquals(listOf("a", "p"), air.planFoldersOf(Path.of("/air/.claude/worktrees/x")).map { it.id })
        assertEquals(listOf("p"), air.unbind(Path.of("/air").toString()).planFoldersOf(Path.of("/air")).map { it.id })
        assertEquals(listOf("a", "p"), air.setWorkdir("a", Path.of("/air").toString()).planFoldersOf(Path.of("/air")).map { it.id })
    }

    @Test
    fun `operations on what another IDE removed change nothing`() {
        assertSame(structure, structure.addTask("M99", "x"))
        assertSame(structure, structure.addMilestone("gone", "x"))
        assertSame(structure, structure.editTask("T99") { it })
        assertSame(structure, structure.moveTask("T99", "M1", 0))
        assertSame(structure, structure.deletePlanItem("M99"))
        assertSame(structure, structure.bind("gone", "/x"))
    }

    @Test
    fun `a directory binds to one folder and unbinds from it`() {
        assertThrows<IllegalArgumentException> { structure.bind("other", Path.of("/shop").toString()) }
        val moved = structure.unbind(Path.of("/shop").toString()).bind("other", Path.of("/shop").toString())
        assertEquals("other", moved.projectFolder(Path.of("/shop"))?.id)
        assertEquals("shop", moved.projectFolder(Path.of("/shop-front"))?.id)
    }

    @Test
    fun `json round-trips plans, and a version 2 file reads its project as one directory`() {
        assertFalse("description" in structure.toJson(), "a file without descriptions stays readable by builds before them")
        val edited = structure.editTask("T2") { it.copy(status = PlanStatus.IN_PROGRESS, next = "map the rest", description = "# Map\n\n\"all\" <fields>") }
            .editMilestone("M1") { it.copy(description = "m") }.setDescription("shop", "migrate")
        assertEquals(edited, SessionFolders.parse(edited.toJson()))
        assertTrue("\"in_progress\"" in edited.toJson())
        assertEquals(
            SessionFolders().createFolder(null, "a", "a", dirs = listOf("/app")),
            SessionFolders.parse("""{"version":2,"folders":[{"id":"a","name":"a","folders":[],"items":[],"project":"/app"}]}"""),
        )
    }

    @Test
    fun `a malformed plan throws`() {
        fun file(plan: String, nextId: Int = 9) = """{"version":3,"nextId":$nextId,"folders":[{"id":"a","name":"a","folders":[],"items":[],"dirs":[],"plan":$plan}]}"""
        val task = """{"id":"T2","title":"t","status":"pending"}"""
        SessionFolders.parse(file("""{"milestones":[{"id":"M1","title":"m","done":false,"tasks":[$task]}]}"""))
        listOf(
            file("""{"milestones":[{"id":"M1","title":"m","done":false,"tasks":[$task]}]}""", nextId = 2),
            file("""{"milestones":[{"id":"T1","title":"m","done":false,"tasks":[]}]}"""),
            file("""{"milestones":[{"id":"M1","title":"m","done":false,"tasks":[{"id":"T2","title":"t","status":"started"}]}]}"""),
            file("""{"milestones":[{"id":"M1","title":"m","done":false,"tasks":[$task,$task]}]}"""),
            file("""{"milestones":[],"owner":"x"}"""),
            """{"version":3,"folders":[]}""",
            """{"version":2,"nextId":1,"folders":[]}""",
        ).forEach { text -> assertThrows<Exception>(text) { SessionFolders.parse(text) } }
    }

    @Test
    fun `a requirement is unproven without evidence, not done with any not done item, else proven`() {
        assertEquals(RequirementStatus.UNPROVEN, Requirement("R1", "x", EvalKind.CODE).status)
        assertEquals(RequirementStatus.PROVEN, Requirement("R1", "x", EvalKind.CODE, evidence = listOf("commit abc1234")).status)
        assertEquals(RequirementStatus.NOT_DONE, Requirement("R1", "x", EvalKind.CODE, evidence = listOf("commit abc1234", "not done: sandbox walk not run")).status)
    }

    @Test
    fun `evidence must be one of the four formats exactly`() {
        listOf("test PlanFilesTest › a plan without a manager", "commit 4c91271d91", "checked: opened the plan", "not done: no sandbox").forEach(::requireEvidence)
        listOf("commit ABC1234", "commit abc", "checked:x", "checked: x ", "test PlanFilesTest", "commit abc1234\n", "commit abc1234 ").forEach {
            val e = assertThrows<IllegalArgumentException>(it) { requireEvidence(it) }
            assertTrue("not done: <text>" in e.message!!, e.message)
        }
    }

    @Test
    fun `settling a plan writes settled only when true, round-trips through structure and plan files, and identifies sessions in it`() {
        val base = SessionFolders().createFolder(null, "p", "Plan", plan = Plan())
            .addMilestone("p", "M").addTask("M1", "T").assign("mgr", "p")
        assertFalse("settled" in base.toJson())
        assertFalse("settled" in PlanFilesStore.serializePlan(base.find("p")!!.plan!!))

        val settled = base.setPlanSettled("p", true)
        assertTrue(settled.find("p")!!.plan!!.settled)
        assertTrue("\"settled\": true" in settled.toJson())
        assertEquals(settled, SessionFolders.parse(settled.toJson()))
        val planJson = PlanFilesStore.serializePlan(settled.find("p")!!.plan!!)
        assertEquals(settled.find("p")!!.plan!!, PlanFilesStore.parsePlan(planJson))

        val taskSession = session("s1", "/app", planTask = "T2")
        val managerSession = session("mgr", "/app")
        val otherSession = session("other", "/app")
        assertTrue(settled.inSettledPlan(taskSession))
        assertTrue(settled.inSettledPlan(managerSession))
        assertFalse(settled.inSettledPlan(otherSession))
        assertFalse(base.inSettledPlan(taskSession))

        val unsettled = settled.setPlanSettled("p", false)
        assertFalse(unsettled.find("p")!!.plan!!.settled)
        assertFalse("settled" in unsettled.toJson())
    }
}
