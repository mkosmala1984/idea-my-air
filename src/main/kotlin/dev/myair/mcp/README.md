# dev.myair.mcp

## Overview

The My Air tools offered to agents through the IDE's MCP server. They cover finding sessions, starting a session, reading and changing folders, plans, plan managers, undo snapshots, session briefs, reviews and canvases. Four toolsets are registered in `src/main/resources/META-INF/my-air-mcp.xml`, which `plugin.xml` loads through an optional `<depends>` on `com.intellij.mcpServer`. Without the MCP server the rest of the plugin still works. The pure parts (paging and time bounds, preset merging, JSON output) are kept apart from the toolsets so they can be tested.

## Interface

- `FoldersMcpToolset.kt`, `class FoldersMcpToolset : McpToolset`:
  - `my_air_sessions_find(since, until, query, folder, unfiled, offset, limit, include_prompts)`
  - `my_air_session_tail(session, limit)`
  - `my_air_session_start(prompt, dir, model, effort, add_dirs, worktree, base, branch, plan_task, preset, folder, profile)`
  - `my_air_session_resume(session, prompt)`
  - `my_air_folders_get(include_sessions)`
  - `my_air_folders_apply(changes, full)`
  - `my_air_plan_get(dir, plan, compact, status, milestone, task)`
  - `my_air_plan_apply(plan, changes, full)`
  - `my_air_plan_set_manager(plan, session)`
  - `my_air_canvas_set_manager(folder, session)`
  - `my_air_history_list(plan)`
  - `my_air_history_restore(name, plan)`
- `BriefMcpToolset.kt`, `class BriefMcpToolset : McpToolset`:
  - `my_air_set_brief(goal, tasks, plan_task, folder, title)`
- `ReviewMcpToolset.kt`, `class ReviewMcpToolset : McpToolset`, each tool naming the review folder by its id, else its path; get reads git off the EDT, apply returns a compact summary unless `full` is true:
  - `my_air_review_start(branch, dir, base, pr, place, profile)`
  - `my_air_review_get(folder)`
  - `my_air_review_apply(folder, changes, full)`
  - `my_air_review_report(folder, run, commit, findings, questions)`
- `CanvasMcpToolset.kt`, `class CanvasMcpToolset : McpToolset`, each tool but the last naming the canvas folder by its id, else its path (`withCanvas`):
  - `my_air_canvas_show(folder, openui, title, snapshot)`
  - `my_air_canvas_patch(folder, frame, patch, expect, snapshot)`
  - `my_air_canvas_get(folder, frame)`
  - `my_air_canvas_apply(folder, changes, full)`
  - `my_air_canvas_language(components?)`
- `BotMcpToolset.kt`, `class BotMcpToolset : McpToolset`, each tool naming the bot folder by its id, else its path (`withBot`):
  - `my_air_bot_get(folder)`
  - `my_air_bot_soul_update(folder, content)`
  - `my_air_bot_memory_update(folder, mode, content)`
  - `my_air_bot_triggers_apply(folder, changes, full)`
  - `my_air_bot_run_now(folder, trigger, prompt)`
  - `my_air_bot_spawn_worker(folder, prompt, worktree, base, branch, model, effort)`
- `ProjectsMcpToolset.kt`, `class ProjectsMcpToolset : McpToolset`, each tool naming the project by its plan folder's path:
  - `my_air_project_get(plan)`
  - `my_air_project_create(plan, goal, dir, settings)`
  - `my_air_project_apply(plan, changes)`
  - `my_air_thread_start(plan, task, prompt, user_approved, dir, base, branch, model, effort)`
- `TraceMcpToolset.kt`, `class TraceMcpToolset : McpToolset` (registered in `my-air-mcp.xml`), local-only trace archaeology (never writes commit trailers or pushes notes):
  - `my_air_trace_blame(path, start_line?, end_line?, dir?)`
  - `my_air_trace_read(session, from_turn?, to_turn?, query?, include_tools?, event?)`
  - `my_air_trace_link(dir, commit, session)`
