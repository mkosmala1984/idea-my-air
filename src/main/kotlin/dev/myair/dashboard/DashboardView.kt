package dev.myair.dashboard

import dev.myair.actions.WorktreeLosses
import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import dev.myair.claude.queryWords
import dev.myair.folders.PlanStatus
import dev.myair.folders.PlanTask
import dev.myair.folders.SessionFolders
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

/** The three task-focused lenses of the Dispatch Deck. */
enum class Lens { PULSE, OPEN_WORK, CLEANUP }

/** Signal filter choices in the Open Work lens. */
enum class SignalFilter(val label: String) {
    ALL("All"),
    UNCOMMITTED("Uncommitted"),
    UNPUSHED("Unpushed"),
    ASKS("Asks"),
    PLAN_TASK("Plan task"),
    HAIKU_OPEN("Haiku: open"),
}

/** Sort modes in the Open Work lens. */
enum class OpenSort(val label: String) {
    URGENT_FIRST("Urgent first"),
    NEWEST_FIRST("Newest first"),
}

/** Active filters and sorting across the dashboard. */
data class DashboardFilters(
    val days: Int? = 14,
    val project: String? = null,
    val signal: SignalFilter = SignalFilter.ALL,
    val query: String = "",
    val sort: OpenSort = OpenSort.URGENT_FIRST,
)

/** Unfiltered workspace-wide counters shown in the top Flight Strip. */
data class FlightCounts(
    val needsInput: Int,
    val unread: Int,
    val working: Int,
    val detached: Int,
    val reviewBlockers: Int,
    val waitingPlanTasks: Int,
    val failedScheduled: Int,
    val readyToClean: Int,
    val gitChecking: Int,
)

/** A live or unread session surfaced in Pulse. */
data class PulseSession(
    val session: ClaudeSession,
    val status: SessionStatus?,
    val unread: Boolean,
    val waitingFor: String?,
    val since: Instant?,
    val detached: Boolean,
    val detachedSince: Instant?,
)

/** A plan folder that has at least one task in WAITING or BLOCKED status. */
data class PlanAttention(
    val folderId: String,
    val name: String,
    val path: String,
    val project: String?,
    val description: String?,
    val waitingCount: Int,
    val blockedCount: Int,
    val tasks: List<PlanTask>,
)

/** A branch review with standing blockers or active/waiting reviewer runs. */
data class ReviewAttention(
    val folderId: String,
    val name: String,
    val branch: String,
    val base: String,
    val project: String?,
    val blockerCount: Int,
    val blockerSummaries: List<String>,
    val activeRunCount: Int,
    val runStatuses: List<String>,
    val error: String? = null,
)

/** A scheduled task whose latest decisive run failed or whose latest run session is unread. */
data class ScheduledAlert(
    val taskId: String,
    val name: String,
    val schedule: String,
    val directory: Path?,
    val project: String?,
    val sessionId: String?,
    val failed: Boolean,
    val unread: Boolean,
    val error: String?,
    val timestamp: Instant,
)

/** Lens 1 — Pulse: live interruptions, working/detached processes, and cross-surface alerts. */
data class PulseModel(
    val needsYou: List<PulseSession>,
    val working: List<PulseSession>,
    val plansAttention: List<PlanAttention>,
    val reviewsAttention: List<ReviewAttention>,
    val scheduledAlerts: List<ScheduledAlert>,
) {
    val isEmpty: Boolean
        get() = needsYou.isEmpty() && working.isEmpty() && plansAttention.isEmpty() &&
            reviewsAttention.isEmpty() && scheduledAlerts.isEmpty()

    val needsAttention: Boolean
        get() = needsYou.isNotEmpty() || plansAttention.isNotEmpty() ||
            reviewsAttention.isNotEmpty() || scheduledAlerts.isNotEmpty()

    val count: Int
        get() = needsYou.size + working.size + plansAttention.size + reviewsAttention.size + scheduledAlerts.size
}

/** Lens 2 — Open Work: filtered, sorted, area-grouped sessions with open work. */
data class OpenWorkModel(
    val areas: List<Area>,
    val totalBeforeFilter: Int,
) {
    val totalShown: Int get() = areas.sumOf { it.rows.size }
}

/** Whether a linked worktree associated with a session is eligible for safe removal. */
sealed interface WorktreeEligibility {
    data object Eligible : WorktreeEligibility
    data class Ineligible(val reason: String) : WorktreeEligibility
}

/** Linked worktree metadata paired with a cleanup row. */
data class WorktreeStatus(
    val path: Path,
    val branch: String?,
    val mainRoot: Path,
    val eligibility: WorktreeEligibility,
)

