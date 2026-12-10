# dev.myair.dashboard

## Overview

The sessions dashboard ("Dispatch Deck"): one editor tab per IDE (`myair-dashboard://sessions`) organized into a workspace-wide `Flight Strip` and three task-focused lenses (`Pulse`, `Open Work`, `Cleanup`) in a Master–Detail `OnePixelSplitter` with a passive `Live Triage Inspector` that previews transcripts, brief tasks, Haiku verdicts, and git changes without waking `claude`. Design specs: `docs/designs/dashboard-redesign-intent.md` and `docs/designs/dashboard-redesign.md`.

## Interface

- `Dashboard.kt`: `SessionGit`, `Chip`, `chipText`, `RowAnalysis` (`None`, `Current`, `Failed`), `Row`, `Area`, `Dashboard`, `dashboardOf`, `areaOf`, `analysisCandidates(board, days, now)`, internal `chips`.
- `DashboardView.kt`: `Lens` (`PULSE`, `OPEN_WORK`, `CLEANUP`), `SignalFilter`, `OpenSort`, `DashboardFilters`, `FlightCounts`, `PulseSession`, `PlanAttention`, `ReviewAttention`, `ScheduledAlert`, `PulseModel`, `OpenWorkModel`, `WorktreeEligibility`, `WorktreeStatus`, `OrphanedWorktree`, `CleanupRow`, `CleanupModel`, `DispatchDeck`, `PillCap`, `projectName`, `defaultLens`, `cappedPills`, `urgencyScore`, `filterOpenWork`, `analysisCandidates(rows)`, `canAnalyzeSingle`, `dispatchDeckOf`.
- `PulseSources.kt`: pure cross-surface mappers `planAttentionsOf`, `reviewAttentionsOf`, `scheduledAlertsOf`.
- `WorktreeCleanup.kt`: `WorktreeScan`, `RemovalTarget`, `RemovalOutcome`, `isPathUnder`, `collectMainRoots`, `scanWorktrees`, `batchRemovalTargets`, `removeWorktreesBatch`.
- `TranscriptPreview.kt`: `TranscriptPreview(lastPrompt, lastReply, promptCount)`, `truncatePreview`, `readTranscriptPreview(file, tailBytes, maxChunkBytes)` (tail-reading `.jsonl` via `FileChannel` off the EDT, skipping `isSidechain`, `isMeta`, tool-only turns, and `<synthetic>` replies).
- `GitFacts.kt`: `class GitFacts(file)` with `read(sessions, progress): Map<String, Result<SessionGit>>`, blocking, newest session first, `progress` getting the sessions each git read completes; cached per work tree root and per (root, branch), loaded from `file` (`~/.my-air/dashboard-git.json`) at the first read and written back after a read that ran git.
- `DashboardFiles.kt`: `DashboardVirtualFile` (`SingleTabFile`), `DashboardFileSystem` (`myair-dashboard://sessions`), `DashboardFiles` (application service), `OpenDashboardAction` (`openSingleTab`).
- `DashboardParts.kt`: semantic Light/Dark palette tokens, `VerticalScrollPanel`, `StatusPill`, `ProjectDot`, `LensTabButton`, `FlightCounterChip`, `FilterPill`, `SelectableRowPanel`, `sessionListRow` (includes high/critical context `% ctx` pill without affecting `Chip` or Cleanup partitioning), `attentionListRow`, `listSectionHeader`, `areaGroupHeader`, `inspectorCard`, `wrappedText`, `thinDivider`, `subscribeAppearance`.
- `DashboardEditor.kt`: `DashboardEditorProvider` (`myair-dashboard`) and `DashboardEditor` (Flight Strip, 3 lenses, cross-surface `Pulse` for plans/reviews/scheduled tasks, `Settle & remove clean worktrees`, `Clean Up Worktrees...` opening the unified `WorktreeCleanupDialog`, and `Orphaned Worktrees`, Master–Detail splitter, Live Triage Inspector for all item types including `Context & Usage` card and `Distill & Continue ▾` action, `Start Review`, keyboard navigation, single-session `Analyze (A)`, filtered `Analyze visible`).
- `Analyses.kt`: `Verdict`, `Analysis`, `AnalysisStore` (`~/.my-air/analysis/<sessionId>.json`).
- `Digest.kt`: `Excerpt`, `excerptOf`, `digestOf`.
- `Analyzer.kt`: `ANALYSIS_SCHEMA`, `analysisPrompt`, `analysisArgs`, `parseAnalysis`, `analyze`, `analyzeSession`, `AnalysisRun`.
