package dev.myair.mcp

import com.google.gson.GsonBuilder
import dev.myair.folders.Plan
import dev.myair.folders.PlanStatus
import dev.myair.projects.ThreadView
import dev.myair.store.ProjectNote
import dev.myair.store.ProjectSnapshot
import dev.myair.store.ThreadRecord
import java.nio.file.Path
import java.time.ZoneId

private val GSON = GsonBuilder().disableHtmlEscaping().create()

/** How much of a thread's last report the overview shows. */
private const val REPORT_HEAD = 300

/**
 * What `my_air_project_get` returns: the settings, the [threads] with their states, the tasks without one that may get one
 * (`suggested`, those whose dependencies are not done marked with them), and the memory's index. [coordinator]: the plan manager's session.
 */
fun projectJson(path: String, plan: Plan, project: ProjectSnapshot, threads: List<ThreadView>, coordinator: String?, notes: List<ProjectNote>, memoryDir: Path, zone: ZoneId): String {
    val tasks = plan.tasks()
    val started = threads.map { it.record.task }.toSet()
    val open = tasks.filterNot { it.status.closed }.map { it.id }.toSet()
    val settings = project.project
    return GSON.toJson(
        linkedMapOf(
            "plan" to path,
            "coordinator" to coordinator,
            "paused" to settings.paused,
            "settings" to present(
                "start" to settings.start.label, "maxThreads" to settings.maxThreads, "base" to settings.base, "model" to settings.model, "effort" to settings.effort,
                "permissionMode" to settings.permissionMode, "addDirs" to settings.addDirs.ifEmpty { null }, "disabledMcpServers" to settings.disabledMcpServers.ifEmpty { null },
            ),
            "working" to threads.count { it.state.works },
            "undeliveredReports" to project.waiting,
            "threads" to threads.map { view ->
                val report = project.reports[view.record.task]
                present(
                    "task" to view.record.task,
                    "taskStatus" to tasks.firstOrNull { it.id == view.record.task }?.status?.label,
                    "state" to view.state.label,
                    "group" to view.state.group.label,
                    "problem" to view.problem,
                    "running" to (view.live != null),
                    "name" to view.record.name,
                    "session" to view.record.session,
                    "job" to view.record.job,
                    "cwd" to view.record.cwd.toString(),
                    "branch" to view.record.branch,
                    "base" to view.record.base,
                    "started" to view.record.started.atZone(zone).toOffsetDateTime().toString(),
                    "stopped" to true.takeIf { view.record.stopped },
                    "report" to report?.let { present("kind" to it.kind.label, "at" to it.at.atZone(zone).toOffsetDateTime().toString(), "text" to head(it.text)) },
                )
            },
            "suggested" to tasks.filter { it.status == PlanStatus.PENDING && it.id !in started }
                .map { task -> present("task" to task.id, "title" to task.title, "waitsFor" to task.dependsOn.filter { it in open }.ifEmpty { null }) },
            "memoryDir" to memoryDir.toString(),
            "memory" to notes.map { linkedMapOf("name" to it.name, "description" to it.description) },
        ),
    )
}

fun projectCreatedJson(plan: String, created: Boolean, coordinator: String?, role: String?): String = GSON.toJson(
    present("plan" to plan, "created" to created, "coordinator" to coordinator, "role" to role),
)

fun threadStartedJson(thread: ThreadRecord): String = GSON.toJson(
    present("task" to thread.task, "name" to thread.name, "job" to thread.job, "session" to thread.session, "cwd" to thread.cwd.toString(), "branch" to thread.branch, "base" to thread.base),
)

private fun head(text: String) = if (text.length <= REPORT_HEAD) text else text.take(REPORT_HEAD) + "…"

/** [entries] without those that are null. */
private fun present(vararg entries: Pair<String, Any?>): Map<String, Any?> = entries.filter { it.second != null }.toMap(LinkedHashMap())
