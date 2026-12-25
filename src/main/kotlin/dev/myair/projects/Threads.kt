package dev.myair.projects

import dev.myair.actions.windowsArgument
import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import dev.myair.folders.PlanStatus
import dev.myair.folders.PlanTask
import dev.myair.store.ClaudeProject
import dev.myair.store.ReportKind
import dev.myair.store.ThreadRecord
import dev.myair.store.ThreadReport
import dev.myair.store.ThreadStartMode
import java.nio.file.Path
import java.text.Normalizer
import java.time.Duration
import java.time.Instant
import java.util.Locale

/** How long a started or woken thread may take to show up in the live registry or to report. */
val THREAD_START_LIMIT: Duration = Duration.ofSeconds(120)

const val DID_NOT_START = "did not start within 120 s"
const val ENDED_WITHOUT_REPORT = "ended without a report"

/** The groups threads are shown in, in order. */
enum class ThreadGroup(val label: String) {
    NEEDS_YOU("Needs you"),
    READY("Ready for review"),
    WORKING("Working"),
    IDLE("Idle"),
    RESOLVED("Resolved"),
}

enum class ThreadState(val group: ThreadGroup) {
    NEEDS_INPUT(ThreadGroup.NEEDS_YOU),
    FAILED(ThreadGroup.NEEDS_YOU),
    READY(ThreadGroup.READY),
    STARTING(ThreadGroup.WORKING),
    WORKING(ThreadGroup.WORKING),
    IDLE(ThreadGroup.IDLE),
    RESOLVED(ThreadGroup.RESOLVED),
    ;

    val label = name.lowercase()

    /** Counts towards [ClaudeProject.maxThreads]. */
    val works get() = group == ThreadGroup.WORKING
}

/** A thread as it stands: [live] is its session's status in the registry, null when it does not run; [problem] says why it [ThreadState.FAILED]. */
data class ThreadView(val record: ThreadRecord, val state: ThreadState, val live: SessionStatus?, val problem: String? = null) {
    /** There is a process to stop: one the registry lists, or a job it does not list yet. */
    val runs get() = live != null || state == ThreadState.STARTING && record.job != null
}

/** Whether [session] is that of this thread; a job's session, which the record learns a moment after the start, begins with the job's id. */
fun ThreadRecord.runs(session: String): Boolean = if (this.session != null) this.session == session else job != null && session.startsWith(job)

/** Whether [thread], whose newest report is [report], was started or woken a moment ago and its job is not in the registry yet: nothing else may run its session. */
fun startsNow(thread: ThreadRecord, report: ThreadReport?, now: Instant): Boolean =
    threadView(thread, PlanStatus.IN_PROGRESS, live = null, report, changed = false, now).state == ThreadState.STARTING

/** The registry's entry of [thread]: that of its session, whoever runs it, else that of its job. */
fun Map<String, LiveSession>.ofThread(thread: ThreadRecord): LiveSession? =
    thread.session?.let(::get) ?: thread.job?.let { job -> values.firstOrNull { it.job == job } }

/**
 * Where [thread] stands at [now]: [task] is its plan task's status (null for a task deleted meanwhile), [live] its
 * session's status, [report] its newest report since its last start or wake, [changed] whether its branch differs from its base.
 * A task that waits for the user does not make its finished thread need them: that question is the coordinator's.
 */
fun threadView(thread: ThreadRecord, task: PlanStatus?, live: SessionStatus?, report: ThreadReport?, changed: Boolean, now: Instant): ThreadView {
    fun view(state: ThreadState, problem: String? = null) = ThreadView(thread, state, live, problem)
    val silent = live == null && !thread.stopped && report == null
    return when {
        task == null || task.closed -> view(ThreadState.RESOLVED)
        live == SessionStatus.NEEDS_INPUT -> view(ThreadState.NEEDS_INPUT)
        live == SessionStatus.WORKING -> view(ThreadState.WORKING)
        thread.error != null -> view(ThreadState.FAILED, thread.error)
        silent && Duration.between(thread.started, now) < THREAD_START_LIMIT -> view(ThreadState.STARTING)
        silent -> view(ThreadState.FAILED, if (thread.session == null) DID_NOT_START else ENDED_WITHOUT_REPORT)
        report?.kind == ReportKind.FAILED -> view(ThreadState.FAILED, report.text)
        changed -> view(ThreadState.READY)
        else -> view(ThreadState.IDLE)
    }
}

