package dev.myair.mcp

import com.google.gson.GsonBuilder
import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.claude.ReplyTurn
import dev.myair.claude.isAtOrUnder
import dev.myair.editor.ResumedSession
import dev.myair.folders.Folder
import dev.myair.folders.PlanChanges
import dev.myair.folders.PlanStatus
import dev.myair.folders.PlanTask
import dev.myair.folders.RequirementStatus
import dev.myair.folders.SessionFolders
import dev.myair.folders.StructureHistory
import dev.myair.folders.progress
import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.PlanManager
import dev.myair.store.PlanManagers
import java.nio.file.Path
import java.time.ZoneId

private val gson = GsonBuilder().create()

private fun MutableMap<String, Any?>.putNonEmpty(key: String, list: List<*>) {
    if (list.isNotEmpty()) put(key, list)
}

/** What `my_air_session_start` returns. */
fun startedJson(id: String, cwd: Path, project: Path): String =
    gson.toJson(linkedMapOf("id" to id, "cwd" to cwd.toString(), "project" to project.toString()))

/** What `my_air_session_resume` returns. */
fun resumedJson(id: String, resumed: ResumedSession): String = gson.toJson(
    linkedMapOf("id" to id, "cwd" to resumed.cwd.toString(), "project" to resumed.project.toString()).apply {
        if (resumed.waitsForTrust) put("waitsFor", "the user's trust in the directory, asked in the session's tab")
    },
)

fun SessionPage.toJson(
    structure: SessionFolders, zone: ZoneId, live: Map<String, LiveSession> = emptyMap(), includePrompts: Boolean = false,
): String = gson.toJson(
    linkedMapOf(
        "total" to total,
        "offset" to offset,
        "sessions" to sessions.map { session ->
            linkedMapOf<String, Any?>(
                "id" to session.id,
                "title" to session.title,
                "project" to session.cwd.toString(),
                "lastMessage" to session.lastMessage.atZone(zone).toOffsetDateTime().toString(),
                "folder" to structure.placeOf(session)?.let(structure::pathOf),
                "changedFiles" to session.changedFiles.size,
                "liveStatus" to live[session.id]?.status?.name?.lowercase(),
                "match" to snippets[session.id],
            ).apply {
                if (includePrompts) putNonEmpty("prompts", session.prompts.map { it.take(PROMPT_CHARS) })
                if (session.profile != DEFAULT_PROFILE) put("profile", session.profile)
            }
        },
    ),
)

/** What `my_air_session_tail` returns: live status, changed files and the newest [limit] reply turns of [session]. */
fun sessionTailJson(session: ClaudeSession, live: LiveSession?, turns: List<ReplyTurn>, limit: Int, zone: ZoneId): String {
    val tail = turns.takeLast(limit)
    return gson.toJson(
        linkedMapOf<String, Any?>(
            "id" to session.id,
            "title" to session.title,
            "project" to session.cwd.toString(),
            "lastMessage" to session.lastMessage.atZone(zone).toOffsetDateTime().toString(),
            "liveStatus" to live?.status?.name?.lowercase(),
            "changedFilesTotal" to session.changedFiles.size,
            "totalTurns" to turns.size,
        ).apply {
            if (session.profile != DEFAULT_PROFILE) put("profile", session.profile)
            putNonEmpty("changedFiles", session.changedFiles.take(MAX_TAIL_FILES).map { it.toString() })
            putNonEmpty("turns", tail.map { t ->
                linkedMapOf<String, Any?>(
                    "index" to t.index,
                    "prompt" to t.prompt?.take(TAIL_PROMPT_CHARS),
                    "timestamp" to t.timestamp?.atZone(zone)?.toOffsetDateTime()?.toString(),
                    "text" to t.text.take(TAIL_REPLY_CHARS),
                )
            })
        },
    )
}

private const val MAX_TAIL_FILES = 50
private const val TAIL_PROMPT_CHARS = 500
private const val TAIL_REPLY_CHARS = 4000

