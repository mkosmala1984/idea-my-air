# dev.myair.claude

## Overview

This package reads the files that `claude` and Claude Desktop write. It covers session transcripts, the live process registry, Desktop session metadata and skill definitions. It also watches the Claude home folder for changes. It never talks to a `claude` process and writes nothing but its own scan cache. When a format is unknown or a field is missing, it throws, so a `claude` release that changes a format fails loudly; the scanner and the Desktop reader, given an `onProblem`, tell it instead and go on with the next line or file. Callers (`dev.myair.service.ClaudeSessionsService`, the MCP toolset and the UI) pass in the directories, so tests can point it at temporary folders.

## Interface

- `ClaudeSession` (`ClaudeSession.kt`): one session as read from its transcript. Fields: id, cwd, title, `lastMessage`, changed files, the first prompts, `brief`, `project`, `desktop`, `addedDirs`, `model`, `effort`, `artifacts`, `background`, `skills`, `mcpServers`, `workDir`, `startBranch`, `continuedIn`, `lastBranch` (the branch at the latest message), `asks` (the agent's latest text ends with `?` and no human prompt followed), `transcript` (the file read), `shownFrames` (the canvas frames the main conversation added with `my_air_canvas_show`, `ShownFrame(folder, frame)`, read from each call's result, an error result or one that is not that JSON skipped), `profile` (the profile whose directory holds it; set by `service/ProfileReads.kt`, `default` from the scanner), `usage` (`SessionUsage?`: main-conversation token usage and latest context fill) and `mcpToolCounts` (`Map<String, Int>`: deferred MCP tool counts per server).
  - `matches(query, branch)`: every word of the query must match, case-insensitively, the title, the cwd, `startBranch`, `branch` or the `profile` unless it is `default`.
  - `isWithin(days, now)`: whether the last message falls within the given number of days.
  - `toString()` returns the id.
- `SessionUsage`, `ContextLevel` (`OK`, `HIGH`, `CRITICAL`), `ContextWindow`, `ContextMeter`, `DEFAULT_CONTEXT_WINDOW` (450k), `HAIKU_CONTEXT_WINDOW` (200k), `EXTENDED_CONTEXT_WINDOW` (1M), `HIGH_CONTEXT_PERCENT` (65), `CRITICAL_CONTEXT_PERCENT` (80), `contextWindowFor`, `contextLevelFor`, `estimateCostUsd`, `contextMeter`, `subagentTokens`, `formatTokens`, `formatUsd` (`TokenUsage.kt`): pure token/context window, cache-hit, warning-threshold and cost-estimation helpers.
- `PromptCache` (when the prompt cache was last renewed, its lifetime, `expires`), `CacheState`, `CacheLevel` (`HOT`, `EXPIRING`, `COLD`), `ColdCause` and `cacheState(session, working, chosenModel, now)` (`PromptCache.kt`): whether the next message finds its context cached.
- `queryWords(query)` (`ClaudeSession.kt`): the words of a search query, split on spaces, as `matches` and `search/SessionIndex` take them.
- `ShownFrame(folder, frame)` (`ClaudeSession.kt`): a frame of a canvas folder (by id) that a session showed; `dev.myair.canvas.learnAuthors` turns these into frame authors.
- `Artifact`, `BackgroundTask` (with `Kind`, `End` including `<result>`, `Status`, `Usage`, `Agents`, `MonitorEvent`) (`ClaudeSession.kt`): artifacts and background tasks found in a transcript.
- `resolveBackgroundTaskFile(session, task)`, `AgentEntry`, `AgentTranscript` (with `handbackReport`), `BackgroundLiveTelemetry`, `AnsiSpan`, `AnsiText` (`BackgroundTaskOutput.kt`): resolves subagent transcripts (`<sessionId>/subagents/agent-<id>.jsonl` over 0-byte Windows `.output` placeholders), incrementally parses subagent JSONL, reads live tail telemetry, and parses/strips ANSI SGR spans for shell logs.
- `mcpServers(tools)` and `mcpToolCounts(tools)` (`ClaudeSession.kt`): the sorted server names and per-server tool counts taken from `mcp__<server>__<tool>` names. A server whose only tools are `authenticate`/`complete_authentication` is left out.
- `Path.isAtOrUnder(dir)` (`ClaudeSession.kt`): a text comparison, equal to `dir` or below `dir` plus the separator.
- `Brief`, `BriefTask`, `TaskStatus` (`Brief.kt`): what a session is for, set by `my_air_set_brief` (`SET_BRIEF`) or by a Desktop `mcp__ccd_turn__update_plan` (`UPDATE_PLAN`).
  - `Brief.next(previous, tool, input, result)`: returns the brief after an accepted call. `planTask`, `title` and `folder` keep their previous values when a call leaves them out. A Desktop `update_plan` either replaces goal and tasks (`items`) or moves the previous plan on: `advance` completes the task in progress and starts the next pending one, `done`/`start` complete and start tasks by 1-based number.
  - `Brief.input(...)`: validates the tool's arguments.
  - `Brief.folderResult(id, path, created)`: formats the tool's result, `ok, folder <id> at '<path>'`.
  - `Brief.tasks(items)`: parses the task list.
  - Computed properties: `done` and `current`.
