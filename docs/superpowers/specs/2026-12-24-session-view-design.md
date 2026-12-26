# Session view instead of the terminal

## TL;DR

- **Goal:** a session tab that renders the conversation itself, with its own prompt field, instead of claude's terminal UI.
- **Approach:** My Air hosts `claude -p` over stream-json, a web page (JCEF) draws the thread, a native Swing composer takes the prompt.
- **Mockup:** `2026-12-24-session-view-mockup.html` (same folder), with three thread styles.
- **Decided 2026-12-24:** stream-json; thread style A Document; `mermaid` and `chart` blocks in answers, no full OpenUI. The terminal stays one click away. The view is the default since 2026-12-26 (D9); until then the terminal was.
- **Decisions needed:** none.
- **Risks:** the control protocol is claude's SDK wire format and may change between releases; `/doctor`, `/color`, `/focus` and `/reload-plugins` work only in the terminal.
- **Out of scope:** plan, review, canvas and bot tabs in the first version, sessions of other programs, the phone app.

**Plan:** my-air/custom-session-viewer

## Engine

| | Stream-json (chosen) | Hidden terminal and transcript |
|---|---|---|
| Answer appears | as it is written | whole blocks, once they reach the transcript |
| Permission or question | structured request, answered by id | read off the screen, answered with key presses |
| Model, mode, interrupt | control requests with a reply | typed commands and Escape |
| Switch to the terminal | ends the process, then `claude --resume` | instant |
| Existing code | new process host | `TranscriptFeed`, `SessionPane.send` and `screenLines` |

Observed with claude 2.1.358 on Windows, model haiku, two runs of one session:

- Text and tool input arrive as partial events (`--include-partial-messages`).
- A permission prompt and `AskUserQuestion` arrive as `control_request` / `can_use_tool` (with `--permission-prompt-tool stdio`). Allowing, answering and denying work. Suggested permission changes come with the request.
- `set_model`, `set_permission_mode` and `interrupt` are acknowledged. A message sent while claude worked was taken into the session.
- `initialize` returns the slash commands and models; `system/init` lists the terminal-only commands.
- The process registers in `~/.claude/sessions/<pid>.json` as `interactive`, entrypoint `sdk-cli`, with status `busy` and `waiting` and a `waitingFor`, so the session list and attention queue have what they read today.
- The transcript goes to the usual directory and `--resume` continued it in a second stream-json process.

Not checked: resuming such a session in the terminal UI, image input, background tasks, `/clear` changing the session id, hooks and MCP servers of a real project, a long transcript's rendering speed.

## Parts

- **Host.** One process per session, apart from its tab, as `SessionTerminals` does for terminals. One process per session at a time: switching to the terminal waits for the turn's end or asks first. An unknown control request gets an error response and is shown in the thread; the protocol never answers "allow" by itself.
- **History.** Opening reads the transcript, then live events continue it. Both feed one turn model, joined by message uuid. The present `TranscriptFeed` keeps tool summaries only, so it needs the tool inputs, results and patches.
- **Thread.** A page of its own, built as `canvas-web` is, talking to the plugin as `CanvasBridge` does. Only turns near the viewport are in the DOM. Model output is untrusted: no raw HTML, no network, links and files open through the plugin.
- **Composer.** Swing, reusing `prompt/Composer.kt` and `PastedImages`, so IDE shortcuts, focus and IME work. Enter sends, Shift+Enter breaks the line, Escape interrupts. `/` lists commands, `@` lists files, Ctrl+V pastes an image. While claude works the button queues the message.
- **Limits.** Left of Send, in the row of model, effort and mode, how much of the account's 5-hour and weekly limits is used, in percent and never in money: `5h 6% · 7d 1%`, amber with a sign from 80%, red and bold from 95%, the resets and the time of reading in the tooltip. claude is asked, at most once a minute for all views of a profile; the plugin sends no request of its own. Unknown shows nothing. In a narrow tab only the limit nearer to its end stays, then none, before the chips wrap.
- **Requests.** A permission or question docks above the composer, always in the same place, and stays until answered. The draft in the composer is kept.

## Thread style

- **A Document (chosen).** One reading column; the prompt is a marked heading, the answer plain text. Tool work folds into one line. Suits long answers, diffs and diagrams.
- **B Chat.** Prompts right, answers in bubbles left. Familiar, but narrows code, tables and diagrams.
- **C Log.** Full width, a time column, dense. Closest to the console, best for following steps, weakest for reading.

In all three: finished tool work is folded, a failed or denied step with it (the folded line counts them), an edit shows a small diff that opens in the IDE's diff. A turn that has ended shows when, on its last line; one without a prompt follows the turn before it as a paragraph would.

## Charts and diagrams

- Claude writes fenced blocks in its ordinary answer: `mermaid` for diagrams, `chart` for bar, line and stat (a small JSON). A block draws when its fence closes. One that does not parse shows its source and the error.
- A short system prompt text describes both. In the terminal the same blocks stay readable as text.
- Full OpenUI is possible with the existing canvas library, but its system prompt is 47 kB for every session. Canvas folders remain the place for it.

