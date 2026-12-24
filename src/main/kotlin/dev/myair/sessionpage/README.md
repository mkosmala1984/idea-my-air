# sessionpage

## Overview

The thread of a hosted session as a session tab shows it: the page of `session-web/` in JCEF, its bridge, and the bar
that says what went wrong. `editor.SessionTerminals` makes one `SessionView` per session and hands it to the pane that
shows it. How it fits together is in `docs/internals/session-view.md`, "The tab".

## Interface

- `SessionView.kt`: `SessionView(tab)`, a panel and the `SessionHost.Listener`: `attach(host)`, `open()`, `rest()` (the
  session is in the terminal, the page goes), `started()`, `failed(problem)`, `problem(text, cause)`, `send(text)`,
  `interrupt()`, `screenLines(max)`, `working`, `asks`, `noPrompt`, `focusTarget`; `SessionViewTab`, what it asks of its tab
  (`project`, `dir`, `startAgain`, `openInTerminal`, `sessionChanged`). Below the page is the place for the prompt field.
- `SessionPage.kt`: the page: `begin(turns)`, `post(changes)`, `close()`, `component`.
- `PageProtocol.kt`: `PageRequest` and its `parse`, `applyScript`, `connectScript`, `themeMessage`, `isWebUrl(url)`,
  `sessionFile(path, dir)`; the plugin's side of `session-web/src/protocol.json`.
- `PageQueue.kt`: `PageQueue`, which joins the changes that wait for the page.
- `EditDiff.kt`: `editTexts(patch, current)`, the two sides of an edit's diff.
- `ScreenText.kt`: `screenText(...)`, `requestText(request)`: the thread's end as plain lines, for the remote control.

## Invariants

- The page is not trusted: every message is parsed strictly, and one that does not fit the contract is reported.
- The page opens nothing by itself; a web address must be http(s), a file must exist on this machine.
- The host's listener runs under the host's lock, so nothing here waits for the page or the EDT there.

## Verification

- Run: `./gradlew test --tests 'dev.myair.sessionpage.*'`; in the sandbox `tools/sandbox-ui/ui.sh say session=<id> text='...'`.