/**
 * A linked worktree on disk with no active or unsettled session using it. [losses]: what only it holds, null when git
 * could not tell, as [problem] says then.
 */
data class OrphanedWorktree(
    val mainRoot: Path,
    val path: Path,
    val branch: String?,
    val losses: WorktreeLosses?,
    val locked: Boolean,
    val problem: String? = null,
) {
    /** Whether removing it destroys nothing. */
    val clean: Boolean get() = losses?.isEmpty == true
    val removable: Boolean get() = clean && !locked

    /** Whether it can be removed once the user agreed to lose what only it holds. */
    val discardable: Boolean get() = losses != null && !clean && !locked
}

/** A session row in Cleanup paired with its linked worktree status, if any. */
data class CleanupRow(
    val row: Row,
    val worktree: WorktreeStatus? = null,
)

/** Lens 3 — Cleanup: merged, Haiku-done, stale sessions, and orphaned worktrees. */
data class CleanupModel(
    val merged: List<CleanupRow>,
    val haikuDone: List<CleanupRow>,
    val stale: List<CleanupRow>,
    val orphanedWorktrees: List<OrphanedWorktree> = emptyList(),
) {
    val cleanableSessionCount: Int get() = merged.size + haikuDone.size + stale.size
    val totalCount: Int get() = cleanableSessionCount + orphanedWorktrees.size
}

/** Full pure view model of the Dispatch Deck dashboard. */
data class DispatchDeck(
    val flights: FlightCounts,
    val pulse: PulseModel,
    val openWork: OpenWorkModel,
    val cleanup: CleanupModel,
    val checking: List<Row>,
    val projects: List<String>,
    val gitTotal: Int,
    val gitPending: Int,
)

/** Prioritized semantic pills capped for a list row, plus overflow count and pending indicator. */
data class PillCap(val shown: List<Chip>, val overflow: Int, val pending: Boolean)

/** Short folder name used for project filtering and badges. */
fun projectName(project: Path): String = project.fileName?.toString() ?: project.toString()

/** Returns the default lens on tab open: Pulse whenever anything needs attention, otherwise [lastUsed] (or Pulse). */
fun defaultLens(pulse: PulseModel, lastUsed: Lens?): Lens =
    if (pulse.needsAttention || lastUsed == null) Lens.PULSE else lastUsed

/** Prioritizes semantic pills and caps them to [max], keeping [Chip.Pending] separate as a subtle status dot. */
fun cappedPills(chips: List<Chip>, max: Int = 3): PillCap {
    val pending = chips.any { it is Chip.Pending }
    val semantic = chips.filter { it !is Chip.Pending }.sortedBy(::pillPriority)
    val shown = semantic.take(max)
    return PillCap(shown, (semantic.size - shown.size).coerceAtLeast(0), pending)
}

private fun pillPriority(chip: Chip): Int = when (chip) {
    Chip.Uncommitted -> 0
    Chip.Asks -> 1
    is Chip.PlanTask -> when (chip.status) {
        PlanStatus.BLOCKED, PlanStatus.WAITING -> 2
        else -> 3
    }
    Chip.Unpushed -> 4
    is Chip.Merged -> 5
    is Chip.GitError -> 6
    is Chip.Verdict -> when (chip.verdict) {
        Verdict.OPEN -> 7
        Verdict.UNCLEAR -> 8
        Verdict.DONE -> 9
    }
    is Chip.BriefTasks -> 10
    is Chip.AnalysisFailed -> 11
    Chip.Pending -> 12
}

/** Weighted urgency score for [OpenSort.URGENT_FIRST]: Uncommitted > Asks > PlanTask(WAITING/BLOCKED) > Unpushed > BriefTasks > Haiku OPEN. */
fun urgencyScore(row: Row): Int {
    var score = 0
    for (chip in row.chips) {
        score += when (chip) {
            Chip.Uncommitted -> 64
            Chip.Asks -> 32
            is Chip.PlanTask -> if (chip.status == PlanStatus.WAITING || chip.status == PlanStatus.BLOCKED) 16 else 12
            Chip.Unpushed -> 8
            is Chip.GitError -> 6
            is Chip.BriefTasks -> 4
            is Chip.Verdict -> when (chip.verdict) {
                Verdict.OPEN -> 2
                Verdict.UNCLEAR -> 1
                Verdict.DONE -> 0
            }
            is Chip.Merged, Chip.Pending, is Chip.AnalysisFailed -> 0
        }
    }
    return score
}

private fun Row.hasOpenSignal(): Boolean = chips.any {
    it is Chip.BriefTasks || it is Chip.PlanTask || it is Chip.Asks ||
        it is Chip.Unpushed || it is Chip.Uncommitted || it is Chip.GitError
}