/**
 * The folder tree in the user's order. By default each folder carries `sessionCount` (omitted when 0) rather than the
 * full list of session ids; pass [includeSessions] true for `sessions`. Empty lists and null fields are omitted.
 */
fun SessionFolders.treeJson(
    reviews: Set<String> = emptySet(), canvases: Set<String> = emptySet(), includeSessions: Boolean = false, bots: Set<String> = emptySet(),
): String {
    fun kind(folder: Folder) = when (folder.id) {
        in reviews -> "review"
        in canvases -> "canvas"
        in bots -> "bot"
        else -> null
    }
    fun node(folder: Folder, prefix: String): Map<String, Any?> = linkedMapOf<String, Any?>("path" to prefix + folder.name).apply {
        kind(folder)?.let { put("kind", it) }
        putNonEmpty("dirs", folder.dirs)
        folder.workdir?.let { put("workdir", it) }
        folder.plan?.let { put("plan", "${progress(it.tasks())} tasks done") }
        if (includeSessions) putNonEmpty("sessions", folder.items.map { it.id })
        else if (folder.items.isNotEmpty()) put("sessionCount", folder.items.size)
        putNonEmpty("folders", folder.folders.map { node(it, "$prefix${folder.name}/") })
    }
    return gson.toJson(folders.map { node(it, "") })
}

/** Compact confirmation for `my_air_folders_apply` when `full` is not requested. */
fun foldersApplyJson(applied: Int, canvases: Set<String>, structure: SessionFolders): String = gson.toJson(
    linkedMapOf<String, Any?>("ok" to true, "applied" to applied).apply {
        putNonEmpty("canvases", canvases.map(structure::pathOf))
    },
)

/** Snapshots newest first with their counts; one that does not parse shows its error instead, so it hides no other. */
fun StructureHistory.toJson(loadPlan: ((String) -> dev.myair.folders.Plan)? = null): String = gson.toJson(
    list().map { snapshot ->
        val entry = linkedMapOf<String, Any>("name" to snapshot.name, "taken" to snapshot.taken.toString(), "source" to snapshot.source.label)
        try {
            val folders = SessionFolders.parse(read(snapshot.name), loadPlan)
            entry["folders"] = folders.all().count()
            entry["sessions"] = folders.all().sumOf { it.items.size }
        } catch (e: Exception) {
            entry["error"] = "${e.javaClass.simpleName}: ${e.message}"
        }
        entry
    },
)

/** Per-plan snapshots newest first with milestone, task and decision counts. */
fun dev.myair.folders.PlanFilesStore.historyJson(folderId: String): String = gson.toJson(
    listHistory(folderId).map { snapshot ->
        val entry = linkedMapOf<String, Any>("name" to snapshot.name, "taken" to snapshot.taken.toString(), "source" to snapshot.source.label)
        try {
            val plan = readHistory(folderId, snapshot.name)
            entry["milestones"] = plan.milestones.size
            entry["tasks"] = plan.tasks().size
            entry["decisions"] = plan.decisions.size
        } catch (e: Exception) {
            entry["error"] = "${e.javaClass.simpleName}: ${e.message}"
        }
        entry
    },
)

/**
 * The plan of [folder], optionally narrowed by [compact], [statusFilter] (`open` or a [PlanStatus] label),
 * [milestoneFilter] (`M<n>`) or [taskFilter] (`T<n>`, returning that task alone with its milestone id).
 */
fun SessionFolders.planJson(
    folder: Folder, sessions: List<ClaudeSession>, live: Map<String, LiveSession>, managers: PlanManagers, zone: ZoneId,
    compact: Boolean = false, statusFilter: String? = null, milestoneFilter: String? = null, taskFilter: String? = null,
): String = gson.toJson(planMap(folder, sessions, live, managers, zone, compact, statusFilter, milestoneFilter, taskFilter))

/** The plans of [folders] as a JSON array, each as [planJson] gives it. */
fun SessionFolders.plansJson(
    folders: List<Folder>, sessions: List<ClaudeSession>, live: Map<String, LiveSession>, managers: PlanManagers, zone: ZoneId,
    compact: Boolean = false, statusFilter: String? = null, milestoneFilter: String? = null, taskFilter: String? = null,
): String = gson.toJson(folders.map { planMap(it, sessions, live, managers, zone, compact, statusFilter, milestoneFilter, taskFilter) })