## Contract between the plugin and the page

One JSON document per call, as `CanvasBridge` does. Names live in one `protocol.json` that tests of both sides check. An unknown message type or field throws on both sides.

A turn:

```
Turn   { id, prompt: { text, images: (number | null)[], time, pastes: [{ from, to }] } | null, state: "working" | "done" | "interrupted" | "failed",
         started, ended | null, items: Item[],
         changes: { files: File[], partial } | null }
File   { path, shown, state: "changed" | "created" | "deleted", added: number | null, removed: number | null }
Item   { kind: "text", id, markdown, streaming }
       { kind: "tool", id, name, summary, state: "running" | "done" | "error" | "denied",
         input, result: string | null, truncated, patch: { file, hunks: [{ oldStart, newStart, lines }] } | null,
         images: (number | null)[] }
       { kind: "notice", id, level: "info" | "wake" | "task" | "compact" | "error", text, short: string | null }
```

`images` has an entry for each image of the message: the number of claude's mark for it in the text (`[Image #3]`), or null when it is not certain which mark is its own. `pastes` are the parts of the prompt's `text` (UTF-16 units, in order, `to` exclusive) that were pasted: the page sets them off and never reads them as Markdown. A notice of level `wake` (a message) or `task` (work of claude's own that ended) says what made claude work without a prompt and starts its turn; `short` stands for a long `text` until the notice is opened. One of level `compact` marks where the conversation was compacted. Times are ISO-8601; `input` is the tool's input as JSON; `lines` keep their leading ` `, `+` or `-`; `result` is cut at 20 000 characters and then `truncated` is true. A result has `[image]` in place of each image, and the tool's `images` says where each of them begins in `result` (UTF-16 units, in order), or null for one behind the cut.

`changes` is null while the turn works and when it is not known to have changed a file. `path` is as claude named it, `shown` from the session's folder on when the file is in it. `added` and `removed` are the lines of the whole turn, both null when they are not known. `partial` is true when something ran that may have changed files claude does not record; the page then says that some may be missing.

Plugin to page, `window.mySession.apply(json)`:

- `{ type: "reset", turns, dark, look }` shows a whole thread.
- `{ type: "turn", turn }` adds the turn or replaces the one of that id.
- `{ type: "delta", turn, item, text }` appends to a streaming text item.
- `{ type: "theme", dark, look }` changes the theme or the look; the line being read stays where it is.
- `{ type: "points", rewind: string | null, newSession: string | null, compacted: string | null }` says what can be done at the user's messages: why going back or a new session cannot be had at any of them, null when it can, and the last turn a compaction covers, up to which there is no going back.
- `{ type: "find", step: -1 | 0 | 1 }` opens the search over the thread and takes the keyboard to its field (0), or goes to the next (1) or previous (-1) match, opening it first when it is closed.
- `{ type: "outline" }` opens the list of the user's messages over the thread and takes the keyboard to its field, or closes it.

How the thread looks, set by the user and resolved by the plugin for the one theme:

```
Look   { fontFamily: string | null, fontSize, textColor: "#rrggbb" | null,
         codeFamily: string | null, codeColor: "#rrggbb" | null,
         promptStyle: "block" | "bubble" | "plain", promptColor: "#rrggbb" | null, promptBold, promptMarkdown,
         width: number | null, copySelection, showWork }
```

`copySelection`: text selected in the thread is copied by itself, with the same `copy` message as a Copy button sends.

`showWork`: false hides the tool calls and the notices of level `task`, and with them every finished turn that has nothing else to show; edits, errors and what the turn does at the moment (its kind, without the command) stay.

`fontSize` and `width` are CSS pixels, `width` that of the column with its margins; null is the page's own font, the theme's colour, the whole page. Both sides check every value (a family's characters, a colour's form, a number's range), and the page puts none of them into a style as raw text.

Page to plugin, `window.mySessionPost(json)`:

- `ready`, `openUrl { url }`, `openFile { path, line | null }`, `openDiff { turn, item }`, `openTurnDiff { turn, path | null }` (what the turn changed in one file of its list, or in all), `openImage { turn, item: string | null, index }` (from 0, of the images in the result of the tool `item`, or of the turn's prompt when it is null), `copy { text }`, `scriptError { message }`, `ended { message }` (the page lost the thread), `finding { open }` (the search opened, and takes the keyboard, or closed), `jumped` (the search or the list of messages went to another place of the thread, so the plugin has the whole page painted anew), `outlining { open, back }` (the list of the user's messages opened, and takes the keyboard, or closed; with `back` the keyboard goes back to where it was, else the user took it elsewhere), `rewind { turn }`, `newSession { turn, x, y }` and `promptMenu { turn, x, y }` (at that place of the page, in CSS pixels), each with its `type`.

## Order of work

1. Process host and turn model, with a recorded stream as the test fixture.
2. Thread page: Markdown, tools, diffs, streaming, long history.
3. Composer and requests.
4. Tab integration: switch to the terminal and back, close confirmation, detached sessions, status.
5. Charts and diagrams.
