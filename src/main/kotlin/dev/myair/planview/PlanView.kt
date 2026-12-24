package dev.myair.planview

import dev.myair.editor.SessionState
import dev.myair.claude.ClaudeSession
import dev.myair.folders.Blocker
import dev.myair.folders.Decision
import dev.myair.folders.DecisionStatus
import dev.myair.folders.Folder
import dev.myair.folders.Milestone
import dev.myair.folders.Plan
import dev.myair.folders.PlanQuestion
import dev.myair.folders.PlanStatus
import dev.myair.folders.PlanTask
import dev.myair.folders.Requirement
import dev.myair.folders.RequirementStatus
import dev.myair.folders.Review
import dev.myair.folders.ReviewStatus
import dev.myair.folders.SessionFolders
import dev.myair.folders.progress
import dev.myair.projects.ProjectView
import dev.myair.projects.ThreadGroup

data class TaskView(val task: PlanTask, val sessions: List<ClaudeSession>)

data class MilestoneView(val milestone: Milestone, val progress: String, val tasks: List<TaskView>)

/**
 * [plan] is the folder's, read by the sections between the header and the milestones. [project] is the Claude project it is,
 * a failure when that cannot be read, null when it is none.
 */
data class PlanView(val folder: Folder, val plan: Plan, val milestones: List<MilestoneView>, val project: Result<ProjectView>? = null) {
    /** The cards above the tasks: what goes on or waits for the user now. Questions leave them once every one is resolved. */
    val sectionsAbove get() = sections.filter { it == Section.THREADS || it == Section.QUESTIONS && plan.questions.any { q -> !q.resolved } }

    /** The cards below the tasks: what shows the work is right, then what is read now and then. */
    val sectionsBelow get() = sections - sectionsAbove.toSet()

    /** The cards this plan has: those [Section.ofProject] only for a Claude project. */
    private val sections get() = Section.entries.filter { project != null || !it.ofProject }
}

/** The cards around the plan's tasks, in order; [id] is the one [Folding.toggle] takes, [ofProject]: only a Claude project has it. */
enum class Section(val id: String, val ofProject: Boolean = false) {
    THREADS("threads", ofProject = true), REQUIREMENTS("requirements"), REVIEW("review"),
    IDEAL("ideal"), CONSTRAINTS("constraints"), QUESTIONS("questions"), DECISIONS("decisions"), MEMORY("memory", ofProject = true),
}

/** Something of a plan that waits for the user: [text], and the task or section [target] that shows it. */
data class Attention(val text: String, val target: String)

/**
 * What of [plan] waits for the user: tasks, unresolved blockers, and the code review once every task is closed. Open questions
 * are left out, as their card, where they are answered, stands right below. Nothing of a settled plan waits.
 */
fun attentionOf(plan: Plan): List<Attention> {
    if (plan.settled) return emptyList()
    val tasks = plan.tasks()
    val waiting = tasks.filter { it.status == PlanStatus.WAITING }.map { t -> Attention(listOfNotNull("${t.id} ${t.title}", t.next).joinToString(": "), t.id) }
    val blockers = plan.review?.blockers.orEmpty().filter { !it.resolved }.map { Attention("${it.id} ${it.text}", Section.REVIEW.id) }
    val unreviewed = tasks.any { it.status == PlanStatus.DONE } && tasks.all { it.status.closed } &&
        (plan.review?.status ?: ReviewStatus.NOT_DONE) == ReviewStatus.NOT_DONE
    return waiting + blockers + listOfNotNull(Attention("All tasks are done, the code review is not", Section.REVIEW.id).takeIf { unreviewed })
}