- `TraceJson.kt`: `traceBlameJson(...)`, `traceEventJson(...)`, `traceTurnsJson(...)`.
- `ProjectJson.kt`: `projectJson(...)`, `projectCreatedJson(...)`, `threadStartedJson(thread)`.
- `BotJson.kt`: `botGetJson(...)`, `botApplyJson(...)`, `botFileUpdatedJson(...)`.
- `CanvasJson.kt`: `resolveCanvasFolder(structure, canvases, folder)`, `data class CanvasCheck(...)`, `data class CanvasSnapshot(file, note)`, `canvasShowJson(...)`, `canvasGetJson(...)`, `canvasApplyJson(...)`.
- `SessionSearch.kt`:
  - `data class SessionPage(total, offset, sessions, snippets)`
  - `fun findSessions(...)`
  - `fun timeBound(text, now, end)`
  - Constants `DEFAULT_LIMIT = 20`, `MAX_LIMIT = 100` and `PROMPT_CHARS = 300`.
- `SessionStart.kt`:
  - `fun sessionStartPreset(saved, preset, dir, model, effort, addDirs, worktree, base, profile): Preset`
  - `fun firstMessage(start, prompt): String`
  - `fun SessionFolders.requireTask(id): Pair<Folder, PlanTask>`
- `McpJson.kt`, compact JSON (no pretty-print, nulls/empty lists omitted) shapes of the tool results:
  - `startedJson`, `resumedJson`, `sessionTailJson`
  - `SessionPage.toJson` (with `liveStatus`, optional `prompts`)
  - `SessionFolders.treeJson(reviews, canvases, includeSessions)` and `foldersApplyJson`
  - `StructureHistory.toJson`, `PlanFilesStore.historyJson`
  - `managerSetJson`, `canvasManagerSetJson`
  - `SessionFolders.planJson`, `SessionFolders.plansJson`, `SessionFolders.planApplyJson`

## Invariants

- Class names in `my-air-mcp.xml` are resolved only at runtime. Renaming or moving a toolset requires updating that file.
- All four toolsets set `isExperimental() = false`, since an experimental toolset may be hidden.
- `BriefMcpToolset.isEnabled()` follows `MyAirSettings.briefs`. `folder` and `title` are refused unless `MyAirSettings.fileSessions` is set.
- `FoldersMcpToolset` reads and changes the state of `ClaudeSessionsService` on the EDT (`onEdt`, `withFolders`), where it lives. `my_air_sessions_find` searches the conversation index on `Dispatchers.IO` first; `my_air_session_start` checks directories and builds the arguments outside the EDT and runs git on `Dispatchers.IO`.
  - `withFolders` reports `foldersError` instead of working on an unreadable `structure.json`.
- The tools never ask the user anything. Agent input errors reach the agent as `McpExpectedError`:
  - an `IllegalArgumentException`;
  - a `dev.myair.actions.GitFailure`, whose message carries git's stderr;
  - a snapshot that does not parse, in `my_air_history_restore`.
- `findSessions` validates its input:
  - it refuses `folder` together with `unfiled=true`;
  - `limit` must be in `1..MAX_LIMIT`, and `offset` must be `>= 0`;
  - `since` and `until` are inclusive, and an `until` date covers the whole day (`timeBound`).
- `sessionStartPreset`:
  - throws on a `preset` name that is unknown, and takes a configuration's first model and effort pair (`firstVariant`);
  - takes `profile` when given, else the configuration's;
  - requires `base` whenever the result has a worktree;
  - drops the preset's base when `worktree=false`.
