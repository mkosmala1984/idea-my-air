# sessioninput

## Overview

The bottom of the session view: the message field and, docked above it, the permission or question claude waits for. One
Swing component on a `sessionview.SessionHost`; it knows neither the thread's page nor the tab. Its behaviour is described
in `docs/internals/session-view.md`.

## Interface

- `SessionInput.kt`: `SessionInput(dir, session, drafts, settings, parent, escaped)`, a panel and a `SessionHost.Listener`: `attach(host, session)` before the host
  starts, `started(capabilities, flags)` or `failed(problem)` after, `insert(text)`, `settingsKept`, `focusTarget`, `focusRequest()`. `escaped` may take Escape first. Its height follows its
  content, so it goes to the south of a `BorderLayout`.
- `TrustCard.kt`: `TrustCard`, the question whether to trust a folder, and `trustQuestion(folder, dir)`.
- `Looks.kt`: `SessionLooks` (`WIDTH_EM`, `MARGIN_EM`, `fontSize`, fonts), shared with the page; colours and small Swing helpers.
- Pure, covered by tests:
  - `Completion.kt`: `completionToken(text, caret)`, `completed(...)`, `matchingCommands`, `matchingFiles`, `calledCommand`,
    `withDirectories`, `fileChoice`.
  - `ProjectFiles.kt`: `projectFiles(dir, limit)`, never on the EDT.
  - `PromptHistory.kt`: `earlier(text)`, `later(text)`. `RequestQueue.kt`: the open requests in order.
  - `QuestionAnswers.kt`: the answers being given. `PermissionText.kt`: `permissionText(request, current)`, `changedFile`,
    `suggestionText`, `denialText`, `PERMISSION_MODES`, `modeLabel`.
  - `Attachments.kt`: `attachFile`, `attachPixels`, `attached`, `imageType`. `RunningSettings` and
    `changedFlags(first, now)` in `SettingChips.kt`. `SessionDrafts.kt`: `Draft`, `DraftImage`, `SessionDrafts(dir)` (`read`, `write`), `returned(messages, draft)`.
- Swing, internal: `SessionComposer`, `CompletionPopup`, `SettingChips`, `RequestCard` with `PermissionCard` and `QuestionCard`.
- `SandboxSessionInput.kt`: `SandboxStartup` (in `plugin.xml`) registers Tools › Try Session Input and Paste Stand-in Image when `myair.sandbox` is
  set, which only `runIde` does.

## Invariants

- Nothing is allowed but by a click or a number key in the card, not in its first 500 ms, and not before it shows what
  would be done.
- The draft and its images are cleared only after the host took the message.
- `attach` throws while the session before still runs.

## Side Effects

- Application property `dev.myair.sessioninput.terminalCommands`: the commands the last session called terminal-only.
- Writes the draft to `~/.my-air/drafts/<session>`, and deletes it with the last of its text and images.
- Writes the model, effort and mode of the running session to `store.SessionSettingsStore`.
- Reads the files of `dir` (through git) and the file an edit would change, on pool threads.

## Verification

- Run: `./gradlew test --tests 'dev.myair.sessioninput.*'`; by hand Tools › Try Session Input in `runIde`.
