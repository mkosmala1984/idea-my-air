# sessioninput

## Overview

The bottom of the session view: the message field and, docked above it, the permission or question claude waits for. One
Swing component on a `sessionview.SessionHost`; it knows neither the thread's page nor the tab. Its behaviour is described
in `docs/internals/session-view.md`.

## Interface

- `SessionInput.kt`: `SessionInput(dir, session, drafts, settings, limits, parent, escaped, modelChanged)`, a panel and a `SessionHost.Listener`: `attach(host, session)` before the host
  starts, `started(capabilities, flags)` or `failed(problem)` after, `insert(text)`, `append(text)` (below the draft), `place(piece)` (with spaces around it, replacing nothing), `refreshLooks()`, `settingsKept`, `model`, `focusTarget`, `focusRequest()`. `escaped` may take Escape first. Its height follows its
  content, so it goes to the south of a `BorderLayout`.
- `LimitsLabel.kt`: `accountLimits(profile)`, the `AccountLimits` all views of a profile share. Internal: `limitTexts` and `limitLines`, what the row and the tooltip say (pure), `LimitsLabel` and the `LimitsRow` that gives it the room the chips leave.
- `TrustCard.kt`: `TrustCard`, the question whether to trust a folder, and `trustQuestion(folder, dir)`.
- `JobCard.kt`: `JobCard(state, openInTerminal, stop)`, what stands in place of the field while a background job runs the session; `JobState(status, asks, stopping)` and `jobAsks(waitingFor, tool, summary)`, what it says; `jobButtons(idle, openInTerminal, stop)`, its buttons, which wrap.
- `Appearance.kt`: `SessionAppearance` (`stored()`, `parse(stored)`, `columnWidth(fontSize)`, `resized(...)`) with `ThemeColor`, `Rgb`, `PromptStyle`,
  `SessionWidth`: how every session view looks; `contrast(a, b)`, `contrastWarnings(looks)`. Pure; kept by `MyAirSettings`.
- `AppearanceEditor.kt`: `AppearanceEditor(changed)`, its controls, and `showAppearancePopup(anchor)`.
- `Looks.kt`: `SessionLooks` (`columnWidth(available)`, `MARGIN_EM`, `fontSize`, `ideFont`, fonts, `textColor`), the look as Swing takes it;
  `SessionAppearanceListener.TOPIC`; `inFont` and `refreshFonts`, for parts that follow a change; colours and small Swing helpers.
- `Lines.kt`: `EvenLines`, the metrics of a font with lines of 1.6 font sizes, and `SessionTextArea`, `SessionCheckBox`, `SessionRadioButton`, which use them;
  text in a font of `SessionLooks` goes into one of these (`wrapped`), text in a font of the IDE's labels into `note`.
- `SessionComposer.kt`: `clipboard` and `copyOut`, the only ways from and to the clipboard, where the sandbox puts its stand-ins.
- Pure, covered by tests:
  - `Completion.kt`: `completionToken(text, caret)`, `completed(...)`, `apart(text, caret, piece)`, `matchingCommands`, `matchingFiles`, `calledCommand`,
    `withDirectories`, `fileChoice`.
  - `ProjectFiles.kt`: `projectFiles(dir, limit)`, never on the EDT.
  - `PromptHistory.kt`: `earlier(text)`, `later(text)`. `RequestQueue.kt`: the open requests in order.
  - `QuestionAnswers.kt`: the answers being given. `PermissionText.kt`: `permissionText(request, current)`, `changedFile`,
    `suggestionText`, `denialText`, `PERMISSION_MODES`, `modeLabel`.
  - `Attachments.kt`: `attachFile`, `attachPixels`, `attached`, `imageType`. `RunningSettings` and
    `changedFlags(first, now)` in `SettingChips.kt`. `SessionDrafts.kt`: `Draft`, `DraftImage`, `SessionDrafts(dir)` (`read`, `write`, `putBack`), `returned(messages, draft)`.
- Swing, internal: `SessionComposer`, `CompletionPopup`, `SettingChips`, `RequestCard` with `PermissionCard` and `QuestionCard`.
- `SandboxSessionInput.kt`: `SandboxStartup` (in `plugin.xml`) registers Tools › Try Session Input, Paste Stand-in Image, Copy to Stand-in (what a session view copies goes to the log, not to the clipboard) and Stand-in Limits when `myair.sandbox` is
  set, which only `runIde` does.

## Invariants

- Nothing is allowed but by a click or a number key in the card, not in its first 500 ms, and not before it shows what
  would be done.
- The draft and its images are cleared only after the host took the message.
- A component with a font of `SessionLooks` gets it through `inFont`, or it keeps the old one after a change of the look.
- `attach` throws while the session before still runs.

## Side Effects

- Application property `dev.myair.sessioninput.terminalCommands`: the commands the last session called terminal-only.
- Writes the draft to `~/.my-air/drafts/<session>`, and deletes it with the last of its text and images.
- Writes the model, effort and mode of the running session to `store.SessionSettingsStore`.
- Reads the files of `dir` (through git) and the file an edit would change, on pool threads.

## Verification

- Run: `./gradlew test --tests 'dev.myair.sessioninput.*'`; by hand Tools › Try Session Input in `runIde`.
