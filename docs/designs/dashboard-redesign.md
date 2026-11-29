# Sessions Dashboard Redesign — Design Document

- **Author:** mkosmala / Antigravity
- **Date:** 2026-11-29
- **Status:** Draft (spec only; not committed)
- **Intent document:** [dashboard-redesign-intent.md](./dashboard-redesign-intent.md)

---

## TL;DR

- **Goal:** Replace the current flat, unfilterable `DashboardEditor` with a Master–Detail **Dispatch Deck** organized into 3 lenses (`Pulse`, `Open Work`, `Cleanup`), a clickable top `Flight Strip`, and a passive **Live Triage Inspector** that shows brief, transcript tail, git state, and Haiku verdict without starting `claude`.
- **Approach:** Keep the existing `myair-dashboard://sessions` single-tab editor (`DashboardVirtualFile`), `GitFacts`, `AnalysisStore`, and `AnalysisRun`, refactor the pure view model into testable lens/filter/cleanup functions in `dev.myair.dashboard`, and rebuild `DashboardEditor` in native Swing using My Air's `Composer` / `PlanPanel` visual primitives (`OnePixelSplitter`, `CARD`, `BAR`, `Rounded`, `Chip`, `PaneFont`).
- **Risks:** Reading transcript tails for the Inspector must not load huge `.jsonl` files whole on the EDT; worktree cleanup must never remove dirty, locked, main, or in-use trees (delegated to `Git.removeWorktree` with explicit confirmation).
- **Out of scope:** Interactive terminal embedding, network/GitHub API calls, folder drag-and-drop editing, JCEF migration.

---

## Approaches Considered

| Approach | Trade-offs |
| --- | --- |
| **A. Native Swing Master–Detail Dispatch Deck** *(chosen)* | Zero startup overhead, native `showBaseDiff`/`showUncommittedDiff`/`PlanOpener`/`ReviewOpener`/`JBPopupFactory`, matches `PlanPanel` and `ReviewPanel`, follows IDE light/dark theme and `PaneFont`, all model/filter/cleanup logic stays pure and JUnit 5 testable. |
| B. JCEF + React webview (like `canvas-web`) | Easier CSS layout, but adds ~1 s JCEF cold-start, duplicates theme/bridge plumbing, complicates native diff/popup actions, and enlarges the plugin bundle. |
| C. Incremental polish on current vertical list | Less code, but cannot solve the core issues: zero-wake inspection, cross-feature `Pulse`, or safe worktree cleanup. |

---

## Architecture & Pure Model (`dev.myair.dashboard`)

All state derivation, filtering, sorting, transcript preview extraction, and cleanup eligibility live in pure Kotlin files with **zero IntelliJ service dependencies**, following My Air's testing rule.

### 1. Lenses & Core Model (`Dashboard.kt` + `DashboardView.kt`)

```kotlin
enum class Lens { PULSE, OPEN_WORK, CLEANUP }

enum class SignalFilter { ALL, UNCOMMITTED, UNPUSHED, ASKS, PLAN_TASK, HAIKU_OPEN }

enum class OpenSort { URGENT_FIRST, NEWEST_FIRST }

data class DashboardFilters(
    val days: Int? = 14,          // 2, 7, 14, 30, or null (All)
    val project: String? = null,  // project name or null (All)
    val signal: SignalFilter = SignalFilter.ALL,
    val query: String = "",
    val sort: OpenSort = OpenSort.URGENT_FIRST,
)
```

**Flight Strip counters (`FlightCounts`):** computed once from the full unfiltered workspace state (independent of current lens/filters, so alerts are never hidden by an old filter):
- `needsInput: Int` — live `NEEDS_INPUT` sessions (not settled)
- `unread: Int` — live `unread` sessions (not settled, not `NEEDS_INPUT`)
- `working: Int` — live `WORKING` sessions (not settled)
- `detached: Int` — processes currently detached in `SessionTerminals`
- `reviewBlockers: Int` — total standing blocker findings across `ReviewService.reviews`
- `waitingPlanTasks: Int` — plan tasks in `PlanStatus.WAITING` or `PlanStatus.BLOCKED` across `SessionFolders`
- `failedScheduled: Int` — unnotified or latest-run `FAILED` scheduled tasks
- `readyToClean: Int` — count of sessions in `Cleanup` (`merged` + `haikuDone` + `stale`)
- `gitChecking: Int` — number of sessions whose `GitFacts` are still pending

