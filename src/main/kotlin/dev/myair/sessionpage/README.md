# sessionpage

## Overview

The thread of a hosted session as a session tab shows it: the page of `session-web/` in JCEF, its bridge, and the bar
that says what went wrong. `editor.SessionTerminals` makes one `SessionView` per session and hands it to the pane that
shows it. How it fits together is in `docs/internals/session-view.md`, "The tab".

## Interface

- `SessionView.kt`: `SessionView(tab)`, a panel and the `SessionHost.Listener`: `attach(host, session)`, `open()`, `rest()` (the
  session is in the terminal, the page goes), `started(capabilities, flags)`, `failed(problem)`, `problem(text, cause)`, `send(text)`,
  `insert(text)` (into the message field), `place(piece)` (the same, apart from the words around it), `append(text)` (below what is written there), `listMessages()`, `askTrust(folder)`, `follow(host, session, state)`, `jobDoes(state)`, `jobStopped()` and `follows` (a background job runs the session), `engaged`, `interrupt()`, `screenLines(max)`, `working`, `asks`,
  `noPrompt`, `focusTarget`, `settingsKept`, `model`; `SessionViewTab`, what it asks of its tab
  (`project`, `dir`, `profile`, `transcripts`, `startAgain`, `openInTerminal`, `stopJob`, `trust`, `sessionChanged`, `transcript`, `startFrom(point)`). Below the page is its `sessioninput.SessionInput`, between them the `remarks.RemarksBar`.
- `SessionPage.kt`: the page: `begin(turns)`, `post(changes)`, `show(points)`, `restyle()`, `closeEnlarged()`, `find(step)`, `outline()`, `close()`, `component`.
- `PageProtocol.kt`: `PageRequest` and its `parse`, `applyScript`, `connectScript`, `pageLook(looks, dark, fontSize)`, `themeMessage`, `closeEnlargedMessage`, `isWebUrl(url)`,
  `sessionFile(path, dir)`; the plugin's side of `session-web/src/protocol.json`.
- `ThreadFind.kt`: `ThreadFind(view, focus, page, parent)`, the IDE's Find shortcuts for the page's search, `told(open)`; `FindStep`, `findMessage(step)`.
- `ThreadOutline.kt`: `ThreadOutline(view, focus, page)`, which opens the page's list of the user's messages (`ask()`) and gives the keyboard back (`told(open, back)`); `outlineMessage()`.
- `PageFocus.kt`: `PageFocus`, who gets the keyboard back when the search or the list (`PageOverlay`) closes, shared by both.
- `WholeFrames.kt`: `WholeFrames(platform)` and its `Factory` for a `JBCefBrowser`: every frame of the browser copied whole, as the platform loses parts of them.
- `SessionImageFile.kt`: `SessionImageFile`, an image of a message or of a tool's result for the image viewer, and its `imageName`.
- `PointActions.kt`: going back to a message and a new session from it; `NewSessionPoint`, what the tab starts. `PointDialogs.kt`: its question and popup. `Points.kt`: `Points`, `pointsOf`,
  `pointsMessage`, `rewindConsequences`, `newSessionSettings`, `keptEffort`: when they are offered and what is said (`Points.COMPACTED` stands in `session-web/src/thread/points.ts` too).
- `PageQueue.kt`: `PageQueue`, which joins the changes that wait for the page.
- `EditDiff.kt`: `editTexts(patch, current)`, the two sides of an edit's diff.
- `TurnDiffs.kt`: `turnDiff(versions, dir)` (`TurnDiff`), what a diff of a turn shows and says above it; the diff takes remarks (`remarks/`).
- `ScreenText.kt`: `screenText(...)`, `requestText(request)`: the thread's end as plain lines, for the remote control.

## Invariants

- The page is not trusted: every message is parsed strictly, and one that does not fit the contract is reported.
- A page that lost the thread (`PageRequest.Ended`, or its process died) is closed and replaced only on the user's Show Again; the process and `SessionInput` do not depend on it.
- The page opens nothing by itself; a web address must be http(s), a file must exist on this machine.
- The host's listener runs under the host's lock, so nothing here waits for the page or the EDT there.

## Verification

- Run: `./gradlew test --tests 'dev.myair.sessionpage.*'`; in the sandbox `tools/sandbox-ui/ui.sh say session=<id> text='...'`.
