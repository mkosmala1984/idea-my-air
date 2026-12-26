# dev.myair.editor

## Overview

This package covers session tabs. A tab file (`ClaudeSessionVirtualFile`, URL `myair-session://<id>?cwd=…&project=…`, plus `&profile=…` for a non-default profile and `&look=view` for the session view) opens a `ClaudeSessionEditor`: a `SessionHeader` above a `SessionPane`. The pane shows a terminal, or the thread of a hosted session (`SessionLook.VIEW`), that `SessionTerminals` (an application service) runs apart from the tab. `SessionTerminals` builds the `claude` command line: the system prompt, the prompt file (a review or canvas manager's, or a plan's) and the brief-reminder hook. It decides when a process detaches, retires or ends, and asks before a close interrupts one. `ClaudeSessionOpener` is the single entry point for opening or starting a session. The package also holds tab icons, tab colours and tooltips.

## Interface

- Opening:
  - `ClaudeSessionOpener.open(project, session, switchToWindow)` (`ClaudeSessionOpener.kt`). It goes through these steps in order:
    1. it focuses an existing tab in this IDE (`SessionHosts.findTab`);
    2. it focuses a tab in another IDE (`TabsSync.focusElsewhere`);
    3. it opens the plan tab when the session is a plan's manager (`PlanOpener`), else the review tab when it is a review's manager (`managedReviewFolder`, `ReviewOpener`), else the canvas tab when it is a canvas's manager (`managedCanvasFolder`, `CanvasOpener`);
    4. it warns when the session runs elsewhere other than as a background job (`RunningElsewhere`);
    5. it refuses a session whose `cwd` is gone ("Cannot Resume Session");
    6. it opens a new tab with `--resume <id>` in the session's profile.
  - `ClaudeSessionOpener.startNew(project, sessionProject, cwd, id, args, plan, folderId, profile, disabledMcpServers, title, focus, startImmediately)` (`profile` defaulting to `default`, `disabledMcpServers` defaulting to empty, `title` defaulting to `NEW_SESSION_TITLE`, `focus` defaulting to `true`, `startImmediately` defaulting to `false`) opens a pinned tab with `--session-id <id>` and files the session in `folderId`. When `startImmediately` is `true` (used by parallel fan-out launches), `SessionTerminals` sets `deferSessionStartUntilUiShown = false` so background tabs start `claude` immediately without waiting for focus.
  - `ClaudeSessionOpener.openFinished(project, session)` shows a session no process runs and asks nothing; a session tab that has not started is replaced.
  - `projectBase(project)` and `RunningElsewhere` are in the same file.
  - `resumeSession(project, id, prompt)` (`SessionResume.kt`) goes on with a finished session and returns a `ResumedSession` once claude was given the prompt, else throws `ResumeRefused`; `resumeRefusal(...)` (tested) says why a session cannot go on.
- Tab file and its providers (`ClaudeSessionVirtualFile.kt`):
  - `ClaudeSessionVirtualFile(sessionId, cwd, project, profile: Profile, title, claudeArgs, restored, planStart, disabledMcpServers, startImmediately, look, openAnyway)` is a `LightVirtualFile` that is left out of editor history. Its `@Volatile` fields are `pid`, `job`, `status`, `unread`, `mark` and `coordinates` (the plan folder whose thread reports its process gets).
  - `ClaudeSessionTabTitleProvider`, `ClaudeSessionFileIconProvider` and `ClaudeSessionTabColorProvider` supply the tab's title, icon and colour.
  - `isOtherProject(sessionProject, ideBase)`.
