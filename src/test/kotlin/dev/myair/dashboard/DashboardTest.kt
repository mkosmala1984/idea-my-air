package dev.myair.dashboard

import dev.myair.actions.BranchFate
import dev.myair.claude.Brief
import dev.myair.claude.BriefTask
import dev.myair.claude.ClaudeSession
import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import dev.myair.claude.SessionUsage
import dev.myair.claude.TaskStatus
import dev.myair.folders.Folder
import dev.myair.folders.Plan
import dev.myair.folders.PlanStatus
import dev.myair.folders.PlanTask
import dev.myair.folders.Milestone
import dev.myair.folders.SessionFolders
import dev.myair.schedule.RunRecord
import dev.myair.schedule.RunState
import dev.myair.schedule.Schedule
import dev.myair.schedule.ScheduledTask
import dev.myair.store.BranchReview
import dev.myair.store.Finding
import dev.myair.store.FindingState
import dev.myair.store.PlanManager
import dev.myair.store.Preset
import dev.myair.store.Report
import dev.myair.store.Run
import dev.myair.store.Severity
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DashboardTest {
    private val now = Instant.parse("2026-11-13T10:00:00Z")

    private fun session(
        id: String,
        daysAgo: Long,
        brief: Brief? = null,
        asks: Boolean = false,
        project: Path = Path.of("/work/proj"),
        branch: String? = null,
        transcript: Path? = Path.of("/tmp/$id.jsonl"),
    ) = ClaudeSession(
        id, project, "title $id", now - Duration.ofDays(daysAgo),
        emptyList(), emptyList(), brief = brief, project = project, lastBranch = branch, asks = asks, transcript = transcript,
    )

    private fun live(status: SessionStatus, since: Instant = Instant.EPOCH, waitingFor: String? = null) =
        LiveSession(1, "cli", status, waitingFor, since, Path.of("/work/proj"), Instant.EPOCH)

    private val clean = Result.success(SessionGit(false, null))

    @Test
    fun `sessions split into now, unfinished by signal and finished, merged work ending all but uncommitted files`() {
        val halfDone = Brief("goal", listOf(BriefTask("a", TaskStatus.COMPLETED), BriefTask("b", TaskStatus.PENDING)))
        val sessions = listOf(
            session("working", 0), session("waiting", 0), session("settled", 1, asks = true),
            session("brief", 3, halfDone), session("asks", 4, asks = true), session("merged", 5, halfDone),
            session("mergedDirty", 6), session("unknown", 7), session("done", 8),
        )
        val merged = BranchFate(0, BranchFate.Merged("abc", 117))
        val git = mapOf(
            "brief" to clean, "asks" to clean, "done" to clean,
            "merged" to Result.success(SessionGit(false, merged)),
            "mergedDirty" to Result.success(SessionGit(true, merged)),
        )
        val live = mapOf("working" to live(SessionStatus.WORKING), "waiting" to live(SessionStatus.NEEDS_INPUT))
        val board = dashboardOf(sessions, live, setOf("settled"), emptySet(), SessionFolders(), git, emptyMap(), emptyMap(), now)

        assertEquals(listOf("waiting", "working"), board.now.map { it.id })
        val unfinished = board.unfinished.single()
        assertEquals("proj", unfinished.name)
        assertEquals(
            mapOf(
                "brief" to listOf("brief 1/2"), "asks" to listOf("asks"),
                "mergedDirty" to listOf("uncommitted", "PR #117"),
            ),
            unfinished.rows.associate { row -> row.session.id to row.chips.map(::chipText) },
        )
        // Git still being read may yet show the branch merged, so the session is neither unfinished nor finished yet.
        assertEquals(listOf("unknown"), board.checking.map { it.session.id })
        assertEquals(listOf("merged", "done"), board.finished.map { it.session.id })
        assertEquals(2 to 6, board.recent to board.older)
    }

    private fun board(sessions: List<ClaudeSession>, git: Map<String, Result<SessionGit>>, analyses: Map<String, Analysis> = emptyMap(), failures: Map<String, String> = emptyMap()) =
        dashboardOf(sessions, emptyMap(), emptySet(), emptySet(), SessionFolders(), git, analyses, failures, now)

    @Test
    fun `an analysis of an older last message is not shown`() {
        val s = session("s", 3, asks = true)
        val stale = Analysis(s.lastMessage - Duration.ofHours(1), Verdict.OPEN, "tests", now)
        val row = board(listOf(s), mapOf("s" to clean), mapOf("s" to stale)).unfinished.single().rows.single()
        assertEquals(RowAnalysis.None, row.analysis)
        assertEquals(listOf("asks"), row.chips.map(::chipText))
    }

    @Test
    fun `a current analysis adds its verdict chip and does not keep a session unfinished`() {
        val s = session("s", 3)
        val board = board(listOf(s), mapOf("s" to clean), mapOf("s" to Analysis(s.lastMessage, Verdict.OPEN, "tests", now)))
        val row = board.finished.single()
        assertEquals(RowAnalysis.Current(Verdict.OPEN, "tests"), row.analysis)
        assertEquals(listOf("open"), row.chips.map(::chipText))
    }

    @Test
    fun `a failed analysis shows until the next result`() {
        val s = session("s", 3)
        val row = board(listOf(s), mapOf("s" to clean), failures = mapOf("s" to "Not logged in")).finished.single()
        assertEquals(RowAnalysis.Failed("Not logged in"), row.analysis)
        assertEquals(listOf("analysis failed"), row.chips.map(::chipText))
    }

    @Test
    fun `candidates leave out merged, current and too old sessions, not those whose git is still being read`() {
        val current = session("current", 3, asks = true)
        val sessions = listOf(current, session("fresh", 3, asks = true), session("old", 20), session("merged", 2), session("pending", 1), session("failed", 4))
        val git = mapOf(
            "current" to clean, "fresh" to clean, "old" to clean, "failed" to clean,
            "merged" to Result.success(SessionGit(false, BranchFate(0, BranchFate.Merged("abc", 1)))),
        )
        val b = board(sessions, git, mapOf("current" to Analysis(current.lastMessage, Verdict.OPEN, "x", now)), mapOf("failed" to "boom"))
        assertEquals(listOf("pending", "fresh", "failed"), analysisCandidates(b, 14, now).map { it.id })
        assertEquals(listOf("pending", "fresh", "failed", "old"), analysisCandidates(b, null, now).map { it.id })
    }

    @Test
    fun `dispatch deck partitions sessions into Pulse, Open Work, and Cleanup while FlightCounts stay unfiltered`() {
        val alpha = Path.of("/work/alpha")
        val beta = Path.of("/work/beta")
        val halfDone = Brief("auth goal", listOf(BriefTask("step 1", TaskStatus.COMPLETED), BriefTask("step 2", TaskStatus.PENDING)))
        val sessions = listOf(
            session("waitLong", 0, project = alpha),
            session("waitShort", 0, project = beta),
            session("unreadOld", 1, project = alpha),
            session("unreadNew", 0, project = beta),
            session("workDetached", 0, project = alpha),
            session("idleDetached", 0, project = beta),
            session("settled", 1, asks = true, project = alpha),
            session("openAsks", 2, asks = true, project = alpha, branch = "feat/asks"),
            session("haikuOpenOnly", 3, project = beta),
            session("mergedClean", 4, halfDone, project = alpha),
            session("mergedDirty", 4, project = alpha),
            session("haikuDoneClean", 5, halfDone, project = alpha),
            session("haikuDoneUnpushed", 5, project = alpha),
            session("staleClean", 6, project = beta),
            session("checkingNoSignal", 7, project = alpha),
        )
        val merged = BranchFate(0, BranchFate.Merged("sha", 42))
        val unpushed = BranchFate(2, null)
        val git = mapOf(
            "openAsks" to clean,
            "haikuOpenOnly" to clean,
            "mergedClean" to Result.success(SessionGit(false, merged)),
            "mergedDirty" to Result.success(SessionGit(true, merged)),
            "haikuDoneClean" to clean,
            "haikuDoneUnpushed" to Result.success(SessionGit(false, unpushed)),
            "staleClean" to clean,
        )
        val live = mapOf(
            "waitLong" to live(SessionStatus.NEEDS_INPUT, since = now - Duration.ofMinutes(15), waitingFor = "permission"),
            "waitShort" to live(SessionStatus.NEEDS_INPUT, since = now - Duration.ofMinutes(3), waitingFor = "question"),
            "workDetached" to live(SessionStatus.WORKING),
            "idleDetached" to live(SessionStatus.IDLE),
        )
        val analyses = mapOf(
            "haikuOpenOnly" to Analysis(sessions.first { it.id == "haikuOpenOnly" }.lastMessage, Verdict.OPEN, "add integration test", now),
            "haikuDoneClean" to Analysis(sessions.first { it.id == "haikuDoneClean" }.lastMessage, Verdict.DONE, "", now),
            "haikuDoneUnpushed" to Analysis(sessions.first { it.id == "haikuDoneUnpushed" }.lastMessage, Verdict.DONE, "", now),
        )
        val detached = mapOf(
            "workDetached" to now - Duration.ofSeconds(20),
            "idleDetached" to now - Duration.ofSeconds(40),
        )
        val deck = dispatchDeckOf(
            sessions = sessions,
            live = live,
            settled = setOf("settled"),
            unread = setOf("unreadOld", "unreadNew"),
            folders = SessionFolders(),
            git = git,
            analyses = analyses,
            failures = emptyMap(),
            filters = DashboardFilters(days = 14, project = "alpha"),
            now = now,
            detachedTimes = detached,
        )

        // FlightCounts stay unfiltered (include both alpha and beta).
        assertEquals(2, deck.flights.needsInput)
        assertEquals(2, deck.flights.unread)
        assertEquals(1, deck.flights.working)
        assertEquals(2, deck.flights.detached)
        assertEquals(3, deck.flights.readyToClean) // mergedClean + haikuDoneClean + staleClean
        assertEquals(1, deck.flights.gitChecking) // checkingNoSignal

        // Unfiltered Pulse order check (re-run with project = null).
        val unfiltered = dispatchDeckOf(
            sessions, live, setOf("settled"), setOf("unreadOld", "unreadNew"), SessionFolders(),
            git, analyses, emptyMap(), DashboardFilters(days = 14, project = null), now, detached,
        )
        assertEquals(listOf("waitLong", "waitShort", "unreadNew", "unreadOld"), unfiltered.pulse.needsYou.map { it.session.id })
        assertEquals("permission", unfiltered.pulse.needsYou.first().waitingFor)
        assertEquals(listOf("workDetached", "idleDetached"), unfiltered.pulse.working.map { it.session.id })
        assertTrue(unfiltered.pulse.working.first().detached)

        // Cleanup strict rules: haikuDoneUnpushed stays in Open Work; haikuDoneClean moves to Cleanup.
        assertEquals(listOf("mergedClean"), unfiltered.cleanup.merged.map { it.row.session.id })
        assertEquals(listOf("haikuDoneClean"), unfiltered.cleanup.haikuDone.map { it.row.session.id })
        assertEquals(listOf("staleClean"), unfiltered.cleanup.stale.map { it.row.session.id })

        val openIds = unfiltered.openWork.areas.flatMap { it.rows }.map { it.session.id }.toSet()
        assertEquals(setOf("openAsks", "haikuOpenOnly", "mergedDirty", "haikuDoneUnpushed"), openIds)
        assertEquals(listOf("checkingNoSignal"), unfiltered.checking.map { it.session.id })
        assertEquals(listOf("alpha", "beta"), deck.projects)
    }

    @Test
    fun `open work filters by days, signal, project, query, and sorts urgent first vs newest first`() {
        val alpha = Path.of("/work/alpha")
        val beta = Path.of("/work/beta")
        val taskFolder = Folder(
            id = "plan-1", name = "Auth Plan",
            plan = Plan(milestones = listOf(Milestone("M1", "M1", tasks = listOf(PlanTask("T1", "Gate", PlanStatus.WAITING))))),
        )
        val folders = SessionFolders(listOf(taskFolder), nextId = 2)
        val briefPlan = Brief("ship auth", listOf(BriefTask("todo", TaskStatus.PENDING)), planTask = "T1")
        val sessions = listOf(
            session("oldDirty", 20, project = alpha),
            session("dirtyNewer", 1, project = alpha),
            session("dirtyOld", 10, project = alpha),
            session("asksMid", 2, asks = true, project = alpha, branch = "fix/login"),
            session("planWait", 3, brief = briefPlan, project = beta),
            session("unpushed", 4, project = beta),
            session("haikuOpen", 0, project = alpha),
        )
        val git = mapOf(
            "oldDirty" to Result.success(SessionGit(true, null)),
            "dirtyNewer" to Result.success(SessionGit(true, null)),
            "dirtyOld" to Result.success(SessionGit(true, null)),
            "asksMid" to clean,
            "planWait" to clean,
            "unpushed" to Result.success(SessionGit(false, BranchFate(3, null))),
            "haikuOpen" to clean,
        )
        val analyses = mapOf(
            "haikuOpen" to Analysis(sessions.last().lastMessage, Verdict.OPEN, "missing javadoc", now),
        )

        val urgent = dispatchDeckOf(
            sessions, emptyMap(), emptySet(), emptySet(), folders, git, analyses, emptyMap(),
            DashboardFilters(days = 14, sort = OpenSort.URGENT_FIRST), now,
        )
        assertEquals(listOf("alpha", "Auth Plan", "beta"), urgent.openWork.areas.map { it.name })
        assertEquals(
            listOf("dirtyNewer", "dirtyOld", "asksMid", "haikuOpen"),
            urgent.openWork.areas.first().rows.map { it.session.id },
        )
        assertEquals(listOf("planWait"), urgent.openWork.areas[1].rows.map { it.session.id })
        assertEquals(listOf("unpushed"), urgent.openWork.areas[2].rows.map { it.session.id })

        val newestAllDays = dispatchDeckOf(
            sessions, emptyMap(), emptySet(), emptySet(), folders, git, analyses, emptyMap(),
            DashboardFilters(days = null, sort = OpenSort.NEWEST_FIRST), now,
        )
        assertEquals(listOf("alpha", "Auth Plan", "beta"), newestAllDays.openWork.areas.map { it.name })
        assertEquals(
            listOf("haikuOpen", "dirtyNewer", "asksMid", "dirtyOld", "oldDirty"),
            newestAllDays.openWork.areas.first().rows.map { it.session.id },
        )

        val signalPlan = dispatchDeckOf(
            sessions, emptyMap(), emptySet(), emptySet(), folders, git, analyses, emptyMap(),
            DashboardFilters(days = null, signal = SignalFilter.PLAN_TASK), now,
        )
        assertEquals(listOf("planWait"), signalPlan.openWork.areas.flatMap { it.rows }.map { it.session.id })

        val signalHaiku = dispatchDeckOf(
            sessions, emptyMap(), emptySet(), emptySet(), folders, git, analyses, emptyMap(),
            DashboardFilters(days = null, signal = SignalFilter.HAIKU_OPEN), now,
        )
        assertEquals(listOf("haikuOpen"), signalHaiku.openWork.areas.flatMap { it.rows }.map { it.session.id })

        val queryAnalysis = dispatchDeckOf(
            sessions, emptyMap(), emptySet(), emptySet(), folders, git, analyses, emptyMap(),
            DashboardFilters(days = null, query = "JAVADOC"), now,
        )
        assertEquals(listOf("haikuOpen"), queryAnalysis.openWork.areas.flatMap { it.rows }.map { it.session.id })

        val queryBranch = dispatchDeckOf(
            sessions, emptyMap(), emptySet(), emptySet(), folders, git, analyses, emptyMap(),
            DashboardFilters(days = null, query = "fix/login alpha"), now,
        )
        assertEquals(listOf("asksMid"), queryBranch.openWork.areas.flatMap { it.rows }.map { it.session.id })
    }

    @Test
    fun `cappedPills prioritizes urgent signals, caps to 3, reports overflow, and keeps Pending separate`() {
        val chips = listOf(
            Chip.Pending,
            Chip.BriefTasks(1, 3),
            Chip.Verdict(Verdict.OPEN),
            Chip.Unpushed,
            Chip.PlanTask("T1", PlanStatus.BLOCKED),
            Chip.Asks,
            Chip.Uncommitted,
        )
        val cap = cappedPills(chips, max = 3)
        assertTrue(cap.pending)
        assertEquals(listOf("uncommitted", "asks", "T1 blocked"), cap.shown.map(::chipText))
        assertEquals(3, cap.overflow)
    }

    @Test
    fun `defaultLens opens Pulse when anything needs attention else remembers lastUsed`() {
        val emptyPulse = PulseModel(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        assertEquals(Lens.PULSE, defaultLens(emptyPulse, null))
        assertEquals(Lens.OPEN_WORK, defaultLens(emptyPulse, Lens.OPEN_WORK))
        assertEquals(Lens.CLEANUP, defaultLens(emptyPulse, Lens.CLEANUP))

        val workingOnly = emptyPulse.copy(
            working = listOf(PulseSession(session("w", 0), SessionStatus.WORKING, false, null, now, false, null)),
        )
        assertEquals(Lens.OPEN_WORK, defaultLens(workingOnly, Lens.OPEN_WORK))

        val needsYou = emptyPulse.copy(
            needsYou = listOf(PulseSession(session("n", 0), SessionStatus.NEEDS_INPUT, false, "dialog", now, false, null)),
        )
        assertEquals(Lens.PULSE, defaultLens(needsYou, Lens.CLEANUP))
    }

    @Test
    fun `cross-surface Pulse mappers surface waiting plans, review blockers or active runs, and failed or unread scheduled tasks`() {
        val alpha = Path.of("/work/alpha")
        val planWaiting = Folder(
            id = "p-wait", name = "Auth Plan", dirs = listOf(alpha.toString()),
            plan = Plan(
                description = "Implement JWT auth",
                milestones = listOf(
                    Milestone(
                        "M1", "M1",
                        tasks = listOf(
                            PlanTask("T1", "Approval", PlanStatus.WAITING, next = "Approve spec"),
                            PlanTask("T2", "Env", PlanStatus.BLOCKED, next = "Add secret"),
                            PlanTask("T3", "Done", PlanStatus.DONE),
                        ),
                    ),
                ),
            ),
        )
        val planClear = Folder(
            id = "p-clear", name = "Clear Plan",
            plan = Plan(milestones = listOf(Milestone("M2", "M2", tasks = listOf(PlanTask("T4", "Running", PlanStatus.IN_PROGRESS))))),
        )
        val revFolder = Folder(id = "r-1", name = "Review: feat")
        val revClearFolder = Folder(id = "r-2", name = "Review: clean")
        val folders = SessionFolders(listOf(planWaiting, planClear, revFolder, revClearFolder), nextId = 5)

        val plans = planAttentionsOf(folders)
        assertEquals(1, plans.size)
        assertEquals("p-wait", plans.single().folderId)
        assertEquals(1, plans.single().waitingCount)
        assertEquals(1, plans.single().blockedCount)
        assertEquals("alpha", plans.single().project)

        val blockerFinding = Finding(
            "F1", "Auth.kt", "security",
            listOf(Report("run1", "sec", "abc", 42, Severity.blocker, "Missing check", "bypass")),
            state = FindingState.open,
        )
        val majorFinding = Finding(
            "F2", "Auth.kt", "style",
            listOf(Report("run1", "sec", "abc", 10, Severity.major, "Nit", "none")),
            state = FindingState.open,
        )
        val activeReview = BranchReview(
            branch = "feat/auth", base = "main", dir = alpha, pr = 12, plan = null,
            manager = PlanManager("mgr1", alpha, alpha, "default"),
            summary = null, chapters = emptyList(),
            runs = listOf(Run("run1", "sec", "s1", "job1", "main..HEAD", now.toString())),
            findings = listOf(blockerFinding, majorFinding),
            questions = emptyList(), next = mapOf("F" to 3),
        )
        val cleanReview = activeReview.copy(
            branch = "feat/done",
            runs = listOf(Run("run2", "sec", "s2", "job2", "main..HEAD", now.toString(), reported = now.toString())),
            findings = listOf(blockerFinding.copy(state = FindingState.fixed, fixCommit = "def1234")),
        )
        val reviews = reviewAttentionsOf(
            folders,
            mapOf("r-1" to Result.success(activeReview), "r-2" to Result.success(cleanReview)),
            mapOf("job1" to SessionStatus.WORKING),
        )
        assertEquals(1, reviews.size)
        assertEquals(1, reviews.single().blockerCount)
        assertEquals(1, reviews.single().activeRunCount)
        assertEquals("alpha", reviews.single().project)

        val taskFail = ScheduledTask(
            "t-fail", Preset("Nightly", project = alpha.toString(), prompt = "check"),
            Schedule(setOf(DayOfWeek.MONDAY), LocalTime.of(8, 0)), true, emptyList(), null, now - Duration.ofDays(2),
        )
        val taskUnread = ScheduledTask(
            "t-unread", Preset("Morning", project = alpha.toString(), prompt = "digest"),
            Schedule(DayOfWeek.entries.toSet(), LocalTime.of(9, 0)), true, emptyList(), null, now - Duration.ofDays(2),
        )
        val runs = mapOf(
            "t-fail" to listOf(
                RunRecord("t-fail", now - Duration.ofHours(1), false, 1L, Instant.EPOCH, "sf", RunState.FAILED, "claude missing", false, now - Duration.ofHours(1)),
                RunRecord("t-fail", now, false, 1L, Instant.EPOCH, "ss", RunState.SKIPPED, "previous run still running", false, now),
            ),
            "t-unread" to listOf(
                RunRecord("t-unread", now - Duration.ofMinutes(30), false, 1L, Instant.EPOCH, "su", RunState.RAN, null, false, now - Duration.ofMinutes(30)),
            ),
        )
        val alerts = scheduledAlertsOf(listOf(taskFail, taskUnread), runs, setOf("su"))
        assertEquals(2, alerts.size)
        assertTrue(alerts[0].failed)
        assertEquals("claude missing", alerts[0].error)
        assertTrue(alerts[1].unread)
        assertEquals("su", alerts[1].sessionId)

        val deck = dispatchDeckOf(
            emptyList(), emptyMap(), emptySet(), emptySet(), folders, emptyMap(), emptyMap(), emptyMap(),
            DashboardFilters(), now, plansAttention = plans, reviewsAttention = reviews, scheduledAlerts = alerts,
        )
        assertEquals(1, deck.flights.reviewBlockers)
        assertEquals(2, deck.flights.waitingPlanTasks)
        assertEquals(1, deck.flights.failedScheduled)
    }

    @Test
    fun `high or critical context usage does not move a clean merged session out of Cleanup`() {
        val heavyUsage = SessionUsage(
            inputTokens = 10_000,
            cacheCreation5mTokens = 10_000,
            cacheReadTokens = 390_000,
            outputTokens = 5_000,
            apiCalls = 40,
            contextTokens = 410_000,
            compactions = 1,
        )
        val mergedHeavy = session("mergedHeavy", 3).copy(usage = heavyUsage)
        val merged = BranchFate(0, BranchFate.Merged("sha", 99))
        val deck = dispatchDeckOf(
            sessions = listOf(mergedHeavy),
            live = emptyMap(),
            settled = emptySet(),
            unread = emptySet(),
            folders = SessionFolders(),
            git = mapOf("mergedHeavy" to Result.success(SessionGit(false, merged))),
            analyses = emptyMap(),
            failures = emptyMap(),
            filters = DashboardFilters(days = 14),
            now = now,
        )
        assertEquals(listOf("mergedHeavy"), deck.cleanup.merged.map { it.row.session.id })
        assertTrue(deck.openWork.areas.isEmpty())
    }

    @Test
    fun `settling a plan hides it from Pulse plan attention and hides its sessions from the dashboard`() {
        val alpha = Path.of("/work/alpha")
        val planFolder = Folder(
            id = "p-wait", name = "Auth Plan", dirs = listOf(alpha.toString()),
            plan = Plan(
                milestones = listOf(Milestone("M1", "M1", tasks = listOf(PlanTask("T1", "Approval", PlanStatus.WAITING)))),
            ),
        )
        val folders = SessionFolders(listOf(planFolder), nextId = 2).assign("mgr", "p-wait")
        val taskSession = session("task1", 1, project = alpha, brief = Brief(null, emptyList(), "T1"))
        val managerSession = session("mgr", 1, project = alpha)
        val otherSession = session("other", 1, project = Path.of("/work/beta"), asks = true)
        val allSessions = listOf(taskSession, managerSession, otherSession)
        val clean = Result.success(SessionGit(false, null))
        val git = allSessions.associate { it.id to clean }

        assertEquals(1, planAttentionsOf(folders).size)
        val openBefore = dispatchDeckOf(allSessions, emptyMap(), emptySet(), emptySet(), folders, git, emptyMap(), emptyMap(), DashboardFilters(), now, plansAttention = planAttentionsOf(folders))
        assertEquals(listOf("beta", "Auth Plan"), openBefore.openWork.areas.map { it.name })

        val settled = folders.setPlanSettled("p-wait", true)
        assertTrue(planAttentionsOf(settled).isEmpty())
        val deckAfter = dispatchDeckOf(allSessions, emptyMap(), emptySet(), emptySet(), settled, git, emptyMap(), emptyMap(), DashboardFilters(), now, plansAttention = planAttentionsOf(settled))
        assertTrue(deckAfter.pulse.plansAttention.isEmpty())
        assertEquals(listOf("beta"), deckAfter.openWork.areas.map { it.name })
        assertTrue(deckAfter.cleanup.cleanableSessionCount == 0)

        val boardAfter = dashboardOf(allSessions, emptyMap(), emptySet(), emptySet(), settled, git, emptyMap(), emptyMap(), now)
        assertEquals(listOf("beta"), boardAfter.unfinished.map { it.name })
        assertTrue(boardAfter.finished.isEmpty())
    }
}