/** Compact confirmation for `my_air_plan_apply` when `full` is not requested. */
fun SessionFolders.planApplyJson(folder: Folder, report: PlanChanges.Report): String {
    val plan = checkNotNull(folder.plan) { "folder ${folder.id} has no plan" }
    val tasks = plan.tasks()
    val counts = tasks.filter { it.status != PlanStatus.CANCELED }.groupingBy { it.status }.eachCount()
    val openWork = listOf(PlanStatus.IN_PROGRESS to "in progress", PlanStatus.WAITING to "waiting", PlanStatus.BLOCKED to "blocked")
        .mapNotNull { (s, label) -> counts[s]?.let { "$it $label" } }.joinToString(", ")
    return gson.toJson(
        linkedMapOf<String, Any?>(
            "folder" to pathOf(folder.id),
            "progress" to progress(tasks),
            "openWork" to openWork.takeIf { it.isNotEmpty() },
        ).apply {
            putNonEmpty("created", report.created)
            putNonEmpty("updated", report.updated)
            putNonEmpty("deleted", report.deleted)
        },
    )
}

/** What `my_air_canvas_set_manager` returns. */
fun canvasManagerSetJson(canvas: String, manager: PlanManager, previous: String?): String = gson.toJson(
    linkedMapOf(
        "canvas" to canvas,
        "manager" to linkedMapOf("id" to manager.session, "cwd" to manager.cwd.toString(), "project" to manager.project.toString()),
        "previous" to previous,
    ),
)

/**
 * What `my_air_plan_set_manager` returns: the plan's path, directories and working directory, its new manager, the previous
 * manager's id, and a hint when the manager runs outside both, where new task sessions would not start and from where
 * `my_air_plan_get` would not find the plan; omitted otherwise.
 */
fun managerSetJson(plan: String, folder: Folder, manager: PlanManager, previous: String?): String {
    val inPlan = (folder.dirs + listOfNotNull(folder.workdir)).any(manager.cwd::isAtOrUnder)
    return gson.toJson(
        linkedMapOf<String, Any?>(
            "plan" to plan,
            "workdir" to folder.workdir,
            "manager" to linkedMapOf("id" to manager.session, "cwd" to manager.cwd.toString(), "project" to manager.project.toString()),
            "previous" to previous,
            "hint" to if (inPlan) null else "The manager runs in ${manager.cwd}, outside the plan's directories and working directory, " +
                "so new sessions of its tasks do not start there and my_air_plan_get does not find the plan from there. With the " +
                "user's approval, my_air_folders_apply with set_workdir of '$plan' to that directory fixes both; unbind a directory " +
                "of the plan no longer used.",
        ).apply { putNonEmpty("dirs", folder.dirs) },
    )
}

