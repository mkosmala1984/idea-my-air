package dev.myair.editor

import dev.myair.claude.Brief
import dev.myair.claude.ClaudeSession
import dev.myair.folders.DecisionStatus
import dev.myair.folders.Folder
import dev.myair.folders.Plan
import dev.myair.folders.PlanTask
import dev.myair.folders.SessionFolders

/**
 * What every `claude` a session tab starts appends to its system prompt (`--append-system-prompt`), on `--resume` too:
 * claude records a session's prompt on its first request and builds it again from the current launch's flags only after
 * a compaction. It names nothing of one session, so every session sends the same prompt and shares its cache; the base
 * is read from git when needed, since the context pane may change it after the start. One line without `"`, `<` or `>`,
 * as it travels on a Windows command line.
 */
fun appendedSystemPrompt(briefs: Boolean, filing: Boolean): String = listOfNotNull(
    "This session runs in a My Air tab of IntelliJ IDEA.",
    "My Air stores the base of a branch it created as `git config branch.NAME.myAirBase`, NAME being the branch: when the " +
        "current branch has one, diff, review and target pull requests against that base, not the default branch.",
    "The IDE's MCP server provides My Air tools (details in each tool's description): my_air_sessions_find (search sessions), " +
        "my_air_session_tail (read live status, changed files and latest turns of a session), my_air_session_start (start a new tab only when asked), " +
        "my_air_session_resume (go on with a finished session, only when asked), " +
        "my_air_folders_get and my_air_folders_apply (apply only after user approval), my_air_history_list and my_air_history_restore (undo).",
    "For projects with plans: call my_air_plan_get (use compact true or plan/status/milestone/task filters for large plans) at the start, " +
        "name the matching task in plan_task" + (if (briefs) " via my_air_set_brief," else ",") +
        " keep status and next step current with my_air_plan_apply (delete/move only after user approval), and change manager with my_air_plan_set_manager only when asked.",
    "Review folders use my_air_review_start (create a review folder and start its manager only when asked), my_air_review_get, my_air_review_apply (change finding states only on user's word), my_air_review_report (called once by a reviewer run), my_air_review_profiles_get / my_air_review_profiles_set (read or change reviewer profiles in ~/.my-air/review-profiles.json only when asked), and my_air_quick_review (start a lightweight conductor session with hidden background reviewer subagents only when asked).",
    "Canvas folders (kind canvas) render OpenUI via my_air_canvas_show after reading my_air_canvas_language; use my_air_canvas_set_manager only when asked.",
    "Bot folders (kind bot) carry SOUL.md, MEMORY.md and triggers managed via my_air_bot_get, my_air_bot_soul_update, my_air_bot_memory_update, my_air_bot_triggers_apply, my_air_bot_run_now and my_air_bot_spawn_worker.",
    "A plan can be a Claude project, whose manager runs its tasks as threads: my_air_project_create (makes one, or turns a plan into one; only when the user asked), my_air_project_get (settings, threads, memory), my_air_project_apply (settings, notes, pause, stop a thread) and my_air_thread_start (for the project's coordinator, or when the user asks).",
    if (!briefs) null else "Call the my_air_set_brief tool once you understand the user's first request, and again whenever the " +
        "goal changes or a task starts or finishes.",
    if (!filing) null else "File and title this session through my_air_set_brief without asking: give title (at most " +
        "${Brief.TITLE_CHARS} chars, in the user's language) and folder in the first call, and give either again only when the " +
        "goal changes, since both stay until replaced and the user may have renamed or moved the folder since; before giving " +
        "folder, call my_air_folders_get first and pick the existing folder that fits, naming a new one only when none does, " +
        "one level below an existing folder and never in a plan folder. The user's own filing and renaming win over them.",
).joinToString(" ")

/**
 * Teaches claude the figures the session view draws. In the prompt file of sessions started in the view only: the terminal
 * would show the blocks as code.
 */
val figuresPrompt: String by lazy {
    checkNotNull(SessionLook::class.java.getResourceAsStream("/session/figures-prompt.txt")) { "session/figures-prompt.txt missing" }
        .use { String(it.readAllBytes(), Charsets.UTF_8) }.trim()
}

/** What a session's prompt file holds: the prompt of its [folder], and after it, in the view, the figures; null for nothing. */
fun sessionPrompt(folder: String?, look: SessionLook): String? =
    listOfNotNull(folder, figuresPrompt.takeIf { look == SessionLook.VIEW }).joinToString("\n\n").ifEmpty { null }

/** A new session's place in a plan, chosen where it was started: the plan folder it is filed in, and the task if one. */
data class PlanStart(val folderId: String, val taskId: String?)

/**
 * The plan session [sessionId] works in, with its task when known: the task its brief names ([session], null before a scan
 * found it), else [start]'s task, else no task in the plan folder the session shows in (for a new session, the one it is
 * filed in). Null outside every plan. A plan's manager ([managed], its plan folder's id) works in that plan, on no task,
 * wherever it was moved and whatever task its brief names.
 */
fun sessionPlan(structure: SessionFolders, sessionId: String, session: ClaudeSession?, start: PlanStart?, managed: String? = null): Pair<Folder, PlanTask?>? {
    managed?.let { return checkNotNull(structure.find(it)) { "no plan folder $it for its manager $sessionId" } to null }
    (session?.let(structure::taskOf) ?: start?.taskId?.let(structure::findTask))?.let { return it }
    val place = session?.let(structure::placeOf) ?: structure.folderOf(sessionId)
    return place?.let(structure::planFolderAt)?.let { it to null }
}