/** What the sessions of a plan do now, "Manager working · 2 task sessions working"; null while none works or needs input. */
fun activityLine(manager: SessionState, others: List<SessionState>): String? {
    fun sessions(count: Int, does: String) = if (count == 0) null else "$count task session${if (count == 1) "" else "s"} $does"
    return listOfNotNull(
        when (manager) {
            SessionState.WORKING -> "Manager working"
            SessionState.NEEDS_INPUT -> "Manager needs input"
            SessionState.OFFLINE, SessionState.IDLE, SessionState.UNREAD -> null
        },
        sessions(others.count { it == SessionState.NEEDS_INPUT }, if (others.count { it == SessionState.NEEDS_INPUT } == 1) "needs input" else "need input"),
        sessions(others.count { it == SessionState.WORKING }, "working"),
    ).joinToString(" · ").ifEmpty { null }
}

/** The parts of the Threads card, in order; [group] is null for the tasks that could get a thread. */
enum class ThreadsPart(val label: String, val group: ThreadGroup?) {
    NEEDS_YOU(ThreadGroup.NEEDS_YOU), READY(ThreadGroup.READY), WORKING(ThreadGroup.WORKING), SUGGESTED("Suggested", null), IDLE(ThreadGroup.IDLE), RESOLVED(ThreadGroup.RESOLVED);

    constructor(group: ThreadGroup) : this(group.label, group)

    /** The id [Folding.toggle] takes. */
    val id = "threads-${name.lowercase()}"
}

/**
 * Which sections, milestones and tasks the plan view shows open: by default Threads (its Idle and Resolved groups folded),
 * Requirements while one is not proven, Questions while it has an open question, Code review while it has an unresolved blocker, Memory never, the
 * other sections while empty, every milestone not done, the tasks in progress or waiting for the user, and the requirements
 * noted as not done; [toggled] holds the ids the user flipped from that.
 */
data class Folding(val toggled: Set<String> = emptySet()) {
    fun open(milestone: Milestone) = byDefault(milestone) != (milestone.id in toggled)

    fun open(task: PlanTask) = byDefault(task) != (task.id in toggled)

    fun open(requirement: Requirement) = byDefault(requirement) != (requirement.id in toggled)

    fun open(section: Section, plan: Plan) = byDefault(section, plan) != (section.id in toggled)

    fun open(part: ThreadsPart) = byDefault(part) != (part.id in toggled)

    fun toggle(id: String) = Folding(if (id in toggled) toggled - id else toggled + id)

    companion object {
        /** Every section, milestone, task and requirement of [plan] [open], or every one folded. */
        fun all(open: Boolean, plan: Plan) = Folding(
            Section.entries.filter { byDefault(it, plan) != open }.map { it.id }.toSet() +
                ThreadsPart.entries.filter { byDefault(it) != open }.map { it.id } +
                plan.milestones.filter { byDefault(it) != open }.map { it.id } +
                plan.tasks().filter { byDefault(it) != open }.map { it.id } +
                plan.requirements.filter { byDefault(it) != open }.map { it.id },
        )

        private fun byDefault(section: Section, plan: Plan) = when (section) {
            Section.THREADS -> true
            Section.MEMORY -> false
            Section.IDEAL -> plan.description == null
            Section.CONSTRAINTS -> plan.constraints == null
            Section.QUESTIONS -> plan.questions.any { !it.resolved }
            Section.DECISIONS -> plan.decisions.isEmpty()
            Section.REQUIREMENTS -> plan.requirements.isEmpty() || plan.requirements.any { it.status != RequirementStatus.PROVEN }
            Section.REVIEW -> plan.review?.blockers.orEmpty().any { !it.resolved }
        }

        private fun byDefault(part: ThreadsPart) = part != ThreadsPart.IDLE && part != ThreadsPart.RESOLVED

        /** Its "not done" notes say what is left; other evidence is read when in doubt. */
        private fun byDefault(requirement: Requirement) = requirement.status == RequirementStatus.NOT_DONE

        private fun byDefault(milestone: Milestone) = !milestone.done

        private fun byDefault(task: PlanTask) = task.status == PlanStatus.IN_PROGRESS || task.status == PlanStatus.WAITING
    }
}

/** How many of [tasks] have each status, the canceled left out: the segments of a progress bar. */
fun statusCounts(tasks: List<PlanTask>): Map<PlanStatus, Int> = tasks.filter { it.status != PlanStatus.CANCELED }.groupingBy { it.status }.eachCount()