/**
 * What a thread is asked to be started with; the nulls leave the choice to the project. [approved]: the user agreed to
 * this very start; [byUser]: they clicked it themselves, so nobody needs to ask them.
 */
data class ThreadRequest(
    val prompt: String, val dir: Path? = null, val base: String? = null, val branch: String? = null, val model: String? = null, val effort: String? = null,
    val approved: Boolean = false, val byUser: Boolean = false,
) {
    val setsUp get() = listOf(dir, base, branch, model, effort).any { it != null }
}

sealed interface ThreadStart {
    data class Refused(val reason: String) : ThreadStart

    /** Continue the session of [thread], which ended. */
    data class Wake(val thread: ThreadRecord) : ThreadStart

    /** Start a session; [failed] is the record of an earlier start that never got one, whose worktree is used again. */
    data class New(val failed: ThreadRecord?) : ThreadStart
}

/** What to do with a [request] to start or wake the thread of [task] of the project at folder path [path], whose threads stand as [threads]. */
fun threadStart(path: String, project: ClaudeProject, task: PlanTask, threads: List<ThreadView>, request: ThreadRequest): ThreadStart {
    val own = threads.firstOrNull { it.record.task == task.id }
    val working = threads.filter { it.state.works }.map { it.record.task }
    fun refused(reason: String) = ThreadStart.Refused(reason)
    return when {
        request.prompt.isBlank() -> refused("prompt is blank")
        project.paused -> refused("project '$path' is paused")
        task.status.closed -> refused("task ${task.id} is ${task.status.label}")
        project.start == ThreadStartMode.PROPOSE && !request.approved && !request.byUser ->
            refused("this project proposes threads: leave ${task.id} pending and ask the user")
        own?.live != null ->
            refused("thread ${task.id} is running (${own.live.name.lowercase().replace('_', ' ')}); send it a message with SendMessage to '${own.record.name}'")
        own?.state == ThreadState.STARTING -> refused("thread ${task.id} is starting")
        working.size >= project.maxThreads -> refused("${working.size} of ${project.maxThreads} threads are working: ${working.joinToString()}")
        own?.record?.session == null -> ThreadStart.New(own?.record)
        request.setsUp -> refused("${task.id} has a thread already; model, effort, base, branch and dir are for new threads")
        else -> ThreadStart.Wake(own.record)
    }
}

private const val SLUG_CHARS = 40

/** `T8-napraw-zolty-blad`: the branch of the thread of task [task] named after its [title]. */
fun threadBranch(task: String, title: String): String {
    // Unicode does not decompose the stroke of an ł as it does the accents of other letters.
    val plain = Normalizer.normalize(title.lowercase(Locale.ROOT).replace('ł', 'l'), Normalizer.Form.NFD).replace(Regex("\\p{M}"), "")
    val slug = plain.replace(Regex("[^a-z0-9]+"), "-").trim('-')
    val cut = if (slug.length <= SLUG_CHARS) slug else slug.take(SLUG_CHARS + 1).substringBeforeLast('-').take(SLUG_CHARS)
    return listOf(task, cut).filter { it.isNotEmpty() }.joinToString("-")
}

/** `T8 Fix login`: how the thread's session is named, and what a message to it is sent to. */
fun threadName(task: PlanTask): String = "${task.id} ${task.title.trim()}"

/** The arguments of `claude` starting [thread] with its system prompt in [prompt] and its settings in [settings]; `--bg` ignores `--session-id`, so none is given. */
fun threadArgs(project: ClaudeProject, thread: ThreadRecord, request: ThreadRequest, prompt: Path, settings: Path): List<String> = buildList {
    add("--bg")
    addAll(listOf("--name", windowsArgument(thread.name)))
    addAll(listOf("--settings", settings.toString(), "--append-system-prompt-file", prompt.toString()))
    addAll(listOf("--permission-mode", project.permissionMode))
    (request.model ?: project.model)?.let { addAll(listOf("--model", it)) }
    (request.effort ?: project.effort)?.let { addAll(listOf("--effort", it)) }
    project.addDirs.forEach { addAll(listOf("--add-dir", it)) }
    addAll(listOf("--", windowsArgument(request.prompt)))
}

/** The arguments waking [session]: with any other flag claude would start a copy of it under a new id. */
fun wakeArgs(session: String, prompt: String): List<String> = listOf("--bg", "--resume", session, "--", windowsArgument(prompt))
