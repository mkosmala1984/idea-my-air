# Sessions Dashboard Redesign — Intent Document

- **Author:** mkosmala / Antigravity
- **Date:** 2026-11-29
- **Status:** Draft (spec only; not committed)
- **Companion document:** [dashboard-redesign.md](./dashboard-redesign.md)

---

## 1. Problem Statement

My Air already ships a Sessions Dashboard (`myair-dashboard://sessions`, `dev.myair.dashboard`), yet in daily use **it is not opened at all**.

The failure is not technical — `GitFacts` (cached in `~/.my-air/dashboard-git.json`) and Haiku session analysis (`~/.my-air/analysis/`) are solid engineering. The failure is **product and UX positioning**:

1. **No distinct job to be done.**
   - Its `Now` section duplicates `PinnedList` and the Windows `Taskbar` widget, with less information (no `waitingFor` reason, no brief progress bar, no project colour).
   - Its `Unfinished` section dumps every non-settled session across all time into one unfilterable, unsortable wall of text. With dozens or hundreds of sessions, it is harder to scan than the `Claude Sessions` tree.
   - Its `Finished` section is folded at the bottom and offers only an all-or-nothing `Settle all` link — it neither separates merged PRs from old conversations nor helps clean up linked worktrees left behind on disk.
2. **Blind to the rest of My Air.**
   Since the dashboard was built, My Air gained **Plan folders** (tasks in `waiting`/`blocked`, requirement evidence), **Review folders** (standing blockers `B<n>`, reviewer runs), **Scheduled Tasks** (failed runs, unread overnight results), **Detached processes**, and richer **Worktree** management. The dashboard surfaces none of them.
3. **High cost of inspection.**
   Clicking a row immediately opens a session tab and spawns `claude --resume`. To remember what a 4-day-old session with an `uncommitted` chip was actually about, the user has to pay the startup cost of a terminal and a live `claude` process.
4. **Haiku analysis is a dead end.**
   `Analyze` runs only in bulk across 7/14/30 days or all sessions. A `Verdict.DONE` result does not help the user act on it (no single-session analyze, no filter for "Haiku says done", no bulk settle of done sessions).
