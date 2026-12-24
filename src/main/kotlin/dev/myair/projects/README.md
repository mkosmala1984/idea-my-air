# dev.myair.projects

## Overview

Claude projects: a plan folder whose manager (the coordinator) runs the plan's tasks as threads. A thread is a background `claude` (`--bg`) in a worktree and branch of its own; its `Stop` hook leaves its last message as a report in an inbox on disk, and a hook waiting beside the coordinator wakes it with the reports. A plan folder is a project when `~/.my-air/projects/<folderId>/project.json` exists; the data model and file store (`ClaudeProject`, `ThreadRecord`, `ThreadReport`, `ProjectNote`, `ProjectFiles`) live in `store/ClaudeProjects.kt`, the MCP tools in `mcp/ProjectsMcpToolset.kt`. Design: `docs/superpowers/specs/2026-12-24-claude-projects-design.md`. There is no UI yet.

## Interface

- `Threads.kt` (pure): `ThreadState` with its `ThreadGroup`, `ThreadView` (`runs`), `threadView(thread, task, live, report, changed, now)`, `Map<String, LiveSession>.ofThread(thread)`, `THREAD_START_LIMIT` (120 s); `ThreadRequest`, `threadStart(path, project, task, threads, request)` giving a `ThreadStart` (`Refused`, `Wake`, `New`); `threadBranch(task, title)`, `threadName(task)`, `threadArgs(...)`, `wakeArgs(session, prompt)`.
- `ProjectHooks.kt` (pure): `reportHook(inbox, task)` and `reportScript`, `waiterHook(script)` and `waiterScript(projectDir, folderId, name, managers)`, `REPORT_CHARS`.
- `ProjectPrompts.kt` (pure): `coordinatorPrompt(path, project, notes, memoryDir)`, `threadPrompt(path, thread, notes, memoryDir)`; both follow `planPrompt` in the session's system prompt.
- `ProjectChanges.kt` (pure): `ProjectChanges.parse(changes)` into `ProjectChange` (`Settings`, `Remember`, `Forget`, `StopThread`).
- `ProjectsService.kt`: `threadViews(...)`, `settleThreads(...)` and `holdsCoordinator(project, threads)` (no IDE services), `@Service(APP) class ProjectsService` with `projects`, `project(folderId)`, `threads(folderId)`, `notes`, `memoryDir`, `held()`, `coordinatorHook(folderId)`, `coordinatorPrompt(folderId)`, `start(folderId, task, request)`, `stop(folderId, task)`, `apply(folderId, changes)`, `changed(thread)`, `subscribe`, `refresh`; `ProjectsServiceStartup` (`postStartupActivity` in `plugin.xml`).

## Invariants

- One task has at most one thread. The decision to start or wake it and the write of its record happen under the project's lock, so two IDEs never start one task twice or pass `maxThreads`.
- Waking passes no flag but `--bg --resume`: with any other, claude starts a copy under a new session id. The thread keeps the settings and system prompt files it was started with, so they stay on disk.
- A report lies in exactly one of `inbox/`, `inbox/delivering/` and `inbox/delivered/`. One handed to a claude that ended before the next hook ran goes back to `inbox/`.
- Only the session `plan-managers.json` names as the plan's manager is given reports, and none while the project is paused.
- A hook's command is at most 8191 characters (`powershellCommand` checks it): claude refuses a longer one and, on `UserPromptSubmit`, the prompt with it. So the waiter's script lies in `waiter.ps1`.
- A failed start is kept in the thread's record and never retried by itself. A thread that ends without a report gets a failed one from whichever IDE notices first.
- `ProjectsService` state is touched on the EDT only; files, git and `claude` run off it.

## Verification

- `./gradlew test --tests 'dev.myair.projects.*' --tests 'dev.myair.store.ClaudeProjectsTest'` (`ProjectHooksTest` runs the scripts as real PowerShell processes, about 25 s)
- In the sandbox IDE a coordinator reaches the tools only when its `idea` MCP server is the sandbox's: run it in a directory whose `.mcp.json` names the sandbox's port.
