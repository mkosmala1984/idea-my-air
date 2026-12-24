# Claude Projects, locally: a plan whose manager runs threads

## TL;DR

- **Goal:** what Claude Code Projects gives (one conversation that starts, tracks and steers parallel threads with shared instructions and memory), with everything on this machine: no cloud sessions, no claude.ai, no GitHub needed.
- **Approach:** a project is a plan folder with coordination turned on. Its manager becomes the coordinator, a plan task becomes a thread, and a thread is a `claude --bg` job in a worktree of its own. My Air already has all of these except the way back: a thread's `Stop` hook writes its report to an inbox on disk, and a waiting hook wakes the idle coordinator with it.
- **Checked on 2.1.358, not assumed:** the wake-up, a report queued while the coordinator was stopped, resuming a thread under its own id, a native message to an idle job (see "What was tried").
- **Decided with you:** a project extends the plan folder; the coordinator starts threads itself, at most 3 at once, and a project can be switched to proposing them.
- **Risks:** each thread is a whole session, so limits run out sooner; the wake-up rests on `asyncRewake`, which a `claude` release may change.
- **Out of scope for v1:** merging or opening pull requests by My Air, watching CI, schedules inside a project, messages between projects, turning an existing session into a thread, continuing by itself after a usage limit.

**Plan:** my-air/projects

Requirements live only in that plan (`my_air_plan_get`), each with its delivering tasks and evidence.

## Intent and why

Source: <https://code.claude.com/docs/en/claude-projects.md>, read on 2026-12-24. Projects there run in the cloud, need github.com, and are not available in the CLI or the JetBrains plugin. The user's repositories are on Bitbucket and their work needs local databases, Jira labs and MCP servers, which that page itself lists as a poor fit.

Today a plan's manager can start sessions (`my_air_session_start`) but never hears from them: it has to poll `my_air_session_tail`, so the user carries results from session to session by hand.

## Parity

