package dev.myair.planview

import dev.myair.claude.Brief
import dev.myair.claude.ClaudeSession
import dev.myair.editor.SessionState
import dev.myair.folders.Blocker
import dev.myair.folders.Decision
import dev.myair.folders.DecisionStatus
import dev.myair.folders.EvalKind
import dev.myair.folders.Milestone
import dev.myair.folders.Plan
import dev.myair.folders.PlanChanges
import dev.myair.folders.PlanQuestion
import dev.myair.folders.PlanStatus
import dev.myair.folders.PlanTask
import dev.myair.folders.Requirement
import dev.myair.folders.RequirementStatus
import dev.myair.folders.Review
import dev.myair.folders.ReviewStatus
import dev.myair.folders.SessionFolders
import dev.myair.projects.ProjectView
import dev.myair.store.ClaudeProject
import dev.myair.store.ProjectMemory
import dev.myair.store.ThreadStartMode
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class PlanViewTest {
    /** Plan folder f: M1 holds T2 and T3, M4 holds T5. */
    private val structure = SessionFolders()
        .createFolder(null, "f", "Plan", plan = Plan()).createFolder(null, "g", "Plain")
        .addMilestone("f", "First").addTask("M1", "A").addTask("M1", "B")
        .addMilestone("f", "Second").addTask("M4", "C")

    private fun session(id: String, task: String?) =
        ClaudeSession(id, Path.of("/app"), id, Instant.EPOCH, emptyList(), emptyList(), brief = Brief("g", emptyList(), planTask = task))

    @Test
    fun `a deleted folder or a folder without a plan has no view`() {
        assertNull(planViewOf(structure, "nope", emptyList(), null))
        assertNull(planViewOf(structure, "g", emptyList(), null))
    }

    @Test
    fun `milestones and tasks come in plan order with their progress`() {
        val done = PlanChanges.apply(structure, "f", """[{"op":"update","id":"T2","status":"done"}]""", java.time.LocalDate.of(2026, 11, 18))
        val view = planViewOf(done, "f", emptyList(), null)!!
        assertEquals(listOf("First", "Second"), view.milestones.map { it.milestone.title })
        assertEquals(listOf("A", "B"), view.milestones[0].tasks.map { it.task.title })
        assertEquals(listOf("1/2", "0/1"), view.milestones.map { it.progress })
    }

    @Test
    fun `a task lists the sessions whose brief names it, in the order given`() {
        val s1 = session("s1", "T2")
        val s2 = session("s2", "T2")
        val view = planViewOf(structure, "f", listOf(s2, session("s3", null), s1), null)!!
        assertEquals(listOf(s2, s1), view.milestones[0].tasks[0].sessions)
        assertEquals(emptyList(), view.milestones[0].tasks[1].sessions)
    }

    @Test
    fun `the manager is not listed under a task`() {
        val view = planViewOf(structure, "f", listOf(session("m", "T2")), "m")!!
        assertEquals(emptyList(), view.milestones[0].tasks[0].sessions)
    }

    @Test
    fun `milestones not done and tasks in progress or waiting start open, and a toggle flips one`() {
        val done = Milestone("M1", "a", done = true)
        val pending = PlanTask("T2", "b")
        val working = PlanTask("T3", "c", status = PlanStatus.IN_PROGRESS)
        val folding = Folding()
        assertEquals(listOf(false, true, false, true), listOf(folding.open(done), folding.open(done.copy(done = false)), folding.open(pending), folding.open(working)))
        val flipped = folding.toggle("M1").toggle("T2").toggle("T3")
        assertEquals(listOf(true, true, false), listOf(flipped.open(done), flipped.open(pending), flipped.open(working)))
        assertEquals(folding, flipped.toggle("M1").toggle("T2").toggle("T3"))
    }

    @Test
    fun `fold all opens or folds every milestone and task, whatever their defaults`() {
        val milestones = listOf(
            Milestone("M1", "a", done = true, tasks = listOf(PlanTask("T2", "b"), PlanTask("T3", "c", status = PlanStatus.WAITING))),
            Milestone("M4", "d", tasks = listOf(PlanTask("T5", "e", status = PlanStatus.DONE))),
        )
        val all = { f: Folding -> milestones.map(f::open) + milestones.flatMap { it.tasks }.map(f::open) }
        val plan = Plan(milestones = milestones)
        assertEquals(List(5) { true }, all(Folding.all(true, plan)))
        assertEquals(List(5) { false }, all(Folding.all(false, plan)))
    }

    @Test
    fun `the view carries the folder's plan`() {
        assertSame(structure.find("f")!!.plan, planViewOf(structure, "f", emptyList(), null)!!.plan)
    }

    @Test
    fun `requirements open until all are proven, review open while a blocker is unresolved, other sections folded when they hold anything`() {
        val today = LocalDate.of(2026, 11, 18)
        val filled = structure.setConstraints("f", "No new deps").addDecision("f", "Use Gson", today).addQuestion("f", "SQLite?", today).addBlocker("f", "Race", today)
        val plan = filled.find("f")!!.plan!!
        val folding = Folding()
        assertEquals(true, folding.open(Section.REQUIREMENTS, plan))
        assertEquals(true, folding.open(Section.QUESTIONS, plan))
        assertEquals(true, folding.open(Section.REVIEW, plan))
        assertEquals(false, folding.open(Section.CONSTRAINTS, plan))
        assertEquals(false, folding.open(Section.DECISIONS, plan))
        assertEquals(false, folding.open(Section.IDEAL, plan.copy(description = "Ideal")))
        assertEquals(true, folding.open(Section.IDEAL, plan))
        val resolved = filled.editBlocker("f", "B1") { it.copy(resolved = true) }.editQuestion("f", "Q1") { it.copy(resolved = true) }.find("f")!!.plan!!
        assertEquals(false, folding.open(Section.REVIEW, resolved))
        assertEquals(false, folding.open(Section.QUESTIONS, resolved))
        assertEquals(true, folding.toggle("constraints").open(Section.CONSTRAINTS, plan))
        val empty = structure.find("f")!!.plan!!
        assertEquals(listOf(true, false, true, true, false), listOf(Section.CONSTRAINTS, Section.QUESTIONS, Section.DECISIONS, Section.REQUIREMENTS, Section.REVIEW).map { folding.open(it, empty) })
    }

    @Test
    fun `requirements fold once all are proven, and only one noted as not done shows its evidence`() {
        val proven = Requirement("R1", "r", EvalKind.CODE, evidence = listOf("commit abcdef1"))
        val unproven = proven.copy(id = "R2", evidence = emptyList())
        val notDone = proven.copy(id = "R3", evidence = listOf("not done: later"))
        val open = { requirements: List<Requirement> -> Folding().open(Section.REQUIREMENTS, Plan(requirements = requirements, next = mapOf("R" to 9))) }
        assertEquals(listOf(false, true, true), listOf(open(listOf(proven)), open(listOf(proven, unproven)), open(listOf(proven, notDone))))
        assertEquals(listOf(false, false, true), listOf(proven, unproven, notDone).map { Folding().open(it) })
        assertEquals(true, Folding().toggle("R1").open(proven))
        val plan = Plan(requirements = listOf(proven, unproven, notDone), next = mapOf("R" to 9))
        assertEquals(List(3) { true }, plan.requirements.map { Folding.all(true, plan).open(it) })
        assertEquals(List(3) { false }, plan.requirements.map { Folding.all(false, plan).open(it) })
        assertEquals(listOf("R2", "R3", "R1"), unprovenFirst(plan.requirements).map { it.id })
    }

    @Test
    fun `waiting tasks and unresolved blockers wait for the user, the review only once every task is closed`() {
        val done = PlanTask("T1", "a", PlanStatus.DONE)
        val waiting = PlanTask("T2", "b", PlanStatus.WAITING, next = "pick a name")
        fun plan(vararg tasks: PlanTask, review: Review? = null) = Plan(milestones = listOf(Milestone("M9", "m", tasks = tasks.toList())), review = review, next = mapOf("B" to 9))
        assertEquals(listOf(Attention("T2 b: pick a name", "T2")), attentionOf(plan(done, waiting)))
        assertEquals(listOf(Section.REVIEW.id), attentionOf(plan(done, waiting.copy(status = PlanStatus.CANCELED))).map { it.target })
        assertEquals(emptyList(), attentionOf(plan()))
        assertEquals(emptyList(), attentionOf(plan(done, review = Review(ReviewStatus.IN_PROGRESS, null, "2026-11-18"))))
        val blocked = Review(ReviewStatus.DONE, null, "2026-11-18", listOf(Blocker("B1", "race"), Blocker("B2", "gone", resolved = true)))
        assertEquals(listOf("B1 race"), attentionOf(plan(done, review = blocked)).map { it.text })
        assertEquals(emptyList(), attentionOf(plan(done, waiting, review = blocked).copy(settled = true)))
    }

    @Test
    fun `the header says who works or needs input, and nothing while all rest`() {
        assertNull(activityLine(SessionState.IDLE, listOf(SessionState.UNREAD, SessionState.OFFLINE)))
        assertEquals("Manager working", activityLine(SessionState.WORKING, emptyList()))
        assertEquals(
            "Manager needs input · 1 task session needs input · 2 task sessions working",
            activityLine(SessionState.NEEDS_INPUT, listOf(SessionState.WORKING, SessionState.NEEDS_INPUT, SessionState.WORKING)),
        )
    }

    @Test
    fun `fold all opens or folds every section too`() {
        val today = LocalDate.of(2026, 11, 18)
        val plan = structure.setConstraints("f", "c").addBlocker("f", "b", today).find("f")!!.plan!!.copy(description = "d")
        assertEquals(List(Section.entries.size) { true }, Section.entries.map { Folding.all(true, plan).open(it, plan) })
        assertEquals(List(Section.entries.size) { false }, Section.entries.map { Folding.all(false, plan).open(it, plan) })
    }

    @Test
    fun `the tasks come before the sections, but for open questions and a Claude project's threads`() {
        val rest = listOf(Section.REQUIREMENTS, Section.REVIEW, Section.IDEAL, Section.CONSTRAINTS)
        val plain = planViewOf(structure, "f", emptyList(), null)!!
        assertEquals(emptyList(), plain.sectionsAbove)
        assertEquals(rest + Section.QUESTIONS + Section.DECISIONS, plain.sectionsBelow)
        val asked = structure.addQuestion("f", "SQLite?", LocalDate.of(2026, 11, 18))
        val readable = Result.success(ProjectView(ClaudeProject(), emptyList(), emptyList(), ProjectMemory(emptyList())))
        for (project in listOf(readable, Result.failure(IllegalStateException("bad file")))) {
            val view = planViewOf(asked, "f", emptyList(), null, project)!!
            assertEquals(listOf(Section.THREADS, Section.QUESTIONS), view.sectionsAbove)
            assertEquals(rest + Section.DECISIONS + Section.MEMORY, view.sectionsBelow)
        }
        val answered = asked.editQuestion("f", "Q1") { it.copy(resolved = true) }
        assertEquals(emptyList(), planViewOf(answered, "f", emptyList(), null)!!.sectionsAbove)
    }

    @Test
    fun `idle and resolved threads are folded, the others open`() {
        val open = { folding: Folding -> ThreadsPart.entries.filter { folding.open(it) } }
        val shown = listOf(ThreadsPart.NEEDS_YOU, ThreadsPart.READY, ThreadsPart.WORKING, ThreadsPart.SUGGESTED)
        assertEquals(shown, open(Folding()))
        assertEquals(shown + ThreadsPart.IDLE, open(Folding().toggle(ThreadsPart.IDLE.id)))
        val plan = structure.find("f")!!.plan!!
        assertEquals(ThreadsPart.entries.toList(), open(Folding.all(true, plan)))
        assertEquals(emptyList(), open(Folding.all(false, plan)))
    }

    @Test
    fun `a new Claude project is a plan with its goal, naming its directory only when it would start elsewhere`() {
        val asked = NewClaudeProject("Moon", "Land", Path.of("E:/moon"), ThreadStartMode.AUTO)
        val alone = withClaudeProject(structure, null, "p", asked).find("p")!!
        assertEquals("Land", alone.plan!!.description)
        assertEquals(Path.of("E:/moon").toString(), alone.workdir)
        val bound = structure.bind("g", Path.of("E:/moon").toString())
        assertNull(withClaudeProject(bound, "g", "p", asked).find("p")!!.workdir)
        assertEquals(Path.of("E:/moon").toString(), withClaudeProject(structure.bind("g", Path.of("E:/sun").toString()), "g", "p", asked).find("p")!!.workdir)
    }

    @Test
    fun `a new folder goes under an existing parent, under a free name`() {
        val folders = structure.createFolder("g", "inner", "Inner")
        val parent = folders.find("g")!!.name
        assertEquals("g" to "Moon", newFolderPlace(folders, "$parent/Moon"))
        assertEquals(null to "Moon", newFolderPlace(folders, "Moon"))
        fun refused(path: String) = assertFailsWith<IllegalArgumentException> { newFolderPlace(folders, path) }.message
        assertEquals("no folder at 'nowhere'", refused("nowhere/Moon"))
        assertEquals("A folder named \"Inner\" already exists here: '$parent/Inner'", refused("$parent/Inner"))
        assertEquals("Name cannot be empty: '$parent/'", refused("$parent/"))
    }

    @Test
    fun `summaries count proven requirements and name the review`() {
        val proven = Requirement("R1", "r", EvalKind.CODE, evidence = listOf("commit abcdef1"))
        val requirements = List(4) { proven.copy(id = "R${it + 1}") } +
            proven.copy(id = "R5", evidence = emptyList()) + proven.copy(id = "R6", evidence = listOf("not done: later"))
        assertEquals("R 4/6", requirementsSummary(requirements))
        assertNull(requirementsSummary(emptyList()))
        assertEquals("not done", reviewSummary(null))
        assertEquals("not done", reviewSummary(Review(ReviewStatus.NOT_DONE, null, "2026-11-18")))
        assertEquals("in progress", reviewSummary(Review(ReviewStatus.IN_PROGRESS, null, "2026-11-18")))
        val blockers = listOf(Blocker("B1", "a"), Blocker("B2", "b"), Blocker("B3", "c", resolved = true))
        assertEquals("2 blockers", reviewSummary(Review(ReviewStatus.DONE, "abcdef1", "2026-11-18", blockers)))
        assertEquals("done", reviewSummary(Review(ReviewStatus.DONE, "abcdef1", "2026-11-18", blockers.map { it.copy(resolved = true) })))
    }

    @Test
    fun `status counts leave canceled tasks out and open work names what is not pending or done`() {
        val tasks = listOf(PlanStatus.DONE, PlanStatus.DONE, PlanStatus.IN_PROGRESS, PlanStatus.WAITING, PlanStatus.CANCELED, PlanStatus.PENDING)
            .mapIndexed { i, status -> PlanTask("T$i", "t", status) }
        val counts = statusCounts(tasks)
        assertEquals(mapOf(PlanStatus.DONE to 2, PlanStatus.IN_PROGRESS to 1, PlanStatus.WAITING to 1, PlanStatus.PENDING to 1), counts)
        assertEquals("1 in progress · 1 waiting for you", openWork(counts))
        assertEquals("3 blocked", openWork(mapOf(PlanStatus.BLOCKED to 3, PlanStatus.DONE to 1)))
        assertEquals("", openWork(statusCounts(emptyList())))
    }

    @Test
    fun `decisions come newest first, by date and then by number`() {
        val decisions = listOf(
            Decision("D2", "2026-11-17", "b"), Decision("D9", "2026-11-18", "c"), Decision("D10", "2026-11-18", "d"), Decision("D1", "2026-11-19", "a"),
        )
        assertEquals(listOf("D1", "D10", "D9", "D2"), newestFirst(decisions).map { it.id })
    }

    @Test
    fun `a requirement's glyph tells unproven, not done and proven apart, a blocker's and question's resolved or not`() {
        assertEquals(listOf("○", "✗", "✓"), listOf(RequirementStatus.UNPROVEN, RequirementStatus.NOT_DONE, RequirementStatus.PROVEN).map { it.glyph })
        assertEquals(listOf("✗", "✓"), listOf(Blocker("B1", "a"), Blocker("B2", "b", resolved = true)).map { it.glyph })
        assertEquals(listOf("?", "✓"), listOf(PlanQuestion("Q1", "2026-11-18", "a"), PlanQuestion("Q2", "2026-11-18", "b", resolved = true)).map { it.glyph })
    }

    @Test
    fun `questions come open first then newest first, and the summary counts active decisions`() {
        val questions = listOf(
            PlanQuestion("Q1", "2026-11-19", "done", resolved = true),
            PlanQuestion("Q2", "2026-11-17", "older"),
            PlanQuestion("Q3", "2026-11-18", "newer"),
        )
        assertEquals(listOf("Q3", "Q2", "Q1"), openFirst(questions).map { it.id })
        assertNull(decisionsSummary(emptyList()))
        assertEquals("2", decisionsSummary(listOf(Decision("D1", "2026-11-18", "a"), Decision("D2", "2026-11-18", "b"))))
        assertEquals("1/2 active", decisionsSummary(listOf(Decision("D1", "2026-11-18", "a"), Decision("D2", "2026-11-18", "b", status = DecisionStatus.REVOKED))))
    }

    @Test
    fun `filterMilestones narrows by status mode, readiness and text query across title, next and refs`() {
        val edited = PlanChanges.apply(
            structure, "f",
            """[{"op":"update","id":"T2","status":"done"},
                {"op":"update","id":"T3","status":"waiting","next":"review PR #128","refs":["ABC-1004","PR #128"]},
                {"op":"update","id":"T5","status":"pending","dependsOn":["T3"]}]""",
            LocalDate.of(2026, 12, 1),
        )
        val view = planViewOf(edited, "f", emptyList(), null)!!
        assertEquals(listOf("T3", "T5"), filterMilestones(view.milestones, view.plan, PlanFilter(FilterMode.OPEN)).flatMap { m -> m.tasks.map { it.task.id } })
        assertEquals(listOf("T3"), filterMilestones(view.milestones, view.plan, PlanFilter(FilterMode.WAITING)).flatMap { m -> m.tasks.map { it.task.id } })
        // T5 depends on T3 (waiting), so only T3 is READY
        assertEquals(listOf("T3"), filterMilestones(view.milestones, view.plan, PlanFilter(FilterMode.READY)).flatMap { m -> m.tasks.map { it.task.id } })
        // Query matches ref and hides empty milestone M4
        val byRef = filterMilestones(view.milestones, view.plan, PlanFilter(FilterMode.ALL, "abc-1004"))
        assertEquals(listOf("M1"), byRef.map { it.milestone.id })
        assertEquals(listOf("T3"), byRef.single().tasks.map { it.task.id })
        // Currently edited task is kept even when it doesn't match the filter
        assertEquals(listOf("T2", "T3"), filterMilestones(view.milestones, view.plan, PlanFilter(FilterMode.WAITING), openEditItemId = "T2").flatMap { m -> m.tasks.map { it.task.id } })
    }

    @Test
    fun `groupConsecutiveByDate splits consecutive runs without reordering`() {
        val decisions = newestFirst(listOf(
            Decision("D1", "2026-12-01", "a"),
            Decision("D2", "2026-12-02", "b"),
            Decision("D3", "2026-12-02", "c"),
        ))
        assertEquals(
            listOf("2026-12-02" to listOf("D3", "D2"), "2026-12-01" to listOf("D1")),
            groupConsecutiveByDate(decisions) { it.date }.map { (date, list) -> date to list.map { it.id } },
        )
        // Open-first questions keep open items before resolved even if dates repeat across states
        val questions = openFirst(listOf(
            PlanQuestion("Q1", "2026-12-02", "done", resolved = true),
            PlanQuestion("Q2", "2026-12-01", "open"),
        ))
        assertEquals(
            listOf("2026-12-01" to listOf("Q2"), "2026-12-02" to listOf("Q1")),
            groupConsecutiveByDate(questions) { it.date }.map { (date, list) -> date to list.map { it.id } },
        )
        assertEquals(emptyList(), groupConsecutiveByDate(emptyList<Decision>()) { it.date })
    }

    @Test
    fun `stripLeadingDate drops only a matching leading parenthesized date`() {
        assertEquals("Analiza T445", stripLeadingDate("(2026-12-02) Analiza T445", "2026-12-02"))
        assertEquals("Analiza T445", stripLeadingDate("(2026-12-02)   Analiza T445", "2026-12-02"))
        assertEquals("(2026-12-01) Analiza T445", stripLeadingDate("(2026-12-01) Analiza T445", "2026-12-02"))
        assertEquals("ABC-2168: text", stripLeadingDate("ABC-2168: text", "2026-12-02"))
        assertEquals("(2026-12-02)", stripLeadingDate("(2026-12-02)", "2026-12-02"))
    }

    @Test
    fun `question drafts combine option and custom text and format a single batch message for open questions`() {
        assertNull(QuestionDraft().answer())
        assertNull(QuestionDraft(customText = "   ").answer())
        assertEquals("Yes", QuestionDraft(selectedOption = "Yes").answer())
        assertEquals("Only EU", QuestionDraft(customText = "  Only EU  ").answer())
        assertEquals("Yes — only EU", QuestionDraft(selectedOption = "Yes", customText = "only EU").answer())

        val questions = listOf(
            PlanQuestion("Q1", "2026-12-01", "Closed?", resolved = true, options = listOf("A", "B")),
            PlanQuestion("Q2", "2026-12-02", "Older open?", options = listOf("Yes", "No")),
            PlanQuestion("Q3", "2026-12-02", "Newer open?"),
            PlanQuestion("Q4", "2026-12-02", "Unanswered?"),
        )
        assertNull(formatQuestionAnswers(questions, emptyMap()))
        // Draft on resolved Q1 is ignored; Q3 comes before Q2 per openFirst
        val drafts = mapOf(
            "Q1" to QuestionDraft(selectedOption = "A"),
            "Q2" to QuestionDraft(selectedOption = "Yes", customText = "read-only"),
            "Q3" to QuestionDraft(customText = "Keep current format"),
        )
        assertEquals(listOf("Q3" to "Keep current format", "Q2" to "Yes — read-only"), answeredQuestions(questions, drafts).map { it.first.id to it.second })
        val message = formatQuestionAnswers(questions, drafts)!!
        assertEquals(
            "Answers to plan questions (mark each answered question resolved with my_air_plan_apply, and record any binding choice with add_decision):\n\n" +
                "- Q3: Keep current format\n" +
                "- Q2: Yes — read-only",
            message,
        )
    }
}
