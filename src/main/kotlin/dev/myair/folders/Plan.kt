package dev.myair.folders

import com.google.gson.annotations.SerializedName
import java.time.LocalDate

/** Where a plan task stands; `structure.json` and the MCP tools spell it in lowercase. */
enum class PlanStatus {
    @SerializedName("pending") PENDING,
    @SerializedName("in_progress") IN_PROGRESS,
    /** For the user to act. */
    @SerializedName("waiting") WAITING,
    /** For someone else. */
    @SerializedName("blocked") BLOCKED,
    @SerializedName("done") DONE,
    @SerializedName("canceled") CANCELED;

    val label = name.lowercase()

    /** Nothing more is done on the task. */
    val closed get() = this == DONE || this == CANCELED

    companion object {
        fun of(label: String) = requireNotNull(entries.firstOrNull { it.label == label }) { "unknown status '$label', expected one of ${entries.map { it.label }}" }
    }
}

/**
 * A task of a plan; its id `T<n>` is unique across `structure.json` and never reused, so a brief names it alone. [title] is
 * its name; [description], like a milestone's and a plan's, is Markdown; [dependsOn] lists ids of tasks in the same plan
 * that precede this one; [refs] holds short external references such as `"PR #128"` or `"ABC-1004"`.
 */
data class PlanTask(
    val id: String,
    val title: String,
    val status: PlanStatus = PlanStatus.PENDING,
    val next: String? = null,
    val description: String? = null,
    val dependsOn: List<String> = emptyList(),
    val refs: List<String> = emptyList(),
)

/** A milestone of a plan, `M<n>` like a task's id; [done] is set by hand, not derived from its tasks. */
data class Milestone(val id: String, val title: String, val done: Boolean = false, val tasks: List<PlanTask> = emptyList(), val description: String? = null)

/** How a requirement is proven. */
enum class EvalKind {
    @SerializedName("assert") ASSERT,
    @SerializedName("code") CODE,
    @SerializedName("questions") QUESTIONS,
    @SerializedName("judge") JUDGE;

    val label = name.lowercase()

    companion object {
        fun of(label: String) = requireNotNull(entries.firstOrNull { it.label == label }) { "unknown eval kind '$label', expected one of ${entries.map { it.label }}" }
    }
}

enum class ReviewStatus {
    @SerializedName("not_done") NOT_DONE,
    @SerializedName("in_progress") IN_PROGRESS,
    @SerializedName("done") DONE;

    val label = name.lowercase()

    companion object {
        fun of(label: String) = requireNotNull(entries.firstOrNull { it.label == label }) { "unknown review status '$label', expected one of ${entries.map { it.label }}" }
    }
}

enum class RequirementStatus { UNPROVEN, NOT_DONE, PROVEN }

private val EVIDENCE = Regex("""(test \S+ › .+|commit [0-9a-f]{7,40}|checked: .+|not done: .+|trace \S+#\d+(?: ".+")?)""")
private val TRACE_EVIDENCE = Regex("""trace (\S+)#(\d+)(?: "(.+)")?""")

/** A parsed `trace <session>#<event> ["<quote>"]` evidence item on a plan requirement. */
data class TraceEvidence(val session: String, val event: Int, val quote: String?)

/** Parses a `trace <session>#<event> ["<quote>"]` evidence string, or returns null for other evidence kinds. */
fun parseTraceEvidence(item: String): TraceEvidence? {
    val m = TRACE_EVIDENCE.matchEntire(item.trim()) ?: return null
    val event = m.groupValues[2].toIntOrNull() ?: return null
    val quote = m.groupValues[3].takeIf { it.isNotEmpty() }
    return TraceEvidence(m.groupValues[1], event, quote)
}

/** Throws unless [item] is exactly one evidence format, with no surrounding whitespace. */
fun requireEvidence(item: String) = require(EVIDENCE.matches(item) && item == item.trim()) {
    "bad evidence '$item', expected one of 'test <Class> › <name>', 'commit <7-40 lowercase hex>', 'checked: <text>', 'not done: <text>', 'trace <session>#<event> [\"<quote>\"]'"
}

