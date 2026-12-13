package dev.myair.dashboard

import dev.myair.claude.SessionStatus
import dev.myair.folders.Folder
import dev.myair.folders.PlanStatus
import dev.myair.folders.SessionFolders
import dev.myair.review.RunStatus
import dev.myair.review.runStatus
import dev.myair.schedule.RunRecord
import dev.myair.schedule.RunState
import dev.myair.schedule.Schedule
import dev.myair.schedule.ScheduledTask
import dev.myair.schedule.ui.scheduleText
import dev.myair.store.BranchReview
import dev.myair.store.FindingState
import dev.myair.store.Severity
import java.nio.file.Path

/** Plans holding at least one task in WAITING or BLOCKED status, sorted by blocked then waiting count descending. */
fun planAttentionsOf(folders: SessionFolders): List<PlanAttention> =
    folders.all()
        .mapNotNull { folder ->
            val plan = folder.plan ?: return@mapNotNull null
            if (plan.settled) return@mapNotNull null
            val tasks = plan.tasks().filter { it.status == PlanStatus.WAITING || it.status == PlanStatus.BLOCKED }
            if (tasks.isEmpty()) return@mapNotNull null
            val waiting = tasks.count { it.status == PlanStatus.WAITING }
            val blocked = tasks.count { it.status == PlanStatus.BLOCKED }
            PlanAttention(
                folderId = folder.id,
                name = folder.name,
                path = folders.pathOf(folder.id),
                project = folderProjectName(folder, folders),
                description = plan.description,
                waitingCount = waiting,
                blockedCount = blocked,
                tasks = tasks,
            )
        }
        .sortedWith(
            compareByDescending<PlanAttention> { it.blockedCount }
                .thenByDescending { it.waitingCount }
                .thenBy { it.name.lowercase() },
        )
        .toList()

private fun folderProjectName(folder: Folder, folders: SessionFolders): String? {
    val ancestry = folders.ancestry(folder.id)
    val boundDir = ancestry.lastOrNull { it.dirs.isNotEmpty() }?.dirs?.firstOrNull()
        ?: folder.startDir
        ?: folders.startFolder(folder.id)?.startDir
        ?: return null
    return projectName(Path.of(boundDir))
}

/**
 * Review folders with standing blocker findings, active/waiting reviewer runs, or a broken `review.json` that must stay visible.
 */
fun reviewAttentionsOf(
    folders: SessionFolders,
    reviews: Map<String, Result<BranchReview>>,
    liveJobs: Map<String, SessionStatus>,
): List<ReviewAttention> =
    reviews.entries.mapNotNull { (folderId, res) ->
        val folder = folders.find(folderId)
        val folderName = folder?.name ?: folderId
        val fallbackProject = folder?.let { folderProjectName(it, folders) }
        res.fold(
            onSuccess = { review ->
                val standingBlockers = review.findings.filter {
                    it.severity == Severity.blocker && (it.state == FindingState.open || it.state == FindingState.accepted)
                }
                val runStatuses = review.runs.map { it to runStatus(it, liveJobs) }
                val activeRuns = runStatuses.filter { (_, st) -> st == RunStatus.running || st == RunStatus.waiting }
                if (standingBlockers.isEmpty() && activeRuns.isEmpty()) return@mapNotNull null
                val project = review.manager?.project?.let(::projectName)
                    ?: fallbackProject
                    ?: projectName(review.dir)
                ReviewAttention(
                    folderId = folderId,
                    name = folderName,
                    branch = review.branch,
                    base = review.base,
                    project = project,
                    blockerCount = standingBlockers.size,
                    blockerSummaries = standingBlockers.map { "${it.id} ${it.file}:${it.line} — ${it.reports.last().summary}" },
                    activeRunCount = activeRuns.size,
                    runStatuses = runStatuses.map { (r, st) -> "${r.reviewer}: ${st.text}" },
                )
            },
            onFailure = { err ->
                ReviewAttention(
                    folderId = folderId,
                    name = folderName,
                    branch = "(unreadable review)",
                    base = "",
                    project = fallbackProject,
                    blockerCount = 0,
                    blockerSummaries = emptyList(),
                    activeRunCount = 0,
                    runStatuses = emptyList(),
                    error = err.message ?: err.toString(),
                )
            },
        )
    }.sortedWith(
        compareByDescending<ReviewAttention> { it.error != null }
            .thenByDescending { it.blockerCount }
            .thenByDescending { it.activeRunCount }
            .thenBy { it.name.lowercase() },
    )

/**
 * Scheduled tasks whose latest non-skipped run failed or whose latest run is unread.
 */
fun scheduledAlertsOf(
    tasks: List<ScheduledTask>,
    runsByTask: Map<String, List<RunRecord>>,
    unread: Set<String>,
    scheduleFormatter: (Schedule) -> String = ::scheduleText,
): List<ScheduledAlert> =
    tasks.mapNotNull { task ->
        val runs = runsByTask[task.id].orEmpty().sortedByDescending { it.startedAt }
        val decisive = runs.firstOrNull { it.state != RunState.SKIPPED }
        val latest = runs.firstOrNull()
        val failed = decisive?.state == RunState.FAILED
        val unreadSession = latest?.session?.takeIf { it in unread } ?: decisive?.session?.takeIf { it in unread }
        val isUnread = unreadSession != null
        if (!failed && !isUnread) return@mapNotNull null
        val directory = task.preset.project?.let(Path::of)
        ScheduledAlert(
            taskId = task.id,
            name = task.name,
            schedule = scheduleFormatter(task.schedule),
            directory = directory,
            project = directory?.let(::projectName),
            sessionId = unreadSession ?: decisive?.session ?: latest?.session,
            failed = failed,
            unread = isUnread,
            error = if (failed) decisive?.error else null,
            timestamp = decisive?.startedAt ?: latest?.startedAt ?: task.since,
        )
    }.sortedWith(
        compareByDescending<ScheduledAlert> { it.failed }
            .thenByDescending { it.timestamp },
    )