- `ClaudeSessionFileSystem` (`ClaudeSessionFileSystem.kt`), protocol `myair-session` (`PROTOCOL`): resolves a saved tab URL on startup. `SessionTabRef(sessionId, cwd, project, profile, look)`, `sessionTabPath(sessionId, cwd, project, profile, look)` (adds `&profile=` only for a non-default one, `&look=view` only for the session view), `parseSessionTabPath`, `restartArgs` (`--resume` when a transcript exists, else `--session-id`, or the fork it began as) and `hasTranscript` (`SessionTabUrl.kt`) support it.
- What a tab runs (`SessionLaunch.kt`): `SessionLook` (`TERMINAL`, `VIEW`, `other`), `SessionLaunch(start, flags, prompt)` with `args`, `StartState` (how far a tab's process is), `sessionLaunch(claudeArgs)`, `relaunch(first, sessionId, hasTranscript)`, `withMessages(launch, messages)`, `transcriptOf(sessionId, claudeHome)`, `hostedStatus(registry, working, asks)`, `startBlocker(live, allowed)`, `terminalMode(lines)`, the permission mode a terminal shows.
- Putting text into a session from elsewhere in the IDE:
  - `putIntoSession(project, file, show, text)` (`PutIntoSession.kt`): chooses the open session `file` belongs to, or lets the user choose in a popup `show` places, and puts `text(dir)` into its message field, unsent. `NO_FIELD_WITH_JOB` is what the user is told when the tab follows a background job and has no field.
  - `SessionChoice.kt` (rules, tested): `LineSpan`, `selectedLines(text, start, end)`, `fileReference(file, lines, dir)`, `TreePlace`, `treePlace(dir)` (off the EDT), `FilePlace`, `SessionPlace`, `Nearness`, `nearness(file, session)`, `SessionChoice` (`Take`, `Ask`) and `chooseSession(file, sessions)`.
- `forkSession(...)` and `forkTitle(source)` (`SessionFork.kt`): a new tab with a session that begins from a point of another one's conversation.
- `ManagerSession(pane)` (`ClaudeSessionEditor.kt`): a folder manager's pane under a header, with `update()`.
- `SwitchSessionLookAction` (action `dev.myair.SwitchSessionLook`, in session and folder tabs, on `EditorTabPopupMenu` and `ToolsMenu`) and the header's button (`ClaudeSessionEditor.kt`): Open in Session View / Open in Terminal.
- Editor and pane:
  - `ClaudeSessionEditorProvider` (editor type `claude-session`, `HIDE_DEFAULT_EDITOR`), `ClaudeSessionEditor`, and `ToggleRepliesPanelAction` (action `dev.myair.ToggleRepliesPanel`, `Alt+Shift+R`, on `EditorTabPopupMenu` and `ToolsMenu`) (`ClaudeSessionEditor.kt`).
  - `SessionPaneHost` and `SessionPane(project, file, checkFirst)` (`SessionPane.kt`). The pane has `show(view)` for a terminal, `show(thread)` for a `SessionView`, `showStarting()`, `showRunsElsewhere(live)`, `showsThread`, `listMessages()`, `waitsForTrust`, `showElsewhere()` (the Show Here notice), `showError(message)` (an error notice with Try Again when a start fails), `isReady`, `type(text)`, which sends text unsent (into the message field of a thread) and returns `false` without a view, `append(text)`, which puts a message below what the field holds, or pastes it unsent into a terminal that shows claude's prompt, `false` when neither can take it, `place(piece)`, which puts a piece of text apart from the others into the field, or pastes it into a terminal that shows claude's prompt, and returns `false` while there is neither, `sendKeys(raw)`, `screenLines(maxLines)`, `send(text)`, which sends it as a bracketed paste and submits it, `false` without a view (one just bound to a running process learns only later that claude takes pastes; the message waits for that up to 10 s, else an IDE error), `repliesVisible`, `flipRepliesSide()`, and `showBackgroundTask(session, task)` (docks a live `BackgroundTaskView` beside the terminal). `MESSAGE_CHARS` (400) and `messageToType(text, write)` decide what `send` types.
  - `SessionRepliesPanel` and `RepliesSide` (`SessionRepliesPanel.kt`, match highlighting in `SearchHighlight.kt`): toggleable side panel inside `SessionPane` (dockable left or right, persisted in `dev.myair.sessionReplies.side`, split in `dev.myair.sessionReplies.split`, Codeshape toggle in `dev.myair.sessionReplies.codeshape`) listing a session's assistant replies chronologically with search filtering and match highlighting, per-chunk date/time dividers, lazy Markdown/Codeshape/raw rendering (with off-EDT repo branch highlighting) and one-click copy.
  - Background task viewer (`BackgroundTaskFiles.kt`, `BackgroundTaskView.kt`): `BackgroundTaskVirtualFile` (protocol `myair-bg-task`), `BackgroundTaskFileSystem`, `BackgroundTaskEditorProvider`, `BackgroundTaskEditor`, `BackgroundTaskFileIconProvider`, `BackgroundTaskTabTitleProvider`, `BackgroundTaskOpener`, `backgroundTaskIcon(task, live)`, and `BackgroundTaskView` (interactive subagent JSONL timeline, ANSI shell/workflow log viewer, monitor event stream, live follow and search).
  - `CenteredTerminal(terminal, grid, columns)` and `TextGrid` (`CenteredTerminal.kt`).
  - `SessionHeader` (`show(text, sign)`: another `sign` has the work tree read again), `HeaderText` (its `dir` is where the session works now, coloured as its `project`; its `profile`, null for `default`, ends the line; `meter: HeaderMeter?`), `HeaderMeter`, `headerMeter(session)`, `headerText(session, branch)`, and `HeaderCache` with `headerCache(session, working, chosenModel, now, zone)`, the badge of the prompt cache that `SessionHeader.showCache` keeps up to date (`SessionHeader.kt`); `CopySessionReferenceHeaderAction`, `CopySessionReferenceAction`, `COPY_SESSION_REF_TOOLTIP`, `sessionReference(sessionId, title)` and `copySessionReference(sessionId, title)`; `DistillContinueHeaderAction`, `TurnIntoPlanHeaderAction`, `NewSessionHereAction` and `ToggleRepliesHeaderAction`, the header's buttons, `NEW_SESSION_HERE_TOOLTIP`, `NEW_SESSION_HERE_EFFORTS` (`low`, `medium`, `high`), `newSessionHereArgs(effort)`, `showNewSessionHereMenu(anchor, start)`, and `newSessionHere(project, session, effort)`, which Session Context's and Dashboard's New Session Here buttons use too (`ClaudeSessionEditor.kt`).
  - The header's line (`HeaderRow.kt`): `shortPath(path, parts)`, `headerBranch(listed, tree)`, `headerLines(tree)`, `directoryTooltip(dir, project, tree)` and `fitHeader(available, parts, minTitle, minBranch)`, what a narrow tab leaves out (`HeaderWidths`, `HeaderFit`, `PathFit`), all tested; `HeaderRow` draws them.
  - `WorkTree` and `readWorkTree(dir)` (off the EDT), `readingDelay(since, took)`, and `WorkTreeWatch`, which reads for one header while it is on the screen (`WorkTree.kt`).
  - Live terminal font switcher (`SessionFont.kt`): `FontChoice`, `FontSession`, `MIN_FONT_SIZE`, `MAX_FONT_SIZE`, `FONT_SIZE_STEP`, `MIN_SPACING`, `MAX_SPACING`, `SPACING_STEP`, `DEFAULT_LINE_SPACING`, `DEFAULT_COLUMN_SPACING`, `clampFontSize`, `stepFontSize`, `clampSpacing`, `stepSpacing`, `formatFontSize`, `formatSpacing`, `filterFonts`, `currentTerminalFont`, `applyTerminalFont`, `showSessionFontPopup`, `SessionFontHeaderAction` (header button, `AllIcons.Actions.MatchCase`; in a session view both actions open its look, `sessioninput.showAppearancePopup`), and `SessionFontPopupAction` (action `dev.myair.SessionFont`, on `EditorTabPopupMenu` and `ToolsMenu`), and `ShowWorkAction` (action `dev.myair.ShowWork`, in the same menus, for session views only: `SessionAppearance.showWork`).
  - `SessionMessagesAction` (`SessionMessagesAction.kt`, action `dev.myair.SessionMessages`, Alt+Shift+Y, in the same menus, for session views only): the list of the user's messages.
- Processes (`SessionTerminals.kt`):
  - `SessionTerminals` (`@Service(APP)`) offers `attach`, `release`, `detach` (whatever `keepDetached` says), `starting` (no view yet), `startOf(file)` (its `StartState`), `holdFirst(sessionId, message)` and `withdrawFirst(sessionId)` (a message for the process a tab starts next), `switch(file, look)`, `choose(file, look)` (the look of the next process, kept for the folder it manages), `send(file, text)` (to a session in the view, held while claude starts), `viewModel(file)` (the model the session view runs it with), `startAgain(file)`, `waitsForTrust(file)`, `waitingForTrust()` (the sessions that wait for the user to trust their folder, as live ones), `startDetached(file, project)` (no pane, detached from the start, `deferSessionStartUntilUiShown = false`), `close`, `runs`, `detached`, `detachedTimes`, `subscribe`, `retireIdle(live, sessions, now, held)`, `jobOf`, `interrupted`, `wouldInterrupt` and `getInstance()`.
  - `SessionTerminals.ProjectClose` is a `ProjectCloseListener`.
  - `claudeExecutable()` finds `claude` on PATH.
- `JobWatch(session, job)` (`JobWatch.kt`): `look(live, starting, stopped, now)` gives a `JobSight` (`Starting`, `Runs`, `Moved`, `Ended`), what became of the background job a session view follows. `SessionTerminals.handOver(sessionId)` gives up the view's idle claude for a job; what it returns lets the tab go on.
- Lifecycle rules (`Retirement.kt`): `DETACHED_GRACE` (60 s), `retires(detachedFor, status, runningTasks, held = false)`, `runningTasks(tasks, processStart)`, `Release` (`IGNORE`, `CLOSE`, `DETACH`) and `releaseOf(owns, started, ended, keep, reopening, job)`.
- Close confirmation (`CloseConfirmation.kt`):
  - `interrupts(status, runningTasks)`;
  - `Closing` (`PROJECT`, `EXIT`, `RESTART`, `REMOVE_PLAN`, `DELETE_FOLDER`);
  - `Confirmation`, `confirmation(closing, titles)` and `confirmed(project, closing, titles)`;
  - `ProjectCloseConfirmation` (a `ProjectCloseHandler`) and `ExitConfirmation` (an `ApplicationListener`).
- `CloseAndSettleAction` (action `dev.myair.CloseAndSettle`, `CloseAndSettleAction.kt`): settles the session, closes its tab and runs `claude stop <job>` for a background job the profile's registry still lists.
- Prompts:
  - `appendedSystemPrompt(briefs, filing)`, `sessionPrompt(folder, look)` (the folder's prompt, then the figures in the view), `PlanStart(folderId, taskId)`, `sessionPlan(structure, sessionId, session, start, managed)` and `planPrompt(structure, folder, task, briefs, manager)`, and `turnIntoPlanMessage(plan, managerPrompt)`, `turnIntoProjectMessage(plan, managerPrompt, coordinatorPrompt)`, what Turn into Plan sends its session (`SessionSystemPrompt.kt`).
  - `BRIEF_CALL`, `BRIEF_REMINDER`, `briefReminderCommand()`, `writeBriefReminderSettings(dir)`, `SessionHook`, `powershellCommand(script)`, `sessionSettingsJson(briefs, disabledMcpServers, hook, acceptsMessages)` and `writeSessionSettings(dir, briefs, disabledMcpServers, hook)` (`BriefReminder.kt`): merges the brief-reminder hook and the session's own hook (a project coordinator's waiter, a thread's report) with per-preset `disabledMcpjsonServers` and `permissions.deny` (`mcp__<server>__*`) into one `--settings` JSON file.
- Tab marks: `TabMark`, `tabMark(...)` and `tabTooltip(title, sessionProject, worktree, profile)` (`TabMark.kt`).
- `FolderIcons.kt`: `enum FolderKind`, `enum SessionState` (least to most pressing), `sessionState(status, unread)` and `folderIcon(kind, state)`, the glyphs of plans, projects, reviews, canvases and bots, painted in code.
- Icons and colours (`SessionIcons.kt`):
  - `sessionIcon(status, unread)`, `projectIcon(dir, name, size)` and `projectColor(dir, onRead)`;
  - the icon constants `CLAUDE_ICON`, `NEW_SESSION_ICON`, `NEW_SESSION_HERE_ICON`, `CONTINUE_SESSION_ICON`, `OFFLINE_SESSION_ICON`, `UNREAD_SESSION_ICON`, `NEEDS_INPUT_ICON`, `PLAN_ICON`, `PROJECT_ICON`, `REVIEW_ICON`, `CANVAS_ICON`, `BOT_ICON` (`folderIcon` in no state) and `WORKING_ICON` (an `AnimatedIcon` of the 8 internal `WORKING_FRAMES` at 100 ms);
  - the colours `UNREAD_BLUE`, `NEEDS_INPUT_AMBER` and `CLAUDE_ORANGE`.
- `plugin.xml` registrations:
  - `projectCloseHandler` `ProjectCloseConfirmation`;
  - `fileEditorProvider` `ClaudeSessionEditorProvider`;
  - `virtualFileSystem` `myair-session` `ClaudeSessionFileSystem`;
  - the icon, title and colour providers;
  - the listener `SessionTerminals$ProjectClose`;
  - the action `dev.myair.CloseAndSettle`;
  - the action `dev.myair.ToggleRepliesPanel`;
  - the action `dev.myair.SessionFont`;
  - the action `dev.myair.ShowWork`;
  - the action `dev.myair.SwitchSessionLook`.

  `ExitConfirmation` is registered at runtime by the `SessionTerminals` constructor (`addApplicationListener`).

## Invariants

- Each tab file has one process: `SessionTerminals` keys its `Runtime` by file identity.
  - A second pane that attaches takes the process, and the previous pane shows `showElsewhere()`.
  - A process started for a runtime that was replaced or removed meanwhile is closed at once (`runtimes[file] !== runtime`).
- `attach`, `detach`, `starting`, `startDetached`, `runs`, `detachedTimes`, `subscribe` and `wouldInterrupt` assert the EDT (`ThreadingAssertions.assertEventDispatchThread`). `startDetached` checks that the file has no process yet, `starting` that it has one.
- `SessionTerminals.start` throws `Profile <name> is gone` when the file's profile is no longer listed, before writing or registering anything.
- A session starts only after the process told to end is gone (`awaitEnd`) and when the registry shows no other one (`startBlocker`), unless the user picked Open Anyway.
- `release` follows `releaseOf`:
  - when the pane does not own the process, nothing happens;
  - a process that has not started, or has ended, is closed;
  - a platform reopen (`CLOSING_TO_REOPEN`) detaches the process;
  - otherwise the process detaches when `keep` is on and it is not a job view, and is closed when either condition fails.
- The session view starts no `claude` while a background job runs the session or a project's thread is being woken; it follows the job (`Followed`).
- A detached process retires only when it has been detached at least `DETACHED_GRACE`, is `IDLE`, has no background task it started still open and is not `held` (its session in `retireIdle`'s `held`) (`retires`, `runningTasks`). `retireIdle` asserts that every detached runtime has `detachedAt`.
- A view of a background job never counts as interrupting (`wouldInterrupt`). `interrupts` is true for `WORKING`, for `NEEDS_INPUT`, or when a background task runs.
- `confirmation` requires a non-empty list of titles. `ProjectCloseConfirmation` does not ask while the application exits, because `ExitConfirmation` asks then.
- `parseSessionTabPath` requires a non-empty id, a `?`, and exactly the keys `cwd` and `project`, optionally `profile` (missing reads as `default`). `ClaudeSessionFileSystem.findFileByPath` always returns a new file marked `restored`; for a profile no longer listed, one with an empty profile directory and no `claudeArgs`.
- A restored pane (`checkFirst`), unless its process already runs here, does not start while its profile is no longer listed (`Profile <name> is gone`), while its `cwd` is not a directory, or while the registry shows the session running other than as a job, unless the user picks Open Anyway.
- `startNew` asserts that an editor window exists and that the file opened in the current window. `projectBase` asserts that the project has a base path.
- `sessionPlan` asserts that a managed plan folder exists. `planPrompt` asserts that the folder has a plan. `turnIntoPlanMessage` asserts that the plan is empty (`Plan()`).
- `briefReminderCommand` asserts that its strings contain no single quote. `claudeExecutable` asserts that `claude` is on PATH.
- `EditorGrid` (in `SessionPane.kt`) requires exactly one visible terminal editor that has a character grid.
- `ClaudeSessionVirtualFile` is not writable and is left out of editor history (`OptionallyIncluded`).

## Side Effects

- `SessionTerminals.start` reads the live registry at `<profile dir>/sessions` and starts `claude` with the profile's `CLAUDE_CONFIG_DIR` (`addedProfileEnv`); it starts `claude` through `TransferableTerminalSessionFactory` on the EDT.
  - The terminal uses the Ghostty emulator and `NON_SHELL` process type, runs in the file's `cwd`, and sets `CLAUDE_CODE_NO_FLICKER=1` and `CLAUDE_CODE_IDE_SKIP_AUTO_INSTALL=true`.
  - The command is one of:
    - `claude attach <jobId>` for a session that a job runs;
    - `claude --append-system-prompt <appendedSystemPrompt>`, then `--settings ~/.my-air/hooks/brief-reminder.json` when briefs are on, then `--append-system-prompt-file <~/.my-air/prompts/…>` for a review's manager (`ReviewTabs.managerPrompt`), else for a canvas's manager (`CanvasTabs.managerPrompt`), else for a session in a plan, then the file's `claudeArgs`.
  - A coroutine waits for the session state `Terminated`, then calls `ended` on the EDT.
- For the session view it starts `claude -p` (`sessionview.SessionHost`) with the same prompt files and flags and `streamEnv(profile)`; the first message goes over stdin. `dispose` waits up to 3 s for those told to end.
- The prompt file is written through `PromptFiles.write`. It is deleted on `close`, and when the process ends by itself.
- `writeBriefReminderSettings` writes `<dir>/brief-reminder.json` atomically. The hook starts `powershell -EncodedCommand` on every prompt and reads the transcript.
- `close` ends the terminal session and so the process. `retireIdle` closes retired processes and calls `TabsSync.publish()`. `ProjectClose` closes the project's processes.
- `release` of a working session shows a "My Air" notification once per run.
- `CloseAndSettleAction`:
  - updates the pins (settle), closes the process and the tab;
  - when the profile's registry still lists the job, runs `claude stop <job>` in the session's profile (`processProfileEnv`: the IDE's environment with `CLAUDE_CONFIG_DIR` removed for `default`, set otherwise) on a pooled thread with a 5 s timeout (`STOP_TIMEOUT_MS`) and logs a timeout or a non-zero exit as an error.
- `ClaudeSessionOpener` shows dialogs ("Session Already Running", "Cannot Resume Session"), brings windows to the front, opens and pins tabs, and files sessions through `updateFolders`.
- `confirmed` shows a warning OK/Cancel dialog.
- `hasTranscript` lists `<profile dir>/projects/*/<id>.jsonl` of the session's profile.
- `projectColor` reads `ProjectIconPalette` on the EDT (`invokeLater`) and caches the colour. `ClaudeSessionTabColorProvider` then repaints the tab (`updateFilePresentation`).
- `SessionPane.type` and `send` send text to the terminal; `send` first writes a text of several lines or over `MESSAGE_CHARS` characters into `~/.my-air/messages` (`PromptFiles.write`). `ClaudeSessionEditor` subscribes to `ClaudeSessionsService` to update its header.

## Verification

- Run: `./gradlew test --tests 'dev.myair.editor.*'`