Clicking any counter in the Flight Strip jumps directly to the corresponding lens and applies the matching filter (e.g., clicking `Review Blockers` opens `Pulse` scrolled to `Plans & Reviews Attention`; clicking `Ready to Clean` switches to `Cleanup`).

### 2. Lens 1 — `Pulse` (`PulseModel`)

Shown items (empty subsections are omitted entirely):
1. **`needsYou: List<PulseSession>`** — non-settled sessions with `NEEDS_INPUT` (sorted by longest waiting `live.since` first, carrying `waitingFor`) followed by `unread` idle sessions (newest message first).
2. **`working: List<PulseSession>`** — non-settled `WORKING` sessions (newest first), flagged if currently `detached` (with `detachedSince` so the UI can show idle retirement status).
3. **`plansAttention: List<PlanAttention>`** — plan folders holding at least one task in `WAITING` or `BLOCKED`, showing plan name, folder id, counts (`waiting`, `blocked`), and task ids.
4. **`reviewsAttention: List<ReviewAttention>`** — readable `ReviewService.reviews` with `blockerCount > 0` or a reviewer run currently `running`/`waiting`, showing folder name, branch, standing blocker count, and active runs.
5. **`scheduledAlerts: List<ScheduledAlert>`** — scheduled tasks whose latest non-skipped run is `FAILED` (with error message and timestamp), or whose latest run is currently unread.

### 3. Lens 2 — `Open Work` (`OpenWorkModel`)

- **Input:** Non-settled sessions outside `Now` (`needsYou` + `working`) that have at least one open signal (`BriefTasks`, `PlanTask`, `Asks`, `Unpushed`, `Uncommitted`, `GitError`) OR whose Haiku verdict is `Verdict.OPEN` / `Verdict.UNCLEAR`, **excluding** sessions moved to `Cleanup` (i.e. merged with no uncommitted files, or `Verdict.DONE` with no uncommitted/unpushed changes).
- **Filtering (`filterOpenWork`):**
  1. Time window `filters.days` against `session.lastMessage` (`null` = all).
  2. Project `filters.project` against project folder name.
  3. `filters.signal` (`UNCOMMITTED`, `UNPUSHED`, `ASKS`, `PLAN_TASK`, `HAIKU_OPEN`).
  4. `filters.query` — case-insensitive word match across title, area, project name, `lastBranch`, `brief.goal`, and `analysis.left`.
- **Sorting (`filters.sort`):**
  - `URGENT_FIRST`: weighted urgency score (`Uncommitted` > `Asks` > `PlanTask(WAITING/BLOCKED)` > `Unpushed` > `BriefTasks` > `Haiku OPEN`), ties broken by `lastMessage` descending.
  - `NEWEST_FIRST`: `lastMessage` descending.
- **Grouping:** By `areaOf(session, folders)` (reusing the existing helper), areas ordered by their most urgent / newest matching row.
- **Row pill cap:** Each row displays at most **3 prioritized semantic pills** (`Uncommitted`, `Unpushed`, `Asks`, `PlanTask`, `Verdict`, `BriefTasks`, `GitError`) plus `+N` overflow indicator; the Inspector always displays all signals.

### 4. Lens 3 — `Cleanup` (`CleanupModel`, `WorktreeCleanup.kt`)

Partitions cleanable items into 4 clear buckets:
1. **`merged: List<CleanupRow>`** — non-settled sessions where `fate.merged != null` and `uncommitted == false`, each paired with `WorktreeStatus` (whether its linked worktree still exists, and whether it is eligible for safe removal).
2. **`haikuDone: List<CleanupRow>`** — non-settled sessions not in `merged` where `analysis.verdict == Verdict.DONE` and `uncommitted == false` and `(fate?.unpushed ?: 0) == 0`.
3. **`stale: List<CleanupRow>`** — remaining non-settled sessions with no open signals and no `OPEN`/`UNCLEAR` Haiku verdict (equivalent to the old `Finished` bucket).
4. **`orphanedWorktrees: List<OrphanedWorktree>`** — linked worktrees discovered via `Git.worktrees(mainRoot)` across repositories of bound folders / open projects where **no** non-settled or running session has `cwd`/`workDir` inside that worktree, carrying `clean: Boolean`, `locked: Boolean`, and `branch: String?`.

