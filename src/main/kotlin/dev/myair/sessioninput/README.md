# sessioninput

## Overview

The bottom of the session view: the message field and, docked above it, the permission or question claude waits for. One
Swing component on a `sessionview.SessionHost`; it knows neither the thread's page nor the tab. Its behaviour is described
in `docs/internals/session-view.md`.

## Interface

- `SessionInput.kt`: `SessionInput(dir, parent)`, a panel and a `SessionHost.Listener`: `attach(host)` before the host
  starts, `started(capabilities)` or `failed(problem)` after, `focusTarget`, `focusRequest()`. Its height follows its
  content, so it goes to the south of a `BorderLayout`.
- `Looks.kt`: `SessionLooks` (`WIDTH_EM`, `MARGIN_EM`, `fontSize`, fonts), shared with the page; colours and small Swing helpers.
- Pure, covered by tests:
  - `Completion.kt`: `completionToken(text, caret)`, `completed(...)`, `matchingCommands`, `matchingFiles`, `calledCommand`,
    `withDirectories`, `fileChoice`.
  - `ProjectFiles.kt`: `projectFiles(dir, limit)`, never on the EDT.
  - `PromptHistory.kt`: `earlier(text)`, `later(text)`. `RequestQueue.kt`: the open requests in order.
  - `QuestionAnswers.kt`: the answers being given. `PermissionText.kt`: `permissionText(request, current)`, `changedFile`,
    `suggestionText`, `denialText`, `PERMISSION_MODES`, `modeLabel`.
  - `Attachments.kt`: `attachFile`, `attachPixels`, `attached`, `imageType`. `RunningSettings` in `SettingChips.kt`.
- Swing, internal: `SessionComposer`, `CompletionPopup`, `SettingChips`, `RequestCard` with `PermissionCard` and `QuestionCard`.
- `SandboxSessionInput.kt`: `SandboxStartup` (in `plugin.xml`) registers Tools › Try Session Input when `myair.sandbox` is
  set, which only `runIde` does.

## Invariants

- Nothing is allowed but by a click or a number key in the card, not in its first 500 ms, and not before it shows what
  would be done.
- The draft and its images are cleared only after the host took the message.
- `attach` throws while the session before still runs.

## Side Effects

- Application property `dev.myair.sessioninput.terminalCommands`: the commands the last session called terminal-only.
- Reads the files of `dir` (through git) and the file an edit would change, on pool threads.

## Verification

- Run: `./gradlew test --tests 'dev.myair.sessioninput.*'`; by hand Tools › Try Session Input in `runIde`.