private fun Row.verdict(): Verdict? = (analysis as? RowAnalysis.Current)?.verdict

/** Filters, sorts, and groups [rows] into areas for the Open Work lens. */
fun filterOpenWork(rows: List<Row>, folders: SessionFolders, filters: DashboardFilters, now: Instant): List<Area> {
    val since = filters.days?.let { now - Duration.ofDays(it.toLong()) }
    val words = queryWords(filters.query)
    val filtered = rows.asSequence()
        .filter { since == null || it.session.lastMessage > since }
        .filter { filters.project == null || projectName(it.session.project) == filters.project }
        .filter { row ->
            when (filters.signal) {
                SignalFilter.ALL -> true
                SignalFilter.UNCOMMITTED -> row.chips.any { it is Chip.Uncommitted }
                SignalFilter.UNPUSHED -> row.chips.any { it is Chip.Unpushed }
                SignalFilter.ASKS -> row.chips.any { it is Chip.Asks }
                SignalFilter.PLAN_TASK -> row.chips.any { it is Chip.PlanTask }
                SignalFilter.HAIKU_OPEN -> row.verdict() == Verdict.OPEN
            }
        }
        .filter { row ->
            if (words.isEmpty()) true
            else {
                val area = areaOf(row.session, folders)
                val proj = projectName(row.session.project)
                val left = (row.analysis as? RowAnalysis.Current)?.left
                val fields = listOfNotNull(row.session.title, area, proj, row.session.lastBranch, row.session.brief?.goal, left)
                words.all { word -> fields.any { it.contains(word, ignoreCase = true) } }
            }
        }
        .toList()

    val sorted = when (filters.sort) {
        OpenSort.URGENT_FIRST -> filtered.sortedWith(
            compareByDescending<Row> { urgencyScore(it) }.thenByDescending { it.session.lastMessage },
        )
        OpenSort.NEWEST_FIRST -> filtered.sortedByDescending { it.session.lastMessage }
    }
    return sorted.groupBy { areaOf(it.session, folders) }.map { (name, grouped) -> Area(name, grouped) }
}

/** Visible non-merged rows without a current analysis and with an on-disk transcript for batch Haiku analysis. */
fun analysisCandidates(rows: List<Row>): List<ClaudeSession> =
    rows.filter { row ->
        row.chips.none { it is Chip.Merged } &&
            row.analysis !is RowAnalysis.Current &&
            row.session.transcript != null
    }.map { it.session }

/** Whether single-session Haiku analysis can run on [session]. */
fun canAnalyzeSingle(session: ClaudeSession): Boolean = session.transcript != null