/**
 * What a session in a plan adds to its system prompt (`--append-system-prompt-file`, so Markdown keeps its lines): the
 * plan's name, path, ideal state (its description) and constraints, its requirements (all of them for the manager, else
 * those naming the session's task, with the rule to add evidence to them when the task closes), and the task's and its
 * milestone's descriptions. Only these, which rarely change: claude keeps a session's prompt until it compacts, so
 * statuses, evidence and next steps here would go stale. [manager]: the session is the plan's manager
 * ([dev.myair.planview.PlanFiles]), shown beside the plan in its tab.
 */
fun planPrompt(structure: SessionFolders, folder: Folder, task: PlanTask?, briefs: Boolean, manager: Boolean = false): String {
    val plan = checkNotNull(folder.plan) { "folder ${folder.id} has no plan" }
    val path = structure.pathOf(folder.id)
    val activeDecisions = plan.decisions.filter { it.status == DecisionStatus.ACTIVE }
    return buildString {
        append("# My Air plan: ${folder.name}\n\n")
        append("This session works in the plan \"${folder.name}\" (folder path \"$path\", the plan argument of my_air_plan_apply). ")
        if (plan.description != null || plan.constraints != null || activeDecisions.isNotEmpty() || plan.requirements.isNotEmpty() || task != null) {
            append("Below are its descriptions as they were when this was written; ")
        }
        append("read current statuses, open questions and next steps with my_air_plan_get.\n")
        plan.description?.let { append("\n## Ideal state\n\n$it\n") }
        plan.constraints?.let { append("\n## Constraints\n\n$it\n") }
        if (activeDecisions.isNotEmpty()) {
            append("\n## Decisions\n\n")
            append("These active decisions are binding: follow them unless the user changes or revokes them.\n\n")
            activeDecisions.forEach { append("- **${it.id}** (${it.date}) ${it.text}\n") }
        }
        val requirements = plan.requirements.filter { manager || (task != null && task.id in it.tasks) }
        if (requirements.isNotEmpty()) {
            append("\n## Requirements\n\n")
            requirements.forEach { append("- **${it.id}** (${it.eval.label}) ${it.text}\n") }
            if (!manager) {
                append("\nWhen the task closes, record evidence for these requirements with my_air_plan_apply add_evidence, one item each: ")
                append("'test <Class> › <name>', 'commit <sha>', 'checked: <what was done>' or 'not done: <why>'.\n")
            }
        }
        if (task != null) {
            val milestone = plan.milestones.first { task in it.tasks }
            append("\n## Task ${task.id}: ${task.title}\n\n")
            append("This session works on task ${task.id}" + (if (briefs) "; name it as plan_task in my_air_set_brief." else ".") + "\n")
            task.description?.let { append("\n$it\n") }
            append("\n## Milestone ${milestone.id}: ${milestone.title}\n")
            milestone.description?.let { append("\n$it\n") }
        }
        if (manager) {
            append("\n## Managing the plan\n\n")
            append("This session manages this plan: the user sees the plan beside this session, in the same tab, and asks it to ")
            append("reorganise the plan. Change the plan with my_air_plan_apply; the view shows each change as it lands. ")
            append("Add and edit milestones and tasks freely, but delete or move them only after the user agreed.\n")
            append("The plan's description is its ideal state; change it with set_description. ")
            append("Put open choices waiting for the user into Questions with add_question (include short suggested options when there are clear choices); when answered, mark the question resolved and record any binding choice with add_decision. ")
            append("Active decisions are binding on all sessions in the plan; record one with add_decision whenever the ideal state, constraints or requirements change, and revoke an outdated decision with update (status revoked) rather than leaving it active. ")
            append("Add evidence to a requirement with add_evidence as tasks close, as a test, a commit, a check or a not done reason. ")
            append("After a code review set it with set_review and its blockers with add_blocker. ")
            append("Delete requirements, decisions, questions or blockers only after the user agreed.\n")
        }
    }
}

/**
 * The message Turn into Plan sends the session it turns into [plan]'s manager ([managerPrompt]: `planPrompt(manager = true)`):
 * the plan was just made from this conversation and is empty, so the session fills it from what was said and done, then
 * reports. Only for a new plan: `my_air_plan_set_manager` hands over a plan that may be filled already.
 */
fun turnIntoPlanMessage(plan: Folder, managerPrompt: String): String {
    check(plan.plan == Plan()) { "folder ${plan.id} holds a plan already filled" }
    return "I turned this session into the My Air plan \"${plan.name}\", which this session now manages. The plan is empty: " +
        "fill it from this conversation with my_air_plan_apply: the ideal state (set_description), constraints, requirements, " +
        "decisions taken so far, open questions for me to decide (add_question), and milestones and tasks, work already finished as done, with next steps for the rest. " +
        "Put in only what this conversation settled or did; ask me about the rest. Then tell me briefly what the plan holds.\n\n" +
        managerPrompt
}

/** As [turnIntoPlanMessage], for a session that becomes the coordinator of the new Claude project [plan]; [coordinatorPrompt] tells it its role. */
fun turnIntoProjectMessage(plan: Folder, managerPrompt: String, coordinatorPrompt: String): String =
    turnIntoPlanMessage(plan, managerPrompt) + coordinatorPrompt +
        "\nOnce the plan is filled, tell me which tasks could get threads, and start none before I answer."