private fun SessionFolders.planMap(
    folder: Folder, sessions: List<ClaudeSession>, live: Map<String, LiveSession>, managers: PlanManagers, zone: ZoneId,
    compact: Boolean, statusFilter: String?, milestoneFilter: String?, taskFilter: String?,
): Map<String, Any?> {
    val plan = checkNotNull(folder.plan) { "folder ${folder.id} has no plan" }
    val byTask = sessions.filter { taskOf(it)?.first?.id == folder.id }.groupBy { it.brief!!.planTask!! }
    fun taskMap(t: PlanTask, includeDescription: Boolean): Map<String, Any?> = linkedMapOf<String, Any?>(
        "id" to t.id,
        "title" to t.title,
        "status" to t.status.label,
        "next" to t.next,
    ).apply {
        if (includeDescription) t.description?.let { put("description", it) }
        putNonEmpty("dependsOn", t.dependsOn)
        putNonEmpty("blockedBy", plan.openDependenciesOf(t.id))
        putNonEmpty("refs", t.refs)
        putNonEmpty("sessions", byTask[t.id].orEmpty().sortedByDescending { it.lastMessage }.map { s ->
            linkedMapOf<String, Any?>(
                "id" to s.id,
                "title" to s.title,
                "lastMessage" to s.lastMessage.atZone(zone).toOffsetDateTime().toString(),
                "status" to live[s.id]?.status?.name?.lowercase(),
            )
        })
    }
    if (taskFilter != null) {
        val milestone = requireNotNull(plan.milestones.firstOrNull { m -> m.tasks.any { it.id == taskFilter } }) {
            "no task '$taskFilter' in plan '${pathOf(folder.id)}'"
        }
        val task = milestone.tasks.first { it.id == taskFilter }
        return linkedMapOf<String, Any?>(
            "folder" to pathOf(folder.id),
            "milestone" to milestone.id,
            "milestoneTitle" to milestone.title,
            "task" to taskMap(task, includeDescription = true),
        )
    }
    val statusPredicate: ((PlanTask) -> Boolean)? = statusFilter?.let { filter ->
        if (filter == "open") { t: PlanTask -> !t.status.closed }
        else PlanStatus.of(filter).let { wanted -> { t: PlanTask -> t.status == wanted } }
    }
    val milestones = if (milestoneFilter == null) plan.milestones else listOf(
        requireNotNull(plan.milestones.firstOrNull { it.id == milestoneFilter }) { "no milestone '$milestoneFilter' in plan '${pathOf(folder.id)}'" },
    )
    return linkedMapOf<String, Any?>(
        "folder" to pathOf(folder.id),
        "workdir" to folder.workdir,
        "manager" to managers.byFolder[folder.id]?.session,
        "progress" to progress(plan.tasks()),
    ).apply {
        putNonEmpty("dirs", folder.dirs)
        if (!compact) {
            plan.description?.let { put("description", it) }
            plan.constraints?.let { put("constraints", it) }
            putNonEmpty("questions", plan.questions.map { q ->
                linkedMapOf<String, Any?>("id" to q.id, "date" to q.date, "text" to q.text, "session" to q.session, "resolved" to q.resolved).apply {
                    putNonEmpty("options", q.options)
                }
            })
            putNonEmpty("decisions", plan.decisions.map { linkedMapOf("id" to it.id, "date" to it.date, "text" to it.text, "session" to it.session, "status" to it.status.label) })
            putNonEmpty("requirements", plan.requirements.map { r ->
                linkedMapOf<String, Any?>("id" to r.id, "text" to r.text, "eval" to r.eval.label, "status" to r.status.name.lowercase()).apply {
                    putNonEmpty("tasks", r.tasks)
                    putNonEmpty("evidence", r.evidence)
                }
            })
        } else {
            val openQuestions = plan.questions.count { !it.resolved }
            if (openQuestions > 0) put("openQuestions", openQuestions)
            if (plan.decisions.isNotEmpty()) put("decisionsCount", plan.decisions.size)
            if (plan.requirements.isNotEmpty()) {
                put("requirementsSummary", "${plan.requirements.count { it.status == RequirementStatus.PROVEN }}/${plan.requirements.size} proven")
            }
        }
        plan.review?.let { r ->
            put("review", linkedMapOf<String, Any?>("status" to r.status.label, "commit" to r.commit, "date" to r.date).apply {
                putNonEmpty("blockers", r.blockers.map { linkedMapOf("id" to it.id, "text" to it.text, "resolved" to it.resolved) })
            })
        }
        val mappedMilestones = milestones.mapNotNull { m ->
            val filteredTasks = if (statusPredicate == null) m.tasks else m.tasks.filter(statusPredicate)
            if (statusPredicate != null && filteredTasks.isEmpty()) return@mapNotNull null
            linkedMapOf<String, Any?>(
                "id" to m.id,
                "title" to m.title,
                "status" to if (m.done) "done" else "open",
                "progress" to progress(m.tasks),
            ).apply {
                if (!compact) m.description?.let { put("description", it) }
                putNonEmpty("tasks", filteredTasks.map { taskMap(it, includeDescription = !compact) })
            }
        }
        putNonEmpty("milestones", mappedMilestones)
    }
}
