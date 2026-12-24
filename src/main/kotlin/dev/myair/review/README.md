# dev.myair.review

## Overview

Review folders: the application service that reads and writes `~/.my-air/reviews/<folderId>/review.json`, the review operations agents and the panel apply, reviewer prompts and starts, and the mirror of a review into its linked plan. The model and the files (`BranchReview`, `ReviewFiles`, `ReviewProfileStore`) are in `dev.myair.store`; the tab and New Review are in `dev.myair.reviewview`. `ReviewServiceStartup` (`plugin.xml`, `postStartupActivity`) creates the service, and `my-air-mcp.xml` names `dev.myair.mcp.ReviewMcpToolset`.

## Interface

- `ReviewService.kt`:
  - `@Service(APP) class ReviewService`, with `reviews`, `readable`, `onDiskIds`, `liveJobs`, `facts`, `review(folderId)`, `file(folderId)`, `subscribe(parent, listener)`, `watchGit(folderId, parent)`, `update(folderId, op)`, `moveManagers(switched)`, `create(folderId, review)` and `refresh()`.
  - `data class ReviewGit`, `class ReviewServiceStartup`.
  - Pure: `jobSessions(live)`, `managedReviewFolder(reviews, sessionId)`, `learnSessions(review, jobs)`, `onDisk(all)`, `inStructure(all, structure)`, `linkedPlan(review, structure)`, `mirrorDue(review, structure, liveJobs)`, `readGit(review)`, `baseProblem(review)`, `storeBase(review, base)` (check, then `branch.<branch>.myAirBase`), `data class GitStamp`, `gitStamp(review, reviewFile)`, `readGits(reviews, reviewFile, lastStamps, lastFacts)`.
- `ReviewFacts.kt`: `enum RunStatus` (`running`, `waiting`, `stopped`, `reported`, `failed`, each with its panel `text`), `runStatus(run, liveJobs)`, `maybeFixed(finding, changed)`, `blockerCount(review)`, `toDecide(review)`, `reviewedCommit(review)`, `data class Precision`, `precision(reviews)`.
- `ReviewChanges.kt`: the `BranchReview` edits `setState`, `setSummary`, `setChapters`, `setViewed`, `toggleViewed`, `setPr`, `setBase`, `acceptIfOpen` (Fix with Claude), `addQuestion`, `resolveQuestion`, `addRun`, `setJob`, `setSession`, `removeRun`, and `object ReviewChanges` with `apply(review, changes)` (the JSON change list, including `set_chapters` optional `ranges` and `set_viewed`) and `report(review, run, commit, findings, questions, now)`.
- `ReviewLenses.kt`: `data class ReviewCoverage`, `Chapter.coveredFiles()`, `Chapter.rangesFor(file)`, `formatChapterRanges(ranges)`, `explainedFiles(review)`, `uncategorizedFiles(review, changedPaths)`, `reviewCoverage(review, changedPaths)`.
- `SemanticDiff.kt`: `enum DiffNoiseTag` (`LOCKFILE`, `GENERATED`, `TEST`, `DOCS`, `IMPORTS_ONLY`, `FORMATTING_ONLY`, `DELETED_BODY`), `data class SemanticFileInfo`, `classifyFilePath(...)`, `classifyHunkLines(...)`, `classifyUnifiedPatch(patch)` (pure semantic noise classifier, enriched off-EDT by IntelliJ PSI in `reviewview/PsiSemanticDiff.kt`).
- `Findings.kt`: `data class IncomingFinding`, `mergeFindings(review, run, commit, incoming)`.
- `ReviewJson.kt`: `reviewJson(structure, folderId, review, git, liveJobs)` (the text `my_air_review_get` returns: the folder and the linked plan as paths, plus `viewed`, `uncategorized`, and `coverage`), `reviewApplyJson(structure, folderId, review, applied)`, and `reviewStartJson(structure, folderId, review)`.
- `ReviewMirror.kt`: `data class Mirror(changes, blockers)`, `mirrorToPlan(review, plan, liveJobs)`.
- `ReviewPrompts.kt`: `reviewerPrompt` (base, merge base, head, range with its `RangeSize`), `reviewManagerPrompt`, `REVIEW_MANAGER_FIRST_MESSAGE` (a new manager's first message), `reviewerArgs` (both texts as `windowsArgument`, so their quotes reach `claude`), `parseJobId`, `rangeFor` (throws on an empty range), `runProblem` (why Run is disabled).
- `Reviewers.kt`: `object Reviewers` with `start(dir, args, profile)`, which runs `claude --bg` with the Claude profile's environment (`profileEnv`) and returns the job id.
- `QuickReview.kt`: `data class QuickReviewPreflight`, `classifyQuickReviewFiles(paths, filterNoise)`, `buildQuickReviewPreflight(...)`, `quickReviewAgentsJson(reviewers)`, `quickReviewConductorSystemPrompt(...)`, `quickReviewFirstMessage(preflight)`, `quickReviewClaudeArgs(...)`, and `quickReviewTabTitle(branch, prNumber)`.

## Invariants

- `ReviewService` state (`reviews`, `facts`, the listeners) is touched on the EDT only; reads run on one background thread and only the latest lands. It is the only writer of `review.json`.
- `reviews` holds only folders of the structure; a `review.json` that cannot be read is a failed `Result`, never skipped.
- Git is read only for the reviews an open review tab watches (`watchGit`), again only when their `GitStamp` (HEAD, the ref it names, `packed-refs`, the index, the repository's `config`, `review.json`, the files the findings name) changed, and by `my_air_review_get`/`my_air_review_apply` on each call, off the EDT; `facts` and the stamps are kept in step. The tree and the plan mirror read no git. `readGit` counts changes against the review's `base` and is an error while the work tree has another branch than the review's checked out; a base whose merge base with HEAD is HEAD is the problem `Base <ref> already contains <branch>: nothing to review` (not `Git.state`'s, which Session Context reads). `ReviewGit` also carries `storedBase` (`myAirBase`), `range` (`<merge base>..<head>`) and its `size`, the last two null while there is a problem.
- A report's commit must be the end of its run's range (`ReviewChanges.report`), which the reviewer's prompt names.
- `claude --bg` ignores `--session-id`, so a run's session is learned from the registry by its job id (`learnSessions`) and filed in the review folder.
- The plan mirror is computed inside the folders write, against the structure read from disk there, and the review is written there before the structure, so the plan never holds a blocker the review does not map; a mirror that does not converge throws. `moveManagers` writes without the mirror, after the folders `carryOver` of a `/clear`.
- A review folder holds no plan and lies in no review or plan folder: `ClaudeSessionsService.updateFolders` runs `refuseKindPlacement` (`folders/KindPlacement.kt`, which also holds the canvas rules) on every structure write (MCP, drag and drop, Turn into Plan, New Review), over the folder ids of every `review.json` on disk; only placements new in the write count. The drop target and Turn into Plan are disabled where it would refuse.
- `parseJobId` takes the first line that is `backgrounded · <8 hex>`, with the session's name after it when it has one, and throws when there is none.