/** The tasks of [counts] someone works on or waits for, in words: "2 in progress · 1 waiting for you"; empty without any. */
fun openWork(counts: Map<PlanStatus, Int>): String =
    listOf(PlanStatus.IN_PROGRESS to "in progress", PlanStatus.WAITING to "waiting for you", PlanStatus.BLOCKED to "blocked")
        .mapNotNull { (status, text) -> counts[status]?.let { "$it $text" } }.joinToString(" · ")

/** "R 4/6": proven requirements over all of them; null without any. */
fun requirementsSummary(requirements: List<Requirement>): String? =
    if (requirements.isEmpty()) null else "R ${requirements.count { it.status == RequirementStatus.PROVEN }}/${requirements.size}"

/** The review on its card: its unresolved blockers whenever any is, else its status. */
fun reviewSummary(review: Review?): String {
    val blockers = review?.blockers.orEmpty().count { !it.resolved }
    return when {
        blockers > 0 -> "$blockers blocker${if (blockers == 1) "" else "s"}"
        review == null || review.status == ReviewStatus.NOT_DONE -> "not done"
        review.status == ReviewStatus.IN_PROGRESS -> "in progress"
        else -> "done"
    }
}

/** Active decisions count: "3" when all are active, "2/3 active" when some are revoked; null without any. */
fun decisionsSummary(decisions: List<Decision>): String? {
    if (decisions.isEmpty()) return null
    val active = decisions.count { it.status == DecisionStatus.ACTIVE }
    return if (active == decisions.size) "${decisions.size}" else "$active/${decisions.size} active"
}

/** [decisions] newest first: by date, then by number, so `D10` comes before `D9`. */
fun newestFirst(decisions: List<Decision>): List<Decision> =
    decisions.sortedWith(compareByDescending<Decision> { it.date }.thenByDescending { it.id.drop(1).toInt() })

/** [requirements] with those still to be proven first, each group in the plan's order. */
fun unprovenFirst(requirements: List<Requirement>): List<Requirement> = requirements.sortedBy { it.status == RequirementStatus.PROVEN }

/** [questions] open first, then newest first by date and number. */
fun openFirst(questions: List<PlanQuestion>): List<PlanQuestion> =
    questions.sortedWith(compareBy<PlanQuestion> { it.resolved }.thenByDescending { it.date }.thenByDescending { it.id.drop(1).toInt() })

/** Splits [items] into consecutive runs sharing the same [dateOf] value, preserving input order. */
fun <T> groupConsecutiveByDate(items: List<T>, dateOf: (T) -> String): List<Pair<String, List<T>>> {
    val groups = mutableListOf<Pair<String, MutableList<T>>>()
    for (item in items) {
        val date = dateOf(item)
        if (groups.lastOrNull()?.first == date) groups.last().second.add(item)
        else groups.add(date to mutableListOf(item))
    }
    return groups
}

/** Drops a leading `(<date>)` prefix from [text] when it repeats [date], leaving [text] untouched if nothing else remains. */
fun stripLeadingDate(text: String, date: String): String {
    val prefix = "($date)"
    if (!text.startsWith(prefix)) return text
    return text.removePrefix(prefix).trimStart().ifEmpty { text }
}

/** User's in-progress answer to an open plan question: a selected suggested option, custom text, or both. */
data class QuestionDraft(val selectedOption: String? = null, val customText: String = "") {
    /** Combined answer text, or null when neither an option nor custom text is set. */
    fun answer(): String? {
        val custom = customText.trim()
        return when {
            selectedOption != null && custom.isNotEmpty() -> "$selectedOption — $custom"
            selectedOption != null -> selectedOption
            custom.isNotEmpty() -> custom
            else -> null
        }
    }
}

/** Open questions in [openFirst] order that have a non-empty answer in [drafts], paired with their formatted answer. */
fun answeredQuestions(questions: List<PlanQuestion>, drafts: Map<String, QuestionDraft>): List<Pair<PlanQuestion, String>> =
    openFirst(questions).filter { !it.resolved }.mapNotNull { q -> drafts[q.id]?.answer()?.let { q to it } }