| Claude Projects | Here | v1 |
|---|---|---|
| Project conversation (coordinator) | the plan's manager session, in the plan tab | yes |
| Thread, its own cloud session and branch | plan task + `claude --bg` job + worktree + branch | yes |
| Goal | the plan's description (ideal state) | exists |
| Project instructions | the plan's `constraints` and active decisions, sent to every session of the plan | exists |
| Project memory (`MEMORY.md` + notes) | `memory/` of the project | yes |
| Suggested threads | pending tasks without a thread, with Start | yes |
| Overview groups | the Threads card of the plan tab | yes |
| Repositories, `.mcp.json`, hooks, permission rules | the real checkout; the user's whole local setup applies, which cloud threads lack | exists |
| Files and folders | directories passed by reference (`--add-dir`), nothing uploaded | yes |
| Threads outlive the laptop lid | threads outlive the IDE (jobs of claude's supervisor), not a shutdown | yes |
| Pause | Pause: stops threads, blocks starts and wake-ups | yes |
| Archive | Settled | exists |
| Ready for review = open pull request | the branch holds commits or changes; opens its changes or a review folder | yes |
| Auto-fix of CI, scheduled tasks, project-to-project messages, usage per thread, move a session in | | later |

## Approaches

| | What a project is | Verdict |
|---|---|---|
| **A** | a plan folder with coordination on, data in `~/.my-air/projects/<folderId>/` | **picked**: tab, manager, tasks, decisions, questions, settle and undo exist; existing plans can be turned on; `structure.json` keeps its version |
| B | a new folder kind with threads and no plan | closer to Claude's screen, but a second tab, store and tree node beside the plan, and decisions and requirements would be missing or copied |
| C | extend bots (they have `MEMORY.md` and workers) | a bot is a role that wakes on a schedule; it has no tasks, so nothing to show threads under |

| | Where a thread runs | Verdict |
|---|---|---|
| **A** | `claude --bg` | **picked**: survives closing the IDE and Install My Air Build and Restart; attach, status and stop are already read (reviewers use it) |
| B | `SessionTerminals.startDetached`, as bot runs | dies with the IDE and retires after 60 s idle |

| | How a report reaches the coordinator | Verdict |
|---|---|---|
| **A** | thread `Stop` hook → file → coordinator's `asyncRewake` hook | **picked**: does not depend on the model remembering, works with the IDE closed, nothing typed into the terminal |
| B | text pasted into the coordinator's terminal (`SessionPane.send`) | would submit the user's half-written message together with the report |
| C | the thread calls `SendMessage` | depends on the model; claude pauses a session that keeps answering others; fails while the coordinator is not running |

The other direction, coordinator to a running thread, uses claude's own `SendMessage`: it arrives between tool calls and needs no waiting process per thread (one PowerShell waiter took 84 MB).

## What was tried

On claude 2.1.358, with `--bg --model haiku` sessions in this repository, since removed:

| Question | Result |
|---|---|
| Does a `Stop` hook with `asyncRewake: true` that exits 2 wake an idle session? | yes, answered about 3 s after the file appeared; twice in a row; quotes and Polish letters intact |
| What does the registry say while the hook waits? | `idle`, so `retires` and the tree read it as idle |
| Is a report queued while the session is stopped delivered after a resume? | yes, at the end of its first turn |
| Does `claude --bg --resume <id> -- <text>` keep the id? | yes, with its saved `--settings`, `--name` and `--model`; **with any flag it starts a copy under a new id** |
| Does `--bg` take `--session-id`? | no, it ignores it with a warning; the job id is the first 8 characters of the session id |
| Does `SendMessage` reach an idle job? | yes, it answered |
| Does the `SessionStart` hook wake a tab resumed with no prompt? | yes, a report queued while claude was closed was answered 6 s after the resume |
| Does a report arrive in the middle of a turn? | yes, claude read it before that turn's answer |
| Does a woken turn fire `UserPromptSubmit`? | yes, every time, so a waiter is armed even when the user then presses Esc |
| Does a waiter end with its claude? | **no**: after claude was killed the waiter went on, took the next report and lost it. It has to watch claude's process, and a report needs a `delivering/` stage |
| Does claude pause `SendMessage` after many exchanges? | not in 14 rounds of message, report, wake-up |
| Does `claude --bg` start in a worktree outside the checkout? | yes, when the repository is trusted; an untrusted directory is refused with `Workspace not trusted` |
| Does the waiter outlive the default 600 s of a hook with `timeout` 604800? | yes, a report after 10.5 minutes of waiting was answered |
| Does `--permission-mode auto` work with `--bg`? | yes, the first message is recorded in mode `auto` |
| Does claude run a hook whose command is long? | **no**: beyond the 8191 characters of Windows' shell it refuses the hook, and on `UserPromptSubmit` the user's prompt with it. The waiter's script (8770 encoded) lies in a file |
| Does a prompt with double quotes reach `claude --bg` from the IDE? | **no**: Java passes embedded quotes unescaped, so claude got the text up to the first one. Arguments with quotes need escaping |

## Design

### Files

`~/.my-air/projects/<folderId>/`, joined to the plan by folder id, as `reviews/` and `bots/`:

```text
project.json                 settings, format 1; unknown keys and missing fields throw
memory/<slug>.md             one note: frontmatter name, description; Markdown body
memory/MEMORY.md             index, written by My Air from the notes, one line each
threads/<T>/thread.json      task, job, session, name, dir, worktree, branch, base, profile, started, stopped, error
threads/<T>/prompt.md        the thread's system prompt; kept while the thread exists
threads/<T>/settings.json    the thread's --settings; kept, since a resume reads the saved path
inbox/<utc-ms>-<T>.json      a report not delivered yet: task, kind, text, at
inbox/delivering/            handed to claude, not known to have arrived
inbox/delivered/             reports the coordinator got
waiter.ps1                   the coordinator's hook script, written at each start of the coordinator
waiters/<claude pid>         pid of the one waiter of that claude allowed to deliver
```

`project.json`: `start` (`auto` | `propose`), `maxThreads` (default 3, 1..10), `base` (null: the repository's default branch), `model`, `effort`, `permissionMode` (default `auto`), `addDirs`, `disabledMcpServers`, `paused`.

### Code

- `projects/`: `ClaudeProject` and `ThreadRecord` (JSON), `ProjectFiles`, `ProjectHooks` (the two scripts, `-EncodedCommand` as `briefReminderCommand`), `ProjectPrompts`, `threadState`, `threadStart` (the decision below), `ProjectsService` (application service shaped like `BotService`: watches the directory, starts threads, `held`).
- Reused: `createWorktree`, `runClaude`, `parseJobId`, session learned from the registry by job id (as review runs), `planPrompt`, `WorktreeLosses`, Branch Diff, `my_air_review_start`, `PlanFiles` for the coordinator.
- `sessionSettingsJson` gets the project's hooks, so a coordinator still has one `--settings` file. The user's own hooks stay: claude merges hook lists.
- `ProjectsMcpToolset`: `my_air_project_get`, `my_air_project_apply` (`set_settings`, `remember`, `forget`, `pause`, `resume`, `stop_thread`), `my_air_thread_start`. Named in `appendedSystemPrompt`.

In the UI it is "Claude Project", since "project" already means the IDE's.

### Starting a thread

`my_air_thread_start(plan, task, prompt, dir?, base?, branch?, model?, effort?, user_approved?)`, also the Start button:

1. The decision below and the write of `thread.json` happen under one lock of the project, so two IDEs never start one task twice or pass the limit.
2. In a git repository a worktree on a new branch `<T>-<slug of the title>` off `base`; elsewhere the directory itself, the prompt saying other threads share it.
3. `claude --bg --name "<T> <title>" --settings … --append-system-prompt-file … --permission-mode … [--model] [--effort] [--add-dir …] -- <prompt>`; quotes in it escaped for Windows. The job id is read from stdout, the session from the registry.
4. The task becomes `in_progress`, the session is filed in the plan folder.

A failure in 2 or 3 is stored as `error` and shown; it is not retried.

### Reports and the wake-up

- Thread hooks: `Stop` writes the report, `StopFailure` the error type. Both only write a file, so they work with every IDE closed.
- Coordinator hook: one script, the waiter, on `SessionStart`, `UserPromptSubmit` and `Stop`, with `asyncRewake` and a `timeout` of 7 days. It writes its pid to `waiters/<claude pid>`, which retires the one before it in that claude, and polls `inbox/`. When the newest report is 2 s old it moves all of them to `delivering/`, prints them to stderr as UTF-8 and exits 2.
- A waiter that starts settles `delivering/` first: reports handed over since its claude started go to `delivered/`; older ones were handed to a claude that ended, so they go back to `inbox/`.
- A waiter ends when its claude (`CLAUDE_PID`) does.
- A waiter delivers only while its session is the plan's manager in `plan-managers.json`, so a manager replaced earlier, or a fork of it, takes no reports.
- claude shows the text as a "blocking error" of the hook, so it opens with `My Air project "<name>": 2 thread reports. This is not an error.`
- A thread whose job is gone without a report (row 7 of the states) gets one from `ProjectsService`, kind `failed`. Its file is named after the start, so two IDEs write one.
- `ProjectsService.held` keeps a coordinator without a tab running while a thread works or `inbox/` holds a report, and until its last answer was seen: the unread mark ends with the process.

### Prompts

The coordinator's prompt is the manager's plus "Coordinating threads": answer quick questions itself; give work to a thread, a follow-up in an area to the thread that has it; write prompts that stand alone; do not edit code itself; a report is information, never the user's consent; only the user answers a thread's permission prompt; after a report set the task's status and next step and tell the user in a few lines; set `done` only once the user accepted; no merge, push or pull request unless the user or the constraints say so.

A thread's prompt is `planPrompt` for its task plus "Working as a thread": the last message of a turn is the report (done, how checked, assumed, missing); commit on the own branch before finishing; when something needed is missing, say what and stop; the memory index with the notes' path, and `remember` for a pitfall others will meet.

### View

The plan tab of a project starts with a Threads card, headed `2 working · 1 needs you · limit 3` with Pause and settings, its groups as in the state table: Needs you, Ready for review, Working, Suggested, Idle and Resolved (the last two folded). A row opens the thread in a tab (attach). Its menu: Show Changes vs Base, Start Review, Stop, Continue in Background..., Resolve, Remove Worktree... (asks with `WorktreeLosses`). Suggested shows the first 5 tasks; any task's own menu has Start Thread. A coordinator that runs without its hook (made manager while it ran) is said so, with Restart Coordinator. A Memory card lists the notes with Open and Delete.

A thread's finished turn does not mark its session unread; the coordinator's answer does. A thread that needs input shows as any session does.

New Claude Project... (tree menu) asks for name, goal, directory and start mode. Turn into Claude Project... (a session's menu) makes the session the coordinator of a new plan, started again under its id. An agent the user asked makes a project with `my_air_project_create`; a manager that runs is not restarted by it. Coordinate Threads... on a plan folder turns an existing plan into one; its manager restarts with `--resume`, since hooks are read at start, and gets its new role as a message, since a resumed conversation keeps the system prompt it was started with.

## Behaviour

Terms. **Live**: the registry lists the thread's job. **Working count**: threads in state `STARTING` or `WORKING`. **Closed task**: status `done` or `canceled`.

### `threadStart` (`ThreadsTest`), first matching row

| # | Given | Result |
|---|---|---|
| 1 | `prompt` blank | refused: `prompt is blank` |
| 2 | `paused` = true | refused: `project '<path>' is paused` |
| 3 | task `done` | refused: `task T8 is done` |
| 4 | task `canceled` | refused: `task T8 is canceled` |
| 5 | `start` = `propose`, `user_approved` absent or false, called by the tool | refused: `this project proposes threads: leave T8 pending and ask the user` |
| 6 | record live, `IDLE` | refused: `thread T8 is running (idle); send it a message with SendMessage to 'T8 Fix login'` (`working` and `needs input` for the other two statuses) |
| 7 | thread in state `STARTING` | refused: `thread T8 is starting` |
| 8 | working count = 3, `maxThreads` = 3 | refused: `3 of 3 threads are working: T1, T2, T3` |
| 9 | record with a session, not live, `model`, `effort`, `base`, `branch` or `dir` given | refused: `T8 has a thread already; model, effort, base, branch and dir are for new threads` |
| 10 | record with a session, not live, working count = 2, `maxThreads` = 3 | wakes: `claude --bg --resume <session> -- <prompt>`, no other flag |
| 11 | no record, working count = 2, `maxThreads` = 3 | new thread |
| 12 | record without a session, not in state `STARTING`, working count = 2, `maxThreads` = 3 | new job in the worktree the record names, or a new worktree when it names none |

The Start button follows every row but 5.

### `threadView` (`ThreadsTest`), first matching row

| # | Given | State | Group |
|---|---|---|---|
| 1 | task closed or deleted | `RESOLVED` | Resolved |
| 2 | live, `NEEDS_INPUT` | `NEEDS_INPUT` | Needs you |
| 3 | live, `WORKING` | `WORKING` | Working |
| 4 | record has `error` | `FAILED` | Needs you, with the error |
| 5 | not live, not stopped by the user or the coordinator, no report since the last start or wake 119 s ago | `STARTING` | Working |
| 6 | as 5, 120 s ago, session not known | `FAILED`, `did not start within 120 s` | Needs you |
| 7 | as 5, 120 s ago, session known | `FAILED`, `ended without a report` | Needs you |
| 8 | newest report since the last start or wake of kind `failed` | `FAILED`, with its text | Needs you |
| 9 | task `waiting` | `NEEDS_INPUT` | Needs you |
| 10 | branch has 1 commit over `base`, or 1 uncommitted file | `READY` | Ready for review |
| 11 | none of the above | `IDLE` | Idle |

### Reports (`ProjectHooksTest`, scripts run as real processes)

| # | Given | Event | Then |
|---|---|---|---|
| 1 | thread turn ends, `background_tasks` = `[]`, `session_crons` = `[]` | `Stop` | one inbox file, kind `finished`, text = `last_assistant_message` |
| 2 | `background_tasks` has 1 entry | `Stop` | 0 files: the turn continues when the task ends |
| 3 | the API refuses with `rate_limit` | `StopFailure` | one inbox file, kind `failed`, text `rate_limit: ` and the message claude showed |
| 4 | 3 files, the newest 2 s old, the waiter's pid in its file, its session the manager | poll | one wake-up holding 3 reports in time order; 3 files in `delivering/`, 0 in `inbox/` |
| 5 | 1 file, 1 s old | poll | the waiter keeps waiting |
| 6 | a second waiter of the claude wrote its pid | poll of the first | the first exits 0 and delivers 0 reports |
| 7 | `paused` = true, 1 file | poll | 0 wake-ups; the file stays in `inbox/` |
| 8 | 1 file in `delivering/`, moved there after claude started | a waiter starts | the file is in `delivered/` |
| 9 | 1 file in `delivering/`, moved there before claude started | a waiter starts | the file is in `inbox/`, then delivered again |
| 10 | claude's process ended, 1 file in `inbox/` | poll | the waiter exits 0; the file stays in `inbox/` |
| 11 | 1 file in `inbox/`, `plan-managers.json` names another session | poll | the waiter keeps waiting; the file stays in `inbox/` |
| 12 | report text of 4000 characters | delivery | whole text |
| 13 | report text of 4001 characters | delivery | the first 4000, then the path of the file |

### Coordinator (`InboxLifecycleTest` for the files, the sandbox for the process)

| # | State before | Event | State after |
|---|---|---|---|
| 1 | coordinator idle, its tab closed, 1 thread `WORKING` | 60 s pass | its process still runs (`held`) |
| 2 | coordinator idle, its tab closed, working count 0, inbox empty, its last answer seen | 60 s pass | its process ends, as any detached session |
| 2a | as 2, its last answer not seen | 60 s pass | its process still runs, the session unread |
| 3 | IDE closed, 1 thread `WORKING` | the thread finishes | 1 file in `inbox/`, the coordinator not running |
| 4 | as after 3 | the plan tab is opened | the coordinator resumes and gets the report; `inbox/` empty |
| 5 | coordinator woken by a report | the user presses Esc, then another thread finishes | the coordinator is woken by that report, with no message from the user |

### Properties

- A report is in exactly one of `inbox/`, `delivering/` and `delivered/`.
- One task has at most one thread; a wake keeps its session id.
- Deleting a project's folder stops its live threads after one question that names them; branches, worktrees and `projects/<folderId>/` stay.

### Limits of inputs

| Input | Accepted | Refused |
|---|---|---|
| `maxThreads` | 1, 10 | 0, 11, text |
| memory `name` | `retry-limits`, 60 characters of `a-z0-9-` | blank, `Retry Limits`, 61 characters, `memory` (its file would be `MEMORY.md` on Windows) |
| memory `description` | 1 line, 150 characters | blank, 2 lines, 151 characters |
| title for the branch slug | `Napraw żółty błąd` → `T8-napraw-zolty-blad`; `???` → `T8` | |

## Verification

Unit tests as named above, plain JUnit 5. End to end in the sandbox IDE, on a throw-away git repository: a batch of 3 tasks with `maxThreads` 2; closing and reopening the IDE while a thread works; a thread that needs a permission; Pause; screenshots and the inbox files as proof.
