package dev.myair.projects

import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import dev.myair.folders.Plan
import dev.myair.folders.PlanStatus
import dev.myair.folders.PlanTask
import dev.myair.store.ClaudeProject
import dev.myair.store.ProjectMemory
import dev.myair.store.ProjectSnapshot
import java.time.Instant

/** Suggested tasks the plan tab lists; the others stay in their milestones, where each can be started too. */
const val SUGGESTED_SHOWN = 5

/**
 * A thread's row in the plan tab: [title] is its task's, or the thread's own name when the task was deleted; [note] says in
 * a line what it does, waits for or reported last; [at] is when it was last heard of.
 */
data class ThreadRow(val view: ThreadView, val title: String, val note: String?, val at: Instant)

/** A Claude project as the plan tab shows it; [suggested] are the tasks that could get a thread now. */
data class ProjectView(val project: ClaudeProject, val threads: List<ThreadRow>, val suggested: List<PlanTask>, val memory: ProjectMemory) {
    fun thread(task: String): ThreadRow? = threads.firstOrNull { it.view.record.task == task }
}

/** The view of [snapshot] beside [plan], its threads standing as [threads] ([threadViews]) while [live] sessions run; [sessions] by id. */
fun projectViewOf(snapshot: ProjectSnapshot, plan: Plan, threads: List<ThreadView>, live: Map<String, LiveSession>, sessions: Map<String, ClaudeSession>): ProjectView {
    val tasks = plan.tasks().associateBy { it.id }
    val rows = threads.map { view ->
        val task = tasks[view.record.task]
        val report = snapshot.reports[view.record.task]
        val session = view.record.session?.let(sessions::get)
        val note = when (view.state) {
            ThreadState.STARTING -> "starting"
            ThreadState.WORKING -> session?.brief?.current?.content
            ThreadState.FAILED -> view.problem
            ThreadState.NEEDS_INPUT ->
                if (view.live == SessionStatus.NEEDS_INPUT) live.ofThread(view.record)?.waitingFor ?: "waits for your answer"
                else task?.next ?: "waits for you"
            ThreadState.READY, ThreadState.IDLE, ThreadState.RESOLVED -> report?.text
        }
        ThreadRow(view, task?.title ?: view.record.name, note?.let(::firstLine), listOfNotNull(view.record.started, report?.at, session?.lastMessage).max())
    }
    return ProjectView(snapshot.project, rows, suggestedTasks(plan, threads.map { it.record.task }.toSet()), snapshot.memory)
}

/** The tasks of [plan] that could get a thread now: pending, in a milestone not done, waiting for no other task, none [started] already. */
fun suggestedTasks(plan: Plan, started: Set<String>): List<PlanTask> =
    plan.milestones.filterNot { it.done }.flatMap { it.tasks }
        .filter { it.status == PlanStatus.PENDING && it.id !in started && plan.openDependenciesOf(it.id).isEmpty() }

/** `2 working · 1 needs you · 1 ready · limit 3`, `paused` first when it is. */
fun threadsSummary(view: ProjectView): String {
    val counts = view.threads.groupingBy { it.view.state.group }.eachCount()
    fun count(group: ThreadGroup, text: (Int) -> String) = counts[group]?.let { "$it ${text(it)}" }
    return listOfNotNull(
        "paused".takeIf { view.project.paused },
        count(ThreadGroup.WORKING) { "working" },
        count(ThreadGroup.NEEDS_YOU) { if (it == 1) "needs you" else "need you" },
        count(ThreadGroup.READY) { "ready" },
        "limit ${view.project.maxThreads}",
    ).joinToString(" · ")
}

/** The first message of a thread the user starts on [task] with one click; the task itself is in its system prompt. */
fun startPrompt(task: PlanTask): String = "Do task ${task.id} of the plan: ${task.title.trim()}"

private fun firstLine(text: String): String? = text.lineSequence().map { it.replace("**", "").replace("`", "").trim().trimStart('#', ' ') }.firstOrNull { it.isNotEmpty() }