**Batch actions in `Cleanup`:**
- `Settle merged (N)` — settles all `merged` session ids.
- `Settle & remove clean worktrees (K)` — opens a confirmation dialog listing exact worktree paths and branches to remove; runs `Git.removeWorktree(mainRoot, tree, runningDirs)` off the EDT for each confirmed tree, collects per-tree errors without aborting remaining safe removals, and settles the associated sessions.
- `Settle Haiku done (N)` — settles all `haikuDone` session ids.
- `Settle stale (N)` — confirms and settles `stale` session ids.
- Per-row `Remove` on clean orphaned worktrees (refuses dirty/locked/in-use via `Git.removeWorktree`; dirty ones offer `Open in Terminal` and `Show Diff`).

### 5. Live Triage Inspector & Transcript Tail Reader (`TranscriptPreview.kt`)

When a row is selected in any lens, the right-hand Inspector updates immediately with in-memory data and kicks off a single `LatestRead` off the EDT for disk-only details:

```kotlin
data class TranscriptPreview(
    val lastPrompt: String?,
    val lastReply: String?,
    val promptCount: Int,
)

data class InspectorDetails(
    val sessionId: String,
    val preview: TranscriptPreview?,
    val uncommittedFiles: List<FileChange>?,  // from Git.state or Git.uncommitted
    val worktreeRemovable: WorktreeEligibility?,
)
```

**Fast tail reading (`readTranscriptPreview(file: Path, tailBytes: Long = 256 * 1024)`):**
- Uses `FileChannel` to seek to `max(0, fileSize - tailBytes)` (discarding the first partial line when `start > 0`), parses complete JSONL lines from the tail, and extracts the last non-meta, non-sidechain human prompt (`ClaudeSessionScanner.promptText`) and last non-synthetic assistant text block.
- If the tail contains neither (e.g. a long stretch of tool calls at the end), falls back once to scanning backward in larger chunks (up to 2 MB) or reading full `excerptOf` — always off the EDT, cancellable by `LatestRead` when the user arrows to the next row.
- Text is truncated cleanly for display (e.g. 600 chars for `lastPrompt`, 1200 chars for `lastReply`) with a `Show full` / `Open Session` affordance.

**Inspector sections (top to bottom):**
1. **Header:** Project badge (`projectColor`), title, profile chip (if non-default), age, status icon + `waitingFor` (if live).
2. **Workspace metadata:** `branch → base`, worktree path (dim/warning if missing on disk), linked plan task link (`PlanOpener`) or linked review link (`ReviewOpener`) if any.
3. **Haiku Analysis card:**
   - If `RowAnalysis.Current`: colored verdict badge (`DONE` green / `OPEN` amber / `UNCLEAR` grey) + wrapped `Left:` text + `Re-analyze` link.
   - If `RowAnalysis.Failed`: red error message + `Retry`.
   - If `RowAnalysis.None`: subtle `No analysis yet · Analyze (A)` action.
4. **Brief card** (when `session.brief != null`): goal + task checklist with completion icons.
5. **Last Exchange card** (from `TranscriptPreview`, shows subtle `Loading…` until `LatestRead` lands): `You:` block + `Claude:` block.
6. **Git Changes card** (when `uncommitted` / `unpushed` / `merged` / `git error`):
   - `PR #123 merged` badge, `N unpushed commits`, or list of uncommitted files (capped to 8 with `+K more`) where clicking a file opens `showUncommittedDiff` and a `Show Diff (D)` link opens the full diff.