- `my_air_session_start` refuses a `branch` without a worktree, a `folder` with no working or bound directory at or above it, directories that do not exist, an unreadable `presets.json` when a `preset` is named, and a profile not listed (`ProfileStore.byName`; none given: `default`), which it passes to `startNew`.
- `my_air_session_resume` refuses (`ResumeRefused`) what `resumeRefusal` (`editor/SessionResume.kt`) names: a session that runs anywhere, an idle one and a background job included, an unknown one, one shown by another IDE or by an Air tab; also a blank prompt, a directory that is gone, and a start that failed or was not seen to happen.
- `requireTask` lists the open tasks when an id is unknown.
- `planJson` and `plansJson` require a plan folder (`checkNotNull(folder.plan)`). Milestones carry `progress`; tasks are listed with their sessions, newest first, each with its live `status` (null without a process). `manager` is the plan's entry in `plan-managers.json`, null without one. The plan JSON also gives `constraints`, `questions` (`Q<n>` with `resolved`), `decisions` (`D<n>` with `status` `active`/`revoked`), `requirements` (each with its derived `status`) and `review` with its blockers; `my_air_plan_apply` takes the ops of `PlanChanges`, among them `add_question`, `add_requirement` and `add_evidence`. `my_air_plan_get(dir)` also lists plan folders whose `workdir` holds `dir` (`SessionFolders.planFoldersOf`).
- `managerSetJson` adds a `hint` (set the plan's `workdir`) only when the manager's cwd lies outside the plan's `dirs` and `workdir`.
- `my_air_plan_set_manager` refuses, before changing anything, what `managerRefusal` (`planview/PlanFiles.kt`) names: a session managing a plan already, or a review, unknown (neither scanned nor running here), run by a background job, running outside this IDE, or still starting here.

## Side Effects

- `my_air_folders_apply` and `my_air_plan_apply` write `structure.json` through `ClaudeSessionsService.updateFolders(ChangeSource.MCP)`. `my_air_history_restore` writes it with `ChangeSource.RESTORE`. Each write snapshots the replaced version (see `src/main/kotlin/dev/myair/folders/StructureStore.kt`).
- `my_air_set_brief` stores nothing about the session. The call and its result land in the calling session's transcript. It only creates a missing folder, through `updateFolders(ChangeSource.BRIEF)` with `briefFolder`.
- `my_air_session_start`:
  - reads `~/.my-air/presets.json` (`PresetStore.INSTANCE`) when a `preset` is named;
  - for a worktree, runs `git` on `Dispatchers.IO` (`Git.repo`, `createWorktree`), which creates a worktree and possibly a branch, then records the base (`rememberBase`);
  - opens a new session tab in the calling project (`ClaudeSessionOpener.startNew`), and so starts a `claude` process.
- `my_air_session_resume` opens or focuses the session's tab, or the tab of the folder it manages (`resumeSession`), and so starts a `claude` process that is given the prompt.
- `my_air_review_apply` stores a changed base as `branch.<branch>.myAirBase` on `Dispatchers.IO` (`storeBase`, refused with its reason), then writes `review.json` (`ReviewService.update`), then calls `ActiveSession.baseStored()`.
- `my_air_canvas_show` writes `canvas.json` (`CanvasService.update` with `addFrame`) first, so the frame is stored whatever the check says, also an invalid one; then it has a canvas page of this IDE (`CanvasRenderers.validator`) parse the document, waiting at most 5 s off the EDT. Without a page, on the timeout or when the page's tab closes first, the result says `validated: false` with a `note`. `my_air_canvas_apply` writes `canvas.json` through `CanvasService.update` (`CanvasChanges.apply`, all or none). The canvas tools do not know their caller; any session may write to any canvas.
- `my_air_review_report` refuses a `commit` that is not 7 to 40 lowercase hex characters, then writes `review.json` (`ReviewService.update`).
- `my_air_plan_set_manager`:
  - files the session in the plan folder (`updateFolders(ChangeSource.MCP)`) and stores it in `~/.my-air/plan-managers.json` (`PlanFiles.adopt`), which the folder history does not cover;
  - detaches the previous manager's process (`SessionTerminals.detach`), rebinds every open plan tab of the plan in this IDE (`PlanEditor.showManager`), opens the plan tab in the calling project, sends a running session `planPrompt(manager = true)` (without a process, it goes after `--` as the first prompt of the manager's next start) and closes its own tab.
- `my_air_folders_apply` writes `structure.json` first, then an empty `canvas.json` (no manager) for every canvas folder the list made (`CanvasService.create`).
- `my_air_session_start` with `folder` a canvas folder whose canvas has no manager makes the new session its manager (`CanvasTabs.adopt`, the first message as the manager's first arguments) and opens the canvas tab instead of a session tab; without `dir` or a directory of the folder it runs in the IDE project's directory, and `plan_task` is refused.
- `my_air_canvas_set_manager` refuses what `managerRefusal` names, as `my_air_plan_set_manager` does (shared `handover`), then `CanvasTabs.adopt`, sends a running session `canvasHandoverMessage` and closes its own tab (`finishHandover`).
- The read tools have no side effects: `my_air_sessions_find`, `my_air_folders_get`, `my_air_plan_get`, `my_air_history_list`, `my_air_review_get`, `my_air_canvas_get` and `my_air_canvas_language`. `my_air_history_list` parses each snapshot file; `my_air_review_get` runs git.

## Verification

- Run: `./gradlew test --tests 'dev.myair.mcp.*'`
