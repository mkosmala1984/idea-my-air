# worktrees

## Overview

Dedicated single-tab Worktrees Manager (`myair-worktrees://manager`) in a Master–Detail layout ("Worktree Triage Deck") for inspecting linked git worktrees across projects, reviewing uncommitted changes and attached Claude sessions, and safely removing or stashing worktrees. Replaces the modal `WorktreeCleanupDialog`.

## Interface

- `WorktreeInventoryModel.kt` (pure, no IDE dependencies): `SafetyVerdict` (`SAFE`, `REVIEW`, `ACTIVE`), `WorktreeFilter`, `WorktreeGrouping`, `WorktreeSort`, `FileImportanceHint`, `DirtyFileInfo`, `AttachedSessionInfo`, `SessionSummary`, `WorktreeGitDetails`, `WorktreeItem`, `classifyFileHint`, `filterWorktreeItems`, `sortWorktreeItems`, `formatBytes`, `computeDiskSizeBytes`.
- `WorktreeScanner.kt` (off-EDT, no IDE service dependencies): `WorktreeScanInputs`, `WorktreeListingResult`, `listWorktreesFast`, `worktreeItem`, `rereadWorktrees`, `inspectWorktreeDetails`, `enrichWorktreesProgressive`, `internal buildSessionSummary`.
- `WorktreeActions.kt` (off-EDT, no IDE service dependencies): `RemovalMode` (`SAFE`, `STASH_AND_REMOVE`, `FORCE_DISCARD`), `WorktreeRemovalInstruction` (`accepted`: what the user agreed to lose; `lost`), `WorktreeRemovalOutcome`, `WorktreeRemovalReport`, `RemovalQuestion` (`going`, `loses`, `text`), `RemovalText`, `RemovalRow`, `removalProblems(report)`, `executeWorktreeRemovals` (reads each worktree again and leaves any with an unaccepted loss, moves it into a sibling `.myair-trash/`, drops git's record of that one, deletes merged branches), `deleteMovedWorktreeAsync`, `deleteTreeSafely`.
- `WorktreeRemovalFlow.kt`: `removeWorktreesAsking(project, instructions, acceptLosses, alwaysAsk, stale, done)`, the one way the user removes worktrees, from here and from the dashboard; `worktreeScanInputs(mainRoots)`.
- `RemovalDialog.kt`: `RemovalDialog`, which shows a `RemovalText`.
- `WorktreeDiffAnalyzer.kt`: `DiffImportance` (`DISPOSABLE`, `UNCERTAIN`, `IMPORTANT`), `DiffAssessment`, `DIFF_ASSESSMENT_SCHEMA`, `diffAssessmentPrompt`, `diffAssessmentArgs`, `parseDiffAssessment`, `assessWorktreeDiff` (Haiku structured JSON assessment of uncommitted changes).
- `WorktreesFiles.kt`: `WorktreeFocusRequest`, `WorktreesVirtualFile` (`SingleTabFile`), `WorktreesFileSystem` (`myair-worktrees`), `WorktreesFiles`, `openWorktreesManager`, `OpenWorktreesAction` (`dev.myair.CleanUpWorktrees` in `plugin.xml`).
- `WorktreesEditor.kt`: `WorktreesEditorProvider`, `WorktreesEditor`.
- `WorktreesParts.kt`: `VerticalTrackPanel`, `StatusPill`, `FilterPillButton`, `InspectorCard`, `sectionHeaderLabel`.