/** Builds the complete pure [DispatchDeck] from unfiltered workspace inputs and active [filters]. */
fun dispatchDeckOf(
    sessions: List<ClaudeSession>,
    live: Map<String, LiveSession>,
    settled: Set<String>,
    unread: Set<String>,
    folders: SessionFolders,
    git: Map<String, Result<SessionGit>>,
    analyses: Map<String, Analysis>,
    failures: Map<String, String>,
    filters: DashboardFilters,
    now: Instant,
    detachedTimes: Map<String, Instant> = emptyMap(),
    plansAttention: List<PlanAttention> = emptyList(),
    reviewsAttention: List<ReviewAttention> = emptyList(),
    scheduledAlerts: List<ScheduledAlert> = emptyList(),
    orphanedWorktrees: List<OrphanedWorktree> = emptyList(),
    worktreeStatuses: Map<String, WorktreeStatus> = emptyMap(),
): DispatchDeck {
    val shown = sessions.filter { it.id !in settled && !folders.inSettledPlan(it) }
    val projects = shown.map { projectName(it.project) }.distinct().sorted()

    fun pulseItem(session: ClaudeSession): PulseSession {
        val entry = live[session.id]
        val detachedSince = detachedTimes[session.id]
        return PulseSession(
            session = session,
            status = entry?.status,
            unread = session.id in unread,
            waitingFor = entry?.waitingFor,
            since = entry?.since,
            detached = detachedSince != null,
            detachedSince = detachedSince,
        )
    }

    val needsInputAll = shown
        .filter { live[it.id]?.status == SessionStatus.NEEDS_INPUT }
        .map(::pulseItem)
        .sortedWith(compareBy<PulseSession, Instant?>(nullsLast()) { it.since }.thenByDescending { it.session.lastMessage })

    val unreadIdleAll = shown
        .filter { s ->
            val status = live[s.id]?.status
            s.id in unread && status != SessionStatus.NEEDS_INPUT && status != SessionStatus.WORKING
        }
        .map(::pulseItem)
        .sortedByDescending { it.session.lastMessage }

    val needsYouAll = needsInputAll + unreadIdleAll

    val workingAll = shown
        .filter { s ->
            val status = live[s.id]?.status
            status == SessionStatus.WORKING || (s.id in detachedTimes && status != SessionStatus.NEEDS_INPUT && s.id !in unread)
        }
        .map(::pulseItem)
        .sortedWith(compareByDescending<PulseSession> { it.status == SessionStatus.WORKING }.thenByDescending { it.session.lastMessage })

    val pulseIds = (needsYouAll + workingAll).mapTo(HashSet()) { it.session.id }
    val nonPulse = shown.filter { it.id !in pulseIds }

    val openWorkAll = ArrayList<Row>()
    val checkingAll = ArrayList<Row>()
    val mergedAll = ArrayList<CleanupRow>()
    val haikuDoneAll = ArrayList<CleanupRow>()
    val staleAll = ArrayList<CleanupRow>()

    for (session in nonPulse) {
        val gitResult = git[session.id]
        val chips = chips(session, folders, gitResult)
        val analysis = analyses[session.id]?.takeIf { it.lastMessage == session.lastMessage }
        val row = when {
            analysis != null -> Row(session, chips + Chip.Verdict(analysis.verdict), RowAnalysis.Current(analysis.verdict, analysis.left))
            session.id in failures -> failures.getValue(session.id).let { Row(session, chips + Chip.AnalysisFailed(it), RowAnalysis.Failed(it)) }
            else -> Row(session, chips)
        }
        if (gitResult == null) {
            if (row.hasOpenSignal() || row.verdict() == Verdict.OPEN || row.verdict() == Verdict.UNCLEAR) {
                openWorkAll += row
            } else {
                checkingAll += row
            }
        } else if (gitResult.isSuccess) {
            val facts = gitResult.getOrThrow()
            val merged = facts.fate?.merged
            val unpushed = facts.fate?.unpushed ?: 0
            val verdict = row.verdict()
            val wt = worktreeStatuses[session.id]
            when {
                merged != null && !facts.uncommitted -> mergedAll += CleanupRow(row, wt)
                merged == null && verdict == Verdict.DONE && !facts.uncommitted && unpushed == 0 -> haikuDoneAll += CleanupRow(row, wt)
                merged == null && !row.hasOpenSignal() && verdict != Verdict.OPEN && verdict != Verdict.UNCLEAR && verdict != Verdict.DONE ->
                    staleAll += CleanupRow(row, wt)
                else -> openWorkAll += row
            }
        } else {
            openWorkAll += row
        }
    }

    val flights = FlightCounts(
        needsInput = needsInputAll.size,
        unread = unreadIdleAll.size,
        working = workingAll.count { it.status == SessionStatus.WORKING },
        detached = detachedTimes.keys.count { it !in settled },
        reviewBlockers = reviewsAttention.sumOf { it.blockerCount },
        waitingPlanTasks = plansAttention.sumOf { it.waitingCount + it.blockedCount },
        failedScheduled = scheduledAlerts.count { it.failed },
        readyToClean = mergedAll.size + haikuDoneAll.size + staleAll.size,
        gitChecking = nonPulse.count { it.id !in git },
    )

    fun matchesProject(p: String?): Boolean = filters.project == null || p == filters.project

    val filteredPulse = PulseModel(
        needsYou = needsYouAll.filter { matchesProject(projectName(it.session.project)) },
        working = workingAll.filter { matchesProject(projectName(it.session.project)) },
        plansAttention = plansAttention.filter { matchesProject(it.project) },
        reviewsAttention = reviewsAttention.filter { matchesProject(it.project) },
        scheduledAlerts = scheduledAlerts.filter { matchesProject(it.project) },
    )

    val openBeforeFilter = openWorkAll.count { matchesProject(projectName(it.session.project)) }
    val openAreas = filterOpenWork(openWorkAll, folders, filters, now)

    val filteredCleanup = CleanupModel(
        merged = mergedAll.filter { matchesProject(projectName(it.row.session.project)) },
        haikuDone = haikuDoneAll.filter { matchesProject(projectName(it.row.session.project)) },
        stale = staleAll.filter { matchesProject(projectName(it.row.session.project)) },
        orphanedWorktrees = orphanedWorktrees.filter { matchesProject(projectName(it.mainRoot)) },
    )

    return DispatchDeck(
        flights = flights,
        pulse = filteredPulse,
        openWork = OpenWorkModel(openAreas, openBeforeFilter),
        cleanup = filteredCleanup,
        checking = checkingAll.filter { matchesProject(projectName(it.session.project)) },
        projects = projects,
        gitTotal = nonPulse.size,
        gitPending = flights.gitChecking,
    )
}
