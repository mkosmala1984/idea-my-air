# sessionview

## Overview

A session My Air runs itself, without a terminal: the host of one `claude -p` over stream-json and the thread of turns
the session view's page draws. No UI and no IDE services here. The protocol and what claude was seen to do are in
`docs/internals/session-view.md`; the contract with the page in `docs/superpowers/specs/2026-12-24-session-view-design.md`.

## Interface

- `SessionHost.kt`: `SessionHost(listener, onProblem)`, the entry point (used by `editor.SessionTerminals`): `load(transcript, upTo)`, `start(command, dir, env)`,
  `follow(transcript, idle)` (instead of `start`: the session another process runs, called again and again), `send(text, images)`, `openImage(image, transcripts)`, `close(grace)`, `withTurns(action)` (the turns under the lock, for a listener that starts late), `turns`, `working`, `queued`, `unread` (what claude had not taken up when it
  ended), `requests` (what claude waits for), `process`,
  `rewind(turn, target)` with its result `SessionHost.Rewind`, `messagesOf(turn)`, `compacted`, `runningTasks`; `SessionHost.Listener` (`changed`, `requested`, `requestWithdrawn`, `info`, `modeChanged`, `limitsTold`, `ended`),
  called under the host's lock.
- `SessionProcess.kt`: `SessionProcess(command, dir, env, listener, onProblem)`: `start`, `send`, `interrupt`, `interruptAll`, `rewind`, `rewindFiles`,
  `setModel`, `setPermissionMode`, `setEffort`, `settings`, `usage`, `allow`, `answer`, `deny`, `close`, `ended`, `pid`; `SessionProcess.Listener`,
  `ProcessEnd`, `ControlRequestFailed` (`ClaudeEnded` when the process is gone), `RewindRefused`, `streamEnv(profile)`.
- `ControlProtocol.kt`: `SessionStart` (`New`, `Resume`, `Fork`) with `args`, `streamArgs(start, extra)`, `FilesBack`, `ImageAttachment`, `UserMessage`,
  `SessionCapabilities`, `SlashCommand`, `ModelChoice`, `AppliedSettings`, `SessionInfo`, `PermissionRequest`, `Question`,
  `QuestionOption`; the protocol's JSON (`ControlProtocol`, internal).
- `SessionThread.kt`: `UnknownNews`, the cause of a problem no user needs to see; `SessionThread(onProblem, now)`: `load(file, upTo)`, `sent`, `event(line)`, `notice`, `processEnded`,
  `rewound(id)`, `messagesOf(id)`, `compacted`, `runningTasks`, `turns`, `working`, `queued`; for a transcript still being written `follow(file, upTo)`, `written(line, file)`, `rest()`.
- `TranscriptFollower.kt`: `TranscriptFollower(file, onProblem)` with `read(idle)` and `thread`, what was added since the last call (internal).
- `UsageLimits.kt`: `UsageLimits` (`fiveHour`, `week`, `models`, `read`; `at(now)`, `nextReset`, `ofUsage(response)`, `ofEvent(line)`), `LimitWindow`, `ModelLimit`: how much of its limits an account has used.
- `AccountLimits.kt`: `AccountLimits(onProblem, clock)`, those of one account for all its views: `told`, `listen(changed)`, `refresh(changed, ask)`, `askIfDue(ask)`, `event(line)`.
- `TranscriptPoint.kt`: `transcriptPoint(file, messages, next, onProblem)`: where a message stands in the transcript, for going back and for forks.
- `Prompt.kt`: `Prompt` (`Prompt.of` reads one with claude's marks around pasted text) and `Paste`.
- `PromptImages.kt`: `SessionImage`, which is a `PromptImage` (which image of which message) or a `ToolImage` (of which tool call's result), `readImage(transcripts, image)`, `checkedImage(bytes)`, `OpenedImage`, `NoImage` (why one cannot be shown).
- `Turn.kt`: `Turn`, `TextItem`, `ToolItem`, `NoticeItem`, `Patch`, `Hunk`, their states, `ThreadChange`,
  `pageMessage(change, dark, look, dir)`, `turnJson(turn, dir)`, `MAX_RESULT_CHARS`, `RESULT_IMAGE` (what stands in a result for an image).
- `FileChange.kt`: `FileChange` and `FileHunk`, what one tool call did to a file, read from its result. `NetChange.kt`: several of them on one file as one (internal).
- `TurnChanges.kt`: `TurnChanges` and `ChangedFile` (`Turn.changes`), `shownPath(path, dir)`.
- `TurnContents.kt`: `turnVersions(turns, id, messages, transcripts, backups)`: what the changed files held before and after a turn (`FileVersions`, `FileContent`).
- `Wake.kt`: what started a turn without a prompt and its notice, `CommandName.kt`: `shortCommand`, a command's short name there (both internal). `Rewound.kt`: `rewoundLines`, the lines of a
  transcript a rewind left behind (internal).
- `UserText.kt`, `Json.kt`: internal helpers.

## Invariants

- A permission is granted only by `allow` or `answer`; an unknown or unreadable control request gets an error response.
- Live events and the transcript give a turn and an item the same id.
- A turn without a prompt starts with a notice saying what woke claude; a rewound message is not in the thread.
- `working` is true only between the start of a message or a wake and its `result`; a changed setting opens no turn.
- A host that follows a session never gets a process (`start` throws).
- The session may be started elsewhere only once `close` completes. The caller checks that no other process runs the
  session before `start`.

## Verification

- Run: `./gradlew test --tests 'dev.myair.sessionview.*'`; against the real claude see `docs/internals/session-view.md`.