/** A checkable requirement `R<n>` of a plan, the [tasks] of that plan delivering it, and the [evidence] proving it. */
data class Requirement(val id: String, val text: String, val eval: EvalKind, val tasks: List<String> = emptyList(), val evidence: List<String> = emptyList()) {
    /** Unproven without evidence, not done with any `not done:` item, else proven. */
    val status get() = when {
        evidence.isEmpty() -> RequirementStatus.UNPROVEN
        evidence.any { it.startsWith("not done: ") } -> RequirementStatus.NOT_DONE
        else -> RequirementStatus.PROVEN
    }
}

/** Whether a decision binds work in the plan (`active`) or no longer does (`revoked`). */
enum class DecisionStatus {
    @SerializedName("active") ACTIVE,
    @SerializedName("revoked") REVOKED;

    val label = name.lowercase()

    companion object {
        fun of(label: String) = requireNotNull(entries.firstOrNull { it.label == label }) { "unknown decision status '$label', expected one of ${entries.map { it.label }}" }
    }
}

/** A binding decision `D<n>` taken on [date] (ISO local date), in [session] when one is named. */
data class Decision(val id: String, val date: String, val text: String, val session: String? = null, val status: DecisionStatus = DecisionStatus.ACTIVE)

/** An open question `Q<n>` for the user to decide, raised on [date] (ISO local date), in [session] when one is named, with optional suggested [options]. */
data class PlanQuestion(
    val id: String,
    val date: String,
    val text: String,
    val session: String? = null,
    val resolved: Boolean = false,
    val options: List<String> = emptyList(),
)

data class Blocker(val id: String, val text: String, val resolved: Boolean = false)

/** The plan's code review: its status at [commit] as of [date] (ISO local date), and what it found blocking. */
data class Review(val status: ReviewStatus, val commit: String?, val date: String, val blockers: List<Blocker> = emptyList())

/**
 * What makes a folder a plan folder, the folder's name being the plan's: its description and milestones in order, the
 * [constraints] work in it follows, its [decisions], [questions], [requirements] and [review]. [next] numbers the next
 * requirement, decision, blocker and question per prefix (`R`, `D`, `B`, `Q`), so their ids are never reused within the plan.
 */