7. **Pinned Action Bar (bottom, Fitts's Law):**
   - Primary button: **`Open Session (↵)`** (`ClaudeSessionOpener.open`, or `Attach` for detached).
   - Secondary actions: **`Continue`** (`continueSession`), **`Start Review`** (`startReview` when in a git repo on a branch), **`Analyze (A)`**, **`Settle (S)`**, and **`Remove Worktree`** (shown only when `worktreeRemovable is Eligible`).

**Non-session Inspector states (when a Plan, Review, Scheduled Alert, or Orphaned Worktree is selected):**
- **Plan Attention item:** plan description excerpt, list of `WAITING`/`BLOCKED` tasks with their next step, CTA `Open Plan (↵)`.
- **Review Attention item:** branch → base, standing blocker summaries (`B<n>`), reviewer run statuses, CTA `Open Review (↵)`.
- **Scheduled Alert item:** task name, schedule, last run error, CTA `Open Scheduled Tasks (↵)` and `Run Now`.
- **Orphaned Worktree item:** path, branch, clean/dirty status, CTAs `Remove Worktree` (if clean), `Open in Terminal`, `New Session Here`.

---

## Visual System & Swing Implementation (`DashboardEditor.kt` + `DashboardParts.kt`)

### Layout Structure
- Root: `BorderLayout` on `UIUtil.getEditorPaneBackground()`, respecting `PaneFont`.
- **North:** Two-row compact header (`BAR` surface with bottom `JBColor.border()`):
  - Row 1: Segmented lens tabs (`Pulse`, `Open Work`, `Cleanup` with count badges) on the left; global project filter dropdown + `Analyze visible` / `Cancel` button + subtle `Checking git X/Y` spinner on the right.
  - Row 2: **Flight Strip** — clickable inline counter chips (`Needs Me`, `Unread`, `Working`, `Detached`, `Review Blockers`, `Plan Waiting`, `Failed Tasks`, `Ready to Clean`), dimmed when 0.
- **Center:** `OnePixelSplitter(false, "dev.myair.dashboard.split", 0.58f)`:
  - **Left pane:** Context filter bar (for `Open Work`: search field + days dropdown + signal filter chips + sort toggle; for `Cleanup`: batch action bar) above a `JBScrollPane` holding the selectable list.
  - **Right pane:** `Live Triage Inspector` inside a `CARD`-toned panel with sticky bottom action bar.
- **Empty & Loading states:**
  - `Pulse` with 0 items: calm empty state (*"All clear — nothing waiting on you."*) with quick links to `Open Work` and `New Session with Prompt`.
  - `Cleanup` with 0 items: *"Everything is tidy — no merged branches or completed sessions waiting."*
  - First `GitFacts` load: rows render immediately; pending sessions show a subtle `…` indicator and update progressively via existing `landPartial` batching (no separate `Checking git` section cluttering the list).

### Semantic Color Tokens (Light / Dark `JBColor`)

| Role | Light | Dark | Used for |
| --- | --- | --- | --- |
| Surface base | `EditorPaneBackground` | `EditorPaneBackground` | Main canvas |
| Surface card (`CARD`) | `0xEEF0F4` | `0x2F3134` | Inspector panel, group headers |
| Surface bar (`BAR`) | `0xE6E8EC` | `0x292B2E` | Flight strip, neutral pills |
| Selected row bg | `0xFFFFFF` | `0x393C40` | Active row + 3 px left accent bar |
| Hover row bg | `0xF4F6FA` | `0x34373B` | Pointer hover feedback |
| Amber (attention) | `0xB45309` / tint `0xFEF3C7` | `0xFBBF24` / tint `0x3D2E14` | `NEEDS_INPUT`, `asks`, blockers, `waiting` |
| Blue (unread) | `0x1D4ED8` / tint `0xDBEAFE` | `0x60A5FA` / tint `0x1E2F4A` | `unread`, `unpushed` |
| Orange (active/dirty) | `0xC2410C` / tint `0xFFEDD5` | `0xFB923C` / tint `0x3E2716` | `WORKING`, `uncommitted` |
| Green (done/merged) | `0x15803D` / tint `0xDCFCE7` | `0x4ADE80` / tint `0x163322` | `PR #…`, `merged`, `Haiku: done` |
| Red (error) | `0xB91C1C` / tint `0xFEE2E2` | `0xF87171` / tint `0x3F1B1B` | `git error`, failed run, analysis error |

### Keyboard Shortcuts (scoped to `DashboardEditor` component)

| Key | Action |
| --- | --- |
| `↑` / `↓` (or `J` / `K` when search field unfocused) | Move selection and update Inspector |
| `Enter` | Open selected session / plan / review / scheduled task |
| `S` | Settle selected session and advance selection to next row |
| `A` | Trigger single-session Haiku analysis for selected session |
| `D` | Open diff for selected session (`showUncommittedDiff` or `showBaseDiff`) |
| `1` / `2` / `3` | Switch to `Pulse` / `Open Work` / `Cleanup` |
| `/` (or `Ctrl+F`) | Focus filter search input |
| `Esc` | Clear search input (if non-empty) and return focus to list |

---

## Threading, Caching & Persistence

- **EDT rules:**
  - `DashboardEditor` subscribes to `ClaudeSessionsService`, `ReviewService`, and `ScheduledRuns` refresh triggers on the EDT.
  - All git work (`GitFacts.read`, `Git.worktrees`, `Git.state`, `Git.removeWorktree`), `AnalysisStore.readAll`, and `readTranscriptPreview` run off the EDT on bounded single-thread executors (`LatestRead`), landing via `invokeLater` guarded by `{ project.isDisposed }`.
  - When a user triggers `Settle` (`S`) or `Analyze` (`A`), UI selection advances optimistically without scrolling back to top (preserve scroll position and selected id across `rebuild()`!).
- **Persistence (`PropertiesComponent`):**
  - `dev.myair.dashboard.split` — Master–Detail splitter proportion (default `0.58`).
  - `dev.myair.dashboard.openDays` — `Open Work` time window (`2`, `7`, `14`, `30`, `all`; default `14`).
  - `dev.myair.dashboard.openSort` — `URGENT_FIRST` / `NEWEST_FIRST`.
  - `dev.myair.dashboard.analysisDays` — kept compatible for bulk analysis.
- **On-disk files:**
  - `~/.my-air/dashboard-git.json` (`GitFacts`, format 1) — unchanged and fully backward-compatible.
  - `~/.my-air/analysis/<id>.json` (`AnalysisStore`) — unchanged and fully backward-compatible.

---

## Requirements

- **R1.** Dashboard opens as a single tab per IDE (`myair-dashboard://sessions`), reusing `DashboardVirtualFile` and `SingleTabFile`.
- **R2.** Flight Strip computes workspace-wide counts (`needsInput`, `unread`, `working`, `detached`, `reviewBlockers`, `waitingPlanTasks`, `failedScheduled`, `readyToClean`, `gitChecking`) independently of active filters; clicking a counter navigates to its target lens/filter.
- **R3.** `Pulse` displays `Needs You Now`, `Working & Detached`, `Plans & Reviews Attention`, and `Scheduled Tasks Alerts`, omitting empty groups and showing a calm empty state when all groups are empty.
- **R4.** `Open Work` excludes settled sessions, `Pulse` live sessions, and `Cleanup`-eligible sessions, and supports filtering by days, project, signal type, and text query plus sorting (`URGENT_FIRST`, `NEWEST_FIRST`).
- **R5.** `Open Work` rows show at most 3 prioritized semantic pills plus `+N` overflow.
- **R6.** `Cleanup` partitions cleanable sessions into `Merged` (merged & not uncommitted), `Haiku Done` (`Verdict.DONE` & not uncommitted & 0 unpushed), and `Stale` (no open signals, no `OPEN`/`UNCLEAR` verdict), plus `Orphaned Worktrees`.
- **R7.** Selecting a row in any lens updates the `Live Triage Inspector` without opening a session tab or starting `claude`.
- **R8.** `readTranscriptPreview` extracts the last non-meta, non-sidechain human prompt and last non-synthetic assistant text from a `.jsonl` transcript off the EDT, using tail-reading first so large transcripts stay fast.
- **R9.** Opening a session occurs only on `Enter`, double-click, or clicking `Open Session` in the Inspector.
- **R10.** Keyboard navigation (`↑`/`↓`, `Enter`, `S`, `A`, `D`, `1`/`2`/`3`, `/`, `Esc`) works across all three lenses; settling a session advances selection to the next row and preserves scroll position.
- **R11.** Single-session Haiku analysis (`Analyze (A)`) analyzes only the selected session, writes to `AnalysisStore`, and updates the row and Inspector on completion without requiring a full batch run.
- **R12.** Filtered batch Haiku analysis (`Analyze visible`) runs only on the candidates currently visible in the active filtered view that lack a current analysis and are not merged.
- **R13.** `Settle & remove clean worktrees` shows a confirmation dialog listing exact worktree paths, removes each via `Git.removeWorktree` off the EDT (never removing main checkout, locked, dirty, or in-use trees), surfaces any per-tree refusal without aborting other safe removals, and settles the cleaned sessions.
- **R14.** All git reads, transcript reads, worktree scans, and analysis store reads run off the EDT; `rebuild()` preserves selection and viewport scroll offset across live updates.
- **R15.** Visual styling follows IntelliJ Light and Dark themes (`JBColor`), `PaneFont`, and `Composer` card/chip conventions with explicit hover, selected, loading, empty, and error states.

---

## Verification & Test Plan

### Automated JUnit 5 tests (`src/test/kotlin/dev/myair/dashboard/`)
- **`DashboardTest.kt`** (updated/extended): R2, R3, R4, R5, R6 — lens partitioning, Flight Strip counts, `Open Work` filters & `URGENT_FIRST` vs `NEWEST_FIRST` sorting, `Cleanup` eligibility (`merged` vs `haikuDone` with unpushed guard vs `stale`), pill priority & 3-pill cap.
- **`TranscriptPreviewTest.kt`** (new, pure): R8 — tail-reading small and large (> 256 KB) synthetic transcripts, skipping sidechains, `isMeta`, tool-only assistant turns, and `<synthetic>` replies; fallback when tail has only tool calls.
- **`WorktreeCleanupTest.kt`** (new, pure + real `git` in `@TempDir`): R6, R13 — orphaned worktree detection, eligibility checks (clean vs dirty vs locked vs main vs in-use), and safe batch removal reporting per-tree refusals.
- **`AnalyzerTest.kt`** (extended): R11, R12 — single-session and filtered-list candidate selection.
- **`GitFactsTest.kt`** (existing): verify zero regression on `dashboard-git.json` format 1 caching.

### Manual sandbox IDE checks (`runIde`)
- R1, R7, R9, R10, R14, R15: verify instant open on a large session history, zero `claude` spawn on single-click/arrowing, keyboard triage flow (`↓`, `S`, `A`, `D`, `1/2/3`, `/`), scroll preservation during live `GitFacts` arrival, Light + Dark theme contrast, and `Settle & remove clean worktrees` confirmation flow.

---

## Milestones

### M1 — Core Dispatch Deck & Live Triage Inspector
- Refactor pure model (`Lens`, `DashboardFilters`, `FlightCounts`, `OpenWorkModel`, `CleanupModel` without orphaned worktrees yet).
- Implement `TranscriptPreview.kt` (fast tail reader) and `DashboardParts.kt` (Flight Strip, semantic pills, row renderer, Inspector panel).
- Rebuild `DashboardEditor.kt` with `OnePixelSplitter`, 3 lenses (`Pulse` with live sessions + detached, `Open Work` with full filters/sorting, `Cleanup` with `Merged` / `Haiku Done` / `Stale`), keyboard navigation, single-session `Analyze (A)`, and `Analyze visible`.
- Full JUnit 5 coverage for model, filters, and `TranscriptPreview`.

### M2 — Cross-Surface `Pulse` & Worktree Cleanup
- Wire `ReviewService` (standing blockers, active runs), `SessionFolders` plans (`WAITING`/`BLOCKED` tasks), and `ScheduledRuns`/`RunRecords` (`FAILED` / unread runs) into `Pulse` + Inspector views for each item kind.
- Implement `WorktreeCleanup.kt` (`OrphanedWorktree` discovery, `Settle & remove clean worktrees` confirmation dialog + background `Git.removeWorktree` execution).
- Add `Start Review` CTA in the Inspector.

### M3 — Polish & Docs
- Update [src/main/kotlin/dev/myair/dashboard/README.md](file:///e:/dev/projects/personal/my-air/src/main/kotlin/dev/myair/dashboard/README.md) and [docs/internals/dashboard-and-schedule.md](file:///e:/dev/projects/personal/my-air/docs/internals/dashboard-and-schedule.md) in the same commit as the code.
- Sandbox walk-through in both Light and Dark themes.
