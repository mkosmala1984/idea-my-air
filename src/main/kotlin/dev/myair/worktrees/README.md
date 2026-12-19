# worktrees

## Overview

Dedicated single-tab Worktrees Manager (`myair-worktrees://manager`) in a Master–Detail layout ("Worktree Triage Deck") for inspecting linked git worktrees across projects, reviewing uncommitted changes and attached Claude sessions, and safely removing or stashing worktrees. Replaces the modal `WorktreeCleanupDialog`.

## Interface

- `WorktreeInventoryModel.kt` (pure, no IDE dependencies): `SafetyVerdict` (`SAFE`, `REVIEW`, `ACTIVE`), `WorktreeFilter`, `WorktreeGrouping`, `WorktreeSort`, `FileImportanceHint`, `DirtyFileInfo`, `AttachedSessionInfo`, `SessionSummary`, `WorktreeGitDetails`, `WorktreeItem`, `classifyFileHint`, `filterWorktreeItems`, `sortWorktreeItems`, `formatBytes`, `computeDiskSizeBytes`.
- `WorktreeScanner.kt` (off-EDT, no IDE service dependencies): `WorktreeScanInputs`, `WorktreeListingResult`, `listWorktreesFast`, `inspectWorktreeDetails`, `enrichWorktreesProgressive`, `internal buildSessionSummary`.
- `WorktreeActions.kt` (off-EDT, no IDE service dependencies): `RemovalMode` (`SAFE`, `STASH_AND_REMOVE`, `FORCE_DISCARD`), `WorktreeRemovalInstruction`, `WorktreeRemovalOutcome`, `WorktreeRemovalReport`, `executeWorktreeRemovals` (parallel clean checks, O(1) atomic move into sibling `.myair-trash/`, single `git worktree prune` per repo, cached branch deletion), `deleteMovedWorktreeAsync`, `deleteTreeSafely`.
- `WorktreeDiffAnalyzer.kt`: `DiffImportance` (`DISPOSABLE`, `UNCERTAIN`, `IMPORTANT`), `DiffAssessment`, `DIFF_ASSESSMENT_SCHEMA`, `diffAssessmentPrompt`, `diffAssessmentArgs`, `parseDiffAssessment`, `assessWorktreeDiff` (Haiku structured JSON assessment of uncommitted changes).
- `WorktreesFiles.kt`: `WorktreeFocusRequest`, `WorktreesVirtualFile` (`SingleTabFile`), `WorktreesFileSystem` (`myair-worktrees`), `WorktreesFiles`, `openWorktreesManager`, `OpenWorktreesAction` (`dev.myair.CleanUpWorktrees` in `plugin.xml`).
- `WorktreesEditor.kt`: `WorktreesEditorProvider`, `WorktreesEditor`.
- `WorktreesParts.kt`: `VerticalTrackPanel`, `StatusPill`, `FilterPillButton`, `InspectorCard`, `sectionHeaderLabel`.
