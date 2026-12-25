# service

## Overview

The application-wide session state of My Air. `ClaudeSessionsService` is the one watcher over `~/.claude`, the directories of the profiles in `~/.my-air/profiles.json` and `~/.my-air`:
it scans transcripts, reads the live registry, folders and pins, and pushes every change to subscribed panels on the EDT.
After each change it re-targets open tabs to the session their process shows now and writes the taskbar board. The
other files are pure functions the service and the UI call, kept here so plain JUnit tests can cover them.

## Interface

- `ClaudeSessionsService` (`ClaudeSessionsService.kt`, `@Service(APP)`, `getInstance()`):
  - state: `sessions`, `listed` (with unscanned running sessions), `live`, `folders`, `foldersError`, `heads`, `pins`,
    `unread`, `loaded`, `refreshError` (why the last refresh failed), `readAt` (when the one shown began to read), `broken`
    (transcripts that cannot be read), `structureFile`, `history`, `seenStore`, `indexGeneration`; `branchOf(session)`,
    `withTranscript()`.
  - `subscribe(parent, listener)`, `refresh()`, `lookedAt()`, `updateFolders(source, op)`, `updatePins(op)`,
    `searchContent(query)` (off the EDT, over the conversation index), `profileHome(name)` (the listed profile's directory).
- `ProfileReads.kt`: `mergeSessions(byProfile)` and `mergeLive(byProfile)` (each entry stamped with its profile),
  `requireProfileDirs(profile)`, `watchedIn(myAir)` (what a refresh reads in `~/.my-air`),
  `ProfileReaders(profiles, myAir, jar, onError, onProblem, onChange)` (`Closeable`: a scanner and a registry per profile, one
  `ClaudeHomeWatcher` over them all and `watchedIn`).
- `ActiveSession` (`ActiveSession.kt`, `@Service(PROJECT)`, `getInstance(project)`): `recent` (the open session tabs looked at, the last one first), `tab` (the active
  `ClaudeSessionVirtualFile`), `baseGeneration`, `subscribe(parent, listener)`, `baseChanged()`, `baseStored()` (companion: `baseChanged` in every open project), `tabFileChanged()`;
  pure `activeTab(selected, last, isOpen)`, `lookedAt(selected, before, isOpen)`.
- `BoardWriter(myAir, onProblem, enqueue)` (`BoardWriter.kt`): `seenStore`, `readSeen()` (off the EDT), `update(sessions, live, settled, diskSeen, visible, quiet): Set<String>` (the unread ids; disk writes run via `enqueue` and coalesce).
- `TaskbarBoard.kt`: `BoardSession`, `RecentSession`, `RECENT = 5`, `boardSessions(sessions, live, seen, quiet)`,
  `recentSessions(sessions, board, settled)`, `boardJson(board, recent)`.
- `TabRetargeting.kt`: `NEW_SESSION_TITLE`, `TabTarget`, `retarget(sessionId, title, pid, job, live, titles)`,
  `retargetOpenTabs(live, titles, unread, workDirs, heads): List<Pair<String, String>>` (session switches, from to to).
- `AttentionQueue.kt`: `attentionQueue(sessions, live, unread)`, `nextInQueue(queue, shown, last)`.
- `SessionProjects.kt`: `inProjects(sessions, onProblem)`, `LinkedWorktree(path, created)`, `gitWorktrees(root)`.
- `UnscannedSessions.kt`: `unscannedSessions(scanned, live)`, `withUnscanned(scanned, unscanned)`.
- `LatestRead<K, V>(executor, edt, read, land)` (`LatestRead.kt`): `asked`, `request(key)`, `forget()`;
  `LatestRead.onPool(executor, modality, read, land)`.

## Invariants

- `ClaudeSessionsService` state and listeners are touched on the EDT only; refreshes run on a single-thread bounded
  executor (`refresher`), so an older result never lands after a newer one.
- `structure.json` and `pins.json` are read on the EDT inside the refresh's `invokeLater`, where `updateFolders` and
  `updatePins` write, so a read from before a change cannot undo it.
- At most one refresh waits while one runs (`asked`), and of the results waiting for the EDT only the latest lands (`landing`).
- A refresh exception is logged as an IDE error and sets `refreshError`, while the state stays as the last refresh read it; a
  broken `structure.json` sets `foldersError` instead of hiding the sessions, and `updateFolders` throws (`check`) while it is
  set. One file of many that cannot be read does not fail the refresh (`report`: each problem logged once per IDE run, past
  `REPORTED_AS_ERRORS` as a warning).
- A refresh starts no other: of what it writes in `~/.my-air`, nothing is in `watchedIn` but the seen marks, each written once.
- `updateFolders` also throws when its result places a plan, review or canvas folder where the kind rules forbid it
  (`refuseKindPlacement` over `ReviewService.onDiskIds` and `CanvasService.onDiskIds`).
- `mergeSessions` and `mergeLive` throw on one id in two profiles, naming both directories; `requireProfileDirs` throws
  when a profile lacks `projects/` or `sessions/`. `profileHome` throws for an unlisted name.
- The readers are rebuilt on the refresh thread when `ProfileStore.all()` changed, the old ones closed first.
- Listeners are notified only when the read `State` or `unread` changed, except the first refresh (`loaded`), and when
  the conversation index wrote (`indexGeneration` incremented).
- With `MyAirSettings.briefs` off, every session's `brief` is dropped at scan time.
- `ActiveSession` notifies only when the tuple (tab, its session id, the session, its work tree head, its live entry,
  `baseGeneration`) changed; `baseChanged()` asserts the EDT.
- `retarget` follows a tab by pid or job (`shownBy`), never by session id; an unregistered process keeps its session
  with a null status. A tab keeps its own title while its session is absent from `titles`; a session switched to that
  is absent gets `NEW_SESSION_TITLE`.
- `retargetOpenTabs` covers session tabs, plan tabs' manager files (`shownSessionFiles`) and detached processes, and
  repaints only the open ones (`tabFileOf`). It publishes to other IDEs (`TabsSync.publish`) only when a session or title changed, not a status alone.
- `boardSessions` orders by `SessionStatus.waitRank`; `unread` means idle with a last message after `seen[id]`, never for one in `quiet` (threads of a Claude project).
  `recentSessions` leaves out settled sessions and those in another flyout group, at most `RECENT`.
- `gitWorktrees` skips an admin directory without `gitdir` or with an empty or zeroed one, as git does.
- `LatestRead` lands only the result of the latest `request`; `forget` drops the one under way.
- `pluginJar()` throws unless the plugin's classes come from a regular jar file; `LOCALAPPDATA` must be set.

## Side Effects

- Watches `sessions/` and `projects/*` of `~/.claude` and of every profile, and in `~/.my-air` `structure.json`, `pins.json`,
  `profiles.json`, `plans/` and `seen/`, the last two created when missing (`ClaudeHomeWatcher`), plus a 60 s scheduled rescan
  (`safetyNet`).
- Reads transcripts, the registry, `%LOCALAPPDATA%/Claude-Data` (Desktop sessions), HEAD files of every session's and
  open project's directories (`Git.head`) and `.git/worktrees/*`.
- Writes `~/.my-air/taskbar/board.json` (only when its content changed) and `~/.my-air/seen/<id>` via `BoardWriter`;
  `pins.json`, `structure.json` and `plan-managers.json` through the stores; the scan caches through
  `ProfileReaders.close()`, on `dispose` and whenever the profile list changed.
- Fills the conversation index `~/.my-air/search.db` (`SessionIndex`) after every refresh on a second single-thread
  executor (`indexer`).
- Starts `ScheduledRuns` in `init`.
- Ends idle detached terminals on every refresh (`SessionTerminals.retireIdle`), holding `ScheduledRuns.held(unread)`, `BotService.held(unread)` and `ProjectsService.held()`.
- Mutates open tab files (`sessionId`, `title`, `status`, `unread`, `mark`) and repaints their tabs
  (`updateFilePresentation`); carries folder filing, plan managers and review and canvas managers (`ReviewService.moveManagers`, then `CanvasService.moveManagers`, after `carryOver`) over to a
  switched session id.

## Verification

- Run: `./gradlew test --tests 'dev.myair.service.*'`