data class Plan(
    val description: String? = null, val milestones: List<Milestone> = emptyList(),
    val constraints: String? = null, val decisions: List<Decision> = emptyList(),
    val requirements: List<Requirement> = emptyList(), val review: Review? = null,
    val next: Map<String, Int> = emptyMap(), val questions: List<PlanQuestion> = emptyList(),
    val settled: Boolean = false,
) {
    init {
        require(next.keys.all { it in ENTRY_PREFIXES } && next.values.all { it > 1 }) { "bad next $next" }
        require(constraints?.isBlank() != true) { "blank constraints" }
        val allTasks = tasks()
        val tasks = allTasks.map { it.id }.toSet()
        allTasks.forEach { t ->
            require(t.id !in t.dependsOn) { "task ${t.id} cannot depend on itself" }
            require(t.dependsOn.all { it in tasks }) { "task ${t.id} depends on tasks ${t.dependsOn - tasks} not of its plan" }
            require(t.dependsOn.toSet().size == t.dependsOn.size) { "task ${t.id} names a dependency twice: ${t.dependsOn}" }
            t.refs.forEach { r ->
                require(r.isNotBlank()) { "blank ref in task ${t.id}" }
                requireOneLine(r) { "ref in task ${t.id}" }
            }
            require(t.refs.toSet().size == t.refs.size) { "task ${t.id} names a ref twice: ${t.refs}" }
        }
        val byId = allTasks.associateBy { it.id }
        val state = mutableMapOf<String, Int>() // 1 = visiting, 2 = visited
        fun dfs(id: String, path: List<String>) {
            state[id] = 1
            for (dep in byId[id]?.dependsOn.orEmpty()) {
                when (state[dep]) {
                    1 -> throw IllegalArgumentException("dependency cycle: ${(path.dropWhile { it != dep } + dep).joinToString(" -> ")}")
                    null -> dfs(dep, path + dep)
                }
            }
            state[id] = 2
        }
        allTasks.forEach { if (it.id !in state) dfs(it.id, listOf(it.id)) }
        val ids = requirements.map { it.id } + decisions.map { it.id } + review?.blockers.orEmpty().map { it.id } + questions.map { it.id }
        require(ids.toSet().size == ids.size) { "duplicate plan entry ids $ids" }
        ids.forEach { id -> require(id.drop(1).toIntOrNull()?.let { it in 1 until (next[id.take(1)] ?: 1) } == true) { "bad entry id '$id' with next $next" } }
        requirements.forEach { r ->
            require(r.id.startsWith('R') && r.text.isNotBlank()) { "bad requirement $r" }
            requireOneLine(r.text) { "requirement ${r.id}" }
            require(r.tasks.all { it in tasks }) { "requirement ${r.id} names tasks ${r.tasks - tasks} not of its plan" }
            require(r.tasks.toSet().size == r.tasks.size) { "requirement ${r.id} names a task twice: ${r.tasks}" }
            r.evidence.forEach(::requireEvidence)
        }
        decisions.forEach { require(it.id.startsWith('D') && it.text.isNotBlank() && it.session?.isBlank() != true) { "bad decision $it" }; LocalDate.parse(it.date) }
        questions.forEach { q ->
            require(q.id.startsWith('Q') && q.text.isNotBlank() && q.session?.isBlank() != true) { "bad question $q" }
            q.options.forEach { o ->
                require(o.isNotBlank()) { "blank option in question ${q.id}" }
                requireOneLine(o) { "option in question ${q.id}" }
            }
            require(q.options.toSet().size == q.options.size) { "question ${q.id} names an option twice: ${q.options}" }
            LocalDate.parse(q.date)
        }
        review?.let { r ->
            LocalDate.parse(r.date)
            require(r.commit?.isBlank() != true) { "blank review commit" }
            r.blockers.forEach {
                require(it.id.startsWith('B') && it.text.isNotBlank()) { "bad blocker $it" }
                requireOneLine(it.text) { "blocker ${it.id}" }
            }
        }
    }

    fun tasks() = milestones.flatMap { it.tasks }

    /** Ids of tasks in [taskId]'s `dependsOn` that are not yet closed (`done` or `canceled`). */
    fun openDependenciesOf(taskId: String): List<String> {
        val byId = tasks().associateBy { it.id }
        return byId[taskId]?.dependsOn.orEmpty().filter { dep -> byId[dep]?.status?.closed != true }
    }

    /** Whether removing the plan loses nothing but its description: no milestone, constraints, decision, question, requirement or review. */
    val removable get() = milestones.isEmpty() && constraints == null && decisions.isEmpty() && questions.isEmpty() && requirements.isEmpty() && review == null

    /** Whether the plan holds anything `structure.json` version 5 brought, so the file must be written as version 5+. */
    val usesVersion5 get() = constraints != null || decisions.isNotEmpty() || requirements.isNotEmpty() || review != null || next.isNotEmpty()

    /** Whether the plan holds anything version 6 brought (`dependsOn` or `refs` on tasks). */
    val usesVersion6 get() = tasks().any { it.dependsOn.isNotEmpty() || it.refs.isNotEmpty() }

    /** Whether the plan holds anything version 7 brought (questions or a non-active decision status). */
    val usesVersion7 get() = questions.isNotEmpty() || decisions.any { it.status != DecisionStatus.ACTIVE } || "Q" in next

    /** Whether the plan holds anything version 8 brought (`settled`). */
    val usesVersion8 get() = settled

    companion object {
        val ENTRY_PREFIXES = setOf("R", "D", "B", "Q")

        /** A requirement or blocker is one sentence: its text holds no line break. */
        private fun requireOneLine(text: String, what: () -> String) = require('\n' !in text && '\r' !in text) { "${what()} text must be one line, got '$text'" }
    }
}

/** "3/7": done tasks over the tasks not canceled. */
fun progress(tasks: List<PlanTask>) = "${tasks.count { it.status == PlanStatus.DONE }}/${tasks.count { it.status != PlanStatus.CANCELED }}"