/** Batch message sent to the plan manager for all open questions answered in [drafts], or null when none are answered. */
fun formatQuestionAnswers(questions: List<PlanQuestion>, drafts: Map<String, QuestionDraft>): String? {
    val answered = answeredQuestions(questions, drafts)
    if (answered.isEmpty()) return null
    return buildString {
        append("Answers to plan questions (mark each answered question resolved with my_air_plan_apply, and record any binding choice with add_decision):\n\n")
        answered.forEach { (q, answer) -> append("- ${q.id}: $answer\n") }
    }.trimEnd()
}

/** The mark before a requirement: `○` unproven, `✗` not done, `✓` proven. */
val RequirementStatus.glyph
    get() = when (this) {
        RequirementStatus.UNPROVEN -> "○"
        RequirementStatus.NOT_DONE -> "✗"
        RequirementStatus.PROVEN -> "✓"
    }

/** The mark before a blocker: `✓` resolved, else `✗`. */
val Blocker.glyph get() = if (resolved) RequirementStatus.PROVEN.glyph else RequirementStatus.NOT_DONE.glyph

/** The mark before a question: `✓` resolved, else `?`. */
val PlanQuestion.glyph get() = if (resolved) RequirementStatus.PROVEN.glyph else "?"

/** Filter mode for the task list in [PlanPanel]. */
enum class FilterMode { ALL, OPEN, WAITING, IN_PROGRESS, READY }

/** What tasks [filterMilestones] keeps in view. */
data class PlanFilter(val mode: FilterMode = FilterMode.ALL, val query: String = "") {
    val narrowing get() = mode in setOf(FilterMode.WAITING, FilterMode.IN_PROGRESS, FilterMode.READY) || query.isNotBlank()
}

/** Filters [milestones] and their tasks by [filter], always keeping the item currently edited ([openEditItemId]). */
fun filterMilestones(
    milestones: List<MilestoneView>, plan: Plan, filter: PlanFilter, openEditItemId: String? = null,
): List<MilestoneView> {
    val words = filter.query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    fun matches(task: PlanTask): Boolean {
        if (task.id == openEditItemId) return true
        val modeOk = when (filter.mode) {
            FilterMode.ALL -> true
            FilterMode.OPEN -> !task.status.closed
            FilterMode.WAITING -> task.status == PlanStatus.WAITING
            FilterMode.IN_PROGRESS -> task.status == PlanStatus.IN_PROGRESS
            FilterMode.READY -> !task.status.closed && plan.openDependenciesOf(task.id).isEmpty()
        }
        if (!modeOk) return false
        if (words.isEmpty()) return true
        return words.all { w ->
            task.id.contains(w, ignoreCase = true) ||
                task.title.contains(w, ignoreCase = true) ||
                task.next?.contains(w, ignoreCase = true) == true ||
                task.description?.contains(w, ignoreCase = true) == true ||
                task.refs.any { it.contains(w, ignoreCase = true) }
        }
    }
    return milestones.mapNotNull { m ->
        val kept = m.tasks.filter { matches(it.task) }
        if (filter.narrowing && kept.isEmpty() && m.milestone.id != openEditItemId) null
        else m.copy(tasks = kept)
    }
}

/** The plan of [folderId] with the sessions under each task, [managerId] left out, and its [project]; null when the folder is gone or has no plan. */
fun planViewOf(structure: SessionFolders, folderId: String, sessions: List<ClaudeSession>, managerId: String?, project: Result<ProjectView>? = null): PlanView? {
    val folder = structure.find(folderId) ?: return null
    val plan = folder.plan ?: return null
    val workers = sessions.filter { it.id != managerId }
    return PlanView(folder, plan, plan.milestones.map { m ->
        MilestoneView(m, progress(m.tasks), m.tasks.map { t -> TaskView(t, workers.filter { it.brief?.planTask == t.id }) })
    }, project)
}