5. **Flat visual hierarchy.**
   Every signal (`uncommitted`, `unpushed`, `asks`, `PR #12`, `brief 2/4`, `done`, `open`) is rendered as identical grey text (`JBLabel`) inside a `FlowLayout`. Unlike `PlanPanel`, `ReviewPanel`, and `PromptPanel` (which share `Composer.kt`'s cards, chips, and subtle layering), the dashboard gives the eye nowhere to land.

---

## 2. Who Uses This & When

**The user:** A single power-user developer running 5–20 concurrent or recent Claude Code sessions in IntelliJ IDEA on Windows across multiple repositories, linked worktrees, plans, and branch reviews.

**Boundary with existing My Air surfaces:**

| Surface | Primary job |
| --- | --- |
| **Taskbar widget** | Ambient awareness outside the IDE; jump to urgent interruptions |
| **Claude Sessions tree & Pinned list** | Persistent workspace navigation and filing while coding |
| **Session Context tool window** | Deep inspection of the *one* currently active session tab |
| **Sessions Dashboard (redesigned)** | **Fleet-level dispatch, zero-wake triage, and batch cleanup** across all projects, plans, reviews, scheduled runs, and worktrees |

**The 3 daily moments the dashboard must win:**

1. **Morning / return check-in (10 seconds):** *"What across my entire workspace is waiting on me right now — sessions, review blockers, blocked plan tasks, or failed scheduled runs?"*
2. **Zero-wake triage (20 seconds for 10 sessions):** *"What was left in these open sessions? Should I resume, continue, review, or settle each one?"* — answered by arrowing through rows and reading a passive preview without starting `claude`.
3. **End-of-day / post-merge hygiene (1 click):** *"Which branches are merged, which sessions did Haiku mark done, and which clean worktrees can I safely remove right now?"*

---

## 3. Design Direction & Domain Exploration

- **Domain:** Air-traffic dispatch deck / flight strip. Fleets of autonomous sessions, worktrees parked on branches, plans with checkpoints, reviews with blockers, overnight scheduled flights, and cleanup of completed sorties.
- **Visual feel:** **Precision & Density**, native to IntelliJ IDEA and consistent with My Air's own `PlanPanel` / `ReviewPanel` / `PromptPanel` language (`CARD`, `BAR`, `Rounded`, `Chip`, `PaneFont`, full Light & Dark mode support). Quiet borders, crisp tabular numbers, zero decorative chrome.
- **Color world (strictly semantic, matching My Air's existing iconography):**
  - **Amber:** requires human decision (`NEEDS_INPUT`, `asks`, review blocker, plan task `waiting`).
  - **Blue:** new output to read (`unread`, unread scheduled run).
  - **Orange:** active motion or unprotected work (`WORKING`, `uncommitted`, `unpushed`).
  - **Green:** safe to close and clean (`merged` / `PR #…`, Haiku `Verdict.DONE`).
  - **Red:** broken state (`git error`, failed scheduled task, analysis failure).
  - **Project palette (`ProjectIconPalette`):** instant project recognition without reading paths.
- **Signature elements (unique to My Air):**
  1. **Live Triage Inspector (zero-wake preview):** Selecting a row reads only local files off the EDT — brief, tail of `.jsonl` (last human prompt + last agent reply), uncommitted files with direct diff links, git fate, and Haiku verdict — so the user can decide *Open / Continue / Review / Settle / Remove Worktree* without spawning a single `claude` process.
  2. **Merged PR + Worktree Cleanup:** Combines `GitFacts` (`BranchFate.Merged`), `gitWorktrees`, `SessionTerminals`, and `Git.removeWorktree` into safe, one-click batch settlement and worktree removal.
- **Defaults explicitly rejected:**
  - *Rejected:* 4 oversized SaaS KPI cards eating the top third of the screen → *Replaced with:* a single ~40 px **Flight Strip** of clickable status counters that double as filters.
  - *Rejected:* One endless vertical list mixing live, unfinished, and finished work → *Replaced with:* 3 task-focused lenses (**`Pulse`**, **`Open Work`**, **`Cleanup`**).
  - *Rejected:* Single-click opens a session tab immediately → *Replaced with:* single-click / `↑`/`↓` inspects passively; `Enter` or double-click opens.

---

## 4. Goals, Non-Goals, and Anti-Goals

### Goals
- **G1. Instant cross-workspace situational awareness (`Pulse`):** Surface live sessions needing attention, detached processes, plans with `waiting`/`blocked` tasks, reviews with standing blockers, and failed/unread scheduled runs in one calm screen.
- **G2. Fast, filtered triage of open work (`Open Work`):** Filter by time window, project/area, text query, and signal type (`uncommitted`, `unpushed`, `asks`, `plan task`, `Haiku: open`) so large histories stay manageable.
- **G3. Zero-wake inspection (`Live Triage Inspector`):** Show enough real context from disk (brief, last exchange, dirty files, Haiku verdict) to act on a session without launching `claude`.
- **G4. Keyboard-first triage speed:** Navigate (`↑`/`↓`), inspect, settle (`S`), analyze (`A`), diff (`D`), open (`Enter`), switch lenses (`1`/`2`/`3`), and filter (`/`) without touching the mouse.
- **G5. Safe batch hygiene (`Cleanup`):** Group merged PRs, `Haiku: done` sessions, stale signal-free sessions, and orphaned worktrees with explicit, safe batch actions (`Settle`, `Settle & remove clean worktrees`).
- **G6. Actionable Haiku analysis:** Support analyzing a single selected session or only the currently filtered visible set, and feed `Verdict.DONE` directly into `Cleanup`.

### Non-Goals
- Replacing the `Claude Sessions` tool window for folder filing, drag-and-drop organization, or creating folders/plans from scratch.
- Hosting an interactive terminal or sending messages to `claude` directly inside the dashboard tab.
- Adding network calls (e.g. GitHub/Bitbucket APIs) — all git and PR data stays 100% local via `GitFacts` and commit messages.
- Building a JCEF/React web app for the dashboard — native Swing integrates directly with `showBaseDiff`, `ClaudeSessionOpener`, `PlanOpener`, `ReviewOpener`, IDE themes, and `PaneFont` with zero webview startup overhead.

### Anti-Goals
- **Never spawn `claude` on row selection** — inspection must stay passive and instantaneous.
- **Never delete dirty, locked, in-use, or main-checkout worktrees** — every worktree removal goes through `Git.removeWorktree`'s strict safety checks and explicit user confirmation naming the exact directories.
- **Never block the EDT** — git reads, transcript tail reads, worktree scans, and analysis runs happen strictly off the EDT.
- **Never hide failures silently** — git errors, broken analysis files, and failed scheduled runs stay visible with their reasons.

---

## 5. Success Criteria

The redesign succeeds when:
1. Opening the dashboard on a workspace with 500+ sessions lands on a calm, focused `Pulse` screen in under 100 ms (no visual jank, no blocked EDT).
2. The user can triage 10–15 open sessions (inspect last reply + dirty files → settle or open) in under 30 seconds using only the keyboard.
3. After merging several PRs, the user can settle their sessions and delete their clean linked worktrees in one confirmed action from `Cleanup`.
4. Running Haiku analysis on a filtered subset (or one session) immediately makes `done` sessions actionable in `Cleanup` and explains `open` sessions inline in the Inspector.

---

## 6. Decisions Settled & Open Questions

**Settled:**
- Native Swing UI (matching `PlanPanel` / `ReviewPanel` / `Composer`), not JCEF.
- 3 lenses (`Pulse`, `Open Work`, `Cleanup`) + `Flight Strip` + Master–Detail `Live Triage Inspector`.
- Preserve existing on-disk formats (`~/.my-air/dashboard-git.json` and `~/.my-air/analysis/<id>.json`) unless a bumped format is strictly needed.

**Open (low risk, can be finalized during M1/M2):**
1. Should `Pulse` be the default lens every time the dashboard tab opens, or should the last-used lens persist across IDE restarts? *(Recommendation: default to `Pulse` when anything needs attention, otherwise remember last lens.)*
2. In `Cleanup`, should `Haiku: done` include sessions that still have an `unpushed` commit, or strictly require no `uncommitted` and no `unpushed`? *(Recommendation: strictly require neither `uncommitted` nor `unpushed` so unpushed local commits are never accidentally forgotten.)*
3. Should single-click on a `Pulse` item (`Needs You Now`) also select into the Inspector first, or open immediately? *(Recommendation: consistent everywhere — single-click inspects, `Enter` / double-click / primary CTA button opens, keeping the mental model uniform.)*