- `ClaudeSessionScanner(projectsDir, saved, onProblem)` (`ClaudeSessionScanner.kt`): reads `<projectsDir>/<encoded-cwd>/<sessionId>.jsonl`.
  - `scan(desktopProjects): List<ClaudeSession>`: the sessions, newest first.
  - `broken`: the transcripts the last scan could not read, with why.
  - `save()`: writes the scan cache.
  - `Saved(file, build)` with `Saved.forJar(dir, jar, profile)`: names the cache file `scan-cache-<hash of jar path>.json`, a profile other than `default` adding `-<hash of its dir>` before `.json`, and tags it with a hash of the jar's `dev/myair/claude/*.class` entries.
  - `Transcript` and its parts `Conversation`, `Messages`, `Environment` and `Call`: the incremental parse state. `Transcript.toSession(file, desktopProject)` turns it into a session.
  - `parse(file)` and `read(file, from, onBadLine)` on the companion object; internal `endsLine(file, offset)`; internal `promptText(o)`, the human's prompt text of a `user` line (a skill run as `/name args`), shared with `search/SessionIndex`.
  - `PROMPTS = 3`.
- `TranscriptReplies`, `ReplyTurn` and `ReplyChunk` (`TranscriptReplies.kt`): incrementally reads assistant replies from a single session's `.jsonl` transcript, grouped by turn (all non-blank text blocks between human prompts, skipping sidechains, `isMeta` and `<synthetic>` replies, keeping each chunk's timestamp in `ReplyTurn.chunks`); `ReplyTurn.matches(query)` filters by words in text or prompt.
- `TraceParser.kt`: `TraceEventKind`, `TraceEvent`, `TraceTurn`, `parseTraceTranscript(file)`, `groupTraceTurns(events)`, `findTurnForEvent(turns, eventIndex)`, `normalizeTraceWhitespace(text)`, `textIncludesQuote(haystack, quote)`, `extractCommitsFromTranscript(file)` (extracts local git commit SHAs from Bash `tool_result` outputs).
- `TraceBlame.kt`: `MY_AIR_NOTES_REF` (`refs/notes/my-air-sessions`, local-only), `BlameCommit`, `AttributionKind`, `AttributedSession`, `BlameAttribution`, `readLocalSessionNote`, `writeLocalSessionNote`, `blameCommits`, `parsePorcelainBlame`, `attributeBlameCommits`.
- `LiveSessionRegistry(dir, isSameProcess)` (`LiveSessionRegistry.kt`): reads `<dir>/<pid>.json` (`~/.claude/sessions`, or a profile's `sessions/`; one instance per profile, merged by `service/ProfileReads.kt`) with `read(): Map<String, LiveSession>`; internal `entry(file): Record?` reads one file. `isSameProcess(pid, procStart)` (companion, the default) compares the process start time with `procStart`, a Windows FILETIME.
- `LiveSession` (its `profile`: the profile whose `sessions/` lists the process, set by `service/ProfileReads.kt`), `SessionStatus` (`WORKING`, `NEEDS_INPUT`, `IDLE`; `waitRank`) (`LiveSessionRegistry.kt`). `Map<String, LiveSession>.shownBy(pid, job)` returns the entry a tab shows: the entry with that job, else the entry with that pid or whose `parkedBy` contains it.
- `SessionProcesses` (`SessionProcesses.kt`, one `shared` in the IDE): `free(session, limit, live)` returns once no process has the session or one is registered with it, and throws naming a process that does not end; `of(session)` is the pid of a process that has it without the registry saying so; `tell(pid, session)` is called for every registry entry read. Every start of a claude on an existing session goes through it. Internal: `sessionOf(command)`, `commandLineSessions(executables)`, which reads the command lines of the running processes through JNA.
- `DesktopSessionReader(dataDir, onProblem)` (`DesktopSessions.kt`): `read()` maps `cliSessionId` to `originCwd` from `<dataDir>/*/claude-code-sessions/*/*/local_*.json`. Each file is cached by its modification time. `DesktopSessionReader.parse(file)` reads one file's `cliSessionId` and `originCwd`.
- `ClaudeHomeWatcher(dirs, projectsDirs, quiet = 500 ms, maxWait = 700 ms, onError, onChange)` (`ClaudeHomeWatcher.kt`), `Closeable`: calls `onChange` once a burst of file events settles, in a `WatchedDir(dir, names)` only of the entries named (all when null; a change in a subdirectory is one of its entry); reports handler/watch errors to `onError` without terminating the watcher thread and re-registers subdirectories after `OVERFLOW`.
- `skillFiles(name, home, cwd, agents): SkillFiles?` and `SkillFiles` (`SkillFiles.kt`): find the definition of a skill or command, plain or `plugin:skill`. The result holds its frontmatter `description` (as a `Result`), the files of the skill folder and its `SkillOrigin` (a linked skill's lock read from `agents`, `~/.agents` of the user whatever the profile). The function returns `null` for a skill built into `claude`.
- `SkillOrigin` (`SkillOrigin.kt`): where a skill came from, with the installed and latest versions as read from local files. `installs(home)`, `Install` and `skillOrigin(...)` are internal. `USER_AGENTS`: `~/.agents`, whatever the profile.
- `FolderTrust.kt`: `trustScope(dir)`, the folders whose trust counts for a session there (`TrustScope`), and `trustedByClaude(claudeJson, scope)`. Both read files.

## Invariants

- Transcripts are append-only.
  - A scan reads only the complete, newline-terminated lines after the stored offset (`forEachCompleteLine`).
  - A file shorter than its stored offset, or with no line ending there, was rewritten and is read again from the start.
  - A line that cannot be read is left out alone; a file that cannot be opened keeps its cached state and is in `broken`, as is a transcript `toSession` throws on, which is not listed.
  - Cache entries for files that no longer exist are dropped (`scan`).
- Each session id appears once in the scan result. The copy with the latest message wins, and among copies with the same message time, the longest one. A session whose `continuedIn` id is also in the result is dropped (`scan`).
- `scan` and `save` are `@Synchronized`. `save` without a `Saved` throws.
- The saved cache is discarded when its `build` hash differs from the current jar's. `forJar` asserts that the jar holds `dev/myair/claude/` classes.
- `toSession` returns `null` for a transcript with no title and no prompt. A titled transcript without a `cwd` or without a message throws.
- The parser requires these fields and throws when one is missing (`Line.check`):
  - in attachments: `additionalWorkingDirectories`, `workingDirectory`, skill-listing `names`/`isInitial`, and `addedNames`/`removedNames` in a deferred-tools delta;
  - in background launches: a shell's or monitor's `command`, an agent's `prompt`, a workflow's `scriptPath`;
  - in task notifications with a `<status>`: `task-id` and `summary` (one with neither is ignored), and in an agent's or workflow's `<usage>`: `subagent_tokens`, `tool_uses`, and for a workflow `agents_done`/`agents_error`;
  - in a skill command (`<command-message>`): `<command-name>`;
  - in a brief tool's result: a string or exactly one text block;
  - in artifact publish results: `artifact_id`, `title`, `url`, `path` (an `open` result, `opened: true`, is skipped);
  - on every message: its `timestamp`;
  - on every edit: its file path.
  An unknown task-notification status throws (`BackgroundTask.Status.valueOf`).
- Sidechain and `isMeta` lines are not messages. The model of a `<synthetic>` reply is ignored.
- The brief changes only on a result of the brief tool that is not an error. A Desktop plan update that moves on before any plan was set, or carries none of `items`, `advance` and `done`, throws.
- `Brief.input` uses `require` to enforce these limits:
  - the goal is non-blank and at most 200 characters;
  - there are at most 15 tasks, each non-blank and at most 120 characters;
  - at most one task is `in_progress`;
  - `planTask` matches `T[1-9][0-9]*`;
  - a title, when given, is non-blank and at most 60 characters.
  An unknown task status, or a `my_air_set_brief` result in an unknown format, throws.
- `mcpServers` asserts that every name has the form `mcp__<server>__<tool>`.
- `LiveSessionRegistry` rules:
  - These fields are required: `kind`, `procStart`, `status`, `entrypoint`, `cwd`, `startedAt`, and `jobId` for `bg`.
  - An unknown `kind` (other than `interactive`, `bg`, `daemon`, `daemon-worker`) throws, and so does an unknown `status` (other than `busy`, `shell`, `waiting`, `idle`).
  - These files are skipped: `spare` workers, daemons, files without `statusUpdatedAt`, files whose pid start time differs from `procStart`, files deleted while being read, and damaged files (no JSON) whose process ended (`writerEnded`: no process has the pid the file is named after, or one started after the last write). A damaged file of a running process throws.
  - Each session id gets one entry. A job's worker wins; otherwise the last record wins. Parked processes go into `parkedBy`.
- `DesktopSessionReader` asserts that each `cliSessionId` appears in only one Desktop session and that each file has an `originCwd`. A file that cannot be read keeps what it said before.
- `skillFiles` asserts that a skill is defined in at most one place. A broken frontmatter is kept as `Result.failure` and does not throw.

## Side Effects

- `ClaudeHomeWatcher` creates a `WatchService` on the given directories, on each of `projectsDirs` and on each of their subdirectories. It registers every new project directory as it appears.
  - It runs a daemon thread named "Claude home watcher" that calls `onChange` on that thread.
  - `close()` closes the service and joins the thread.
- `ClaudeSessionScanner` reads:
  - the directory listing and the file sizes;
  - the transcripts, through a `FileChannel` from the stored offset in 64 KiB chunks;
  - the cache file, lazily on the first scan.
- `ClaudeSessionScanner` writes the cache file through `dev.myair.store.writeAtomically`, at most once every 60 s (`SAVE_INTERVAL_MS`) and on `save()`. `forJar` opens the plugin jar as a zip to hash its classes.
- `LiveSessionRegistry.read` reads `<dir>/*.json`. It queries the operating system for process start times (`ProcessHandle`) and starts no process.
- `DesktopSessionReader.read` lists and parses the Desktop `local_*.json` files.
- `skillFiles` and `SkillOrigin` read these local files and make no network calls:
  - in Claude's home: `skills/`, `commands/`, `plugins/installed_plugins.json`, `plugins/known_marketplaces.json`, `plugins/synced/` and `skills/synced/`;
  - `<cwd>/.claude/` and the plugin install folders, together with their `marketplace.json` and `plugin.json` files;
  - `~/.agents/.skill-lock.json`.

## Verification

- Run: `./gradlew test --tests 'dev.myair.claude.*'`
