# Session view: the stream-json process and its thread

`sessionview/` hosts a `claude -p` that speaks stream-json and turns what it says into the thread the session view draws. The design and the contract with the page are in `docs/superpowers/specs/2026-12-24-session-view-design.md`; the tab that shows it is described under [The tab](#the-tab). The bottom of the view, the message field and the requests, is `sessioninput/`. Everything below was observed with claude 2.1.358 on Windows. The format is that of claude's Agent SDK, undocumented, and may change with a release.

## The process

`SessionProcess` runs `claude` with `streamArgs`: `-p --input-format stream-json --output-format stream-json --verbose --include-partial-messages --permission-prompt-tool stdio --replay-user-messages`, and `--session-id <uuid>` or `--resume <id>`. `streamEnv` removes every `CLAUDE*` variable the IDE has, then sets the profile's `CLAUDE_CONFIG_DIR`.

- **Registry and transcript** are the usual ones: `sessions/<pid>.json` with kind `interactive`, entrypoint `sdk-cli`, and a transcript of the same format. The status is `idle` within a second after a turn (20 ms after the result when measured), `busy` during it, `waiting` with `waitingFor` `permission prompt` or, for `AskUserQuestion`, `input needed`; it lags a request by some milliseconds.
- **Terminal and back:** `claude --resume <id>` in the terminal UI shows the whole conversation and goes on with it, and a later stream-json `--resume` knows what was said there.
- **End:** claude exits when its stdin ends, so also when the IDE dies: at once when idle, but only after the running turn when it works, and a command it runs is waited for (a 45 s one kept it alive for 45 s). A request left open is given up. `SessionHost.close` therefore interrupts first and kills the process tree after a grace period; only when the returned future completes may the session start elsewhere. The exit code is 1 when the last turn failed or was interrupted, so it says nothing by itself.
- `--resume` of an unknown id prints `No conversation found` to stderr, gives a `result` with `errors`, and exits.
- `set_permission_mode bypassPermissions` is refused unless claude was started with `--dangerously-skip-permissions`.

## Lines on stdin

```
{"type":"user","message":{"role":"user","content":"text" | [text and image blocks]},"parent_tool_use_id":null,"uuid":"<ours>"}
{"type":"control_request","request_id":"<ours>","request":{"subtype":"initialize" | "interrupt" | "set_model" | "set_permission_mode" | "apply_flag_settings" | "get_settings" | "get_usage" | "rewind_conversation" | "rewind_files", ...}}
{"type":"control_response","response":{"subtype":"success","request_id":"<claude's>","response":{"behavior":"allow","updatedInput":{...},"updatedPermissions":[...]}}}
{"type":"control_response","response":{"subtype":"success","request_id":"<claude's>","response":{"behavior":"deny","message":"..."}}}
{"type":"control_response","response":{"subtype":"error","request_id":"<claude's>","error":"..."}}
```

- The message's `uuid` becomes that of its transcript line, which is what joins the live thread with the transcript.
- Images are base64 blocks (`source.type` `base64`), with or without text. A slash command goes as plain text.
- **Effort** has no request of its own (`set_effort` is refused). `apply_flag_settings` with `{"settings":{"effortLevel":"low"}}` changes it for this session, and claude acknowledges a level it does not know too, changing nothing; `get_settings` answers with `applied` `{model, effort}`, so `setEffort` reads that back. `/effort` in a message works as well.
- `AskUserQuestion` is answered by allowing it with its input plus `answers`, keyed by the question's text.
- `updatedPermissions` are entries of the request's `permission_suggestions`, as claude worded them.

## Lines on stdout

- `control_request` / `can_use_tool` asks for a permission (`agent_id` when a subagent asks); `control_cancel_request` withdraws it, as an interrupt does. Any other subtype, and a request that cannot be read, gets an error response and a notice in the thread: nothing is ever allowed without the user. `control_response` answers our requests and also echoes our answers under claude's ids.
- `system/init` comes at the start of every turn, with the session id, the model, the mode and `terminal_slash_commands` (`doctor`, `color`, `focus`, `reload-plugins`).
- `system/status` with a `permissionMode` tells a mode changed within a turn, such as by a permission allowed with its suggestion.
- `set_model` also prints a `user` line with `isReplay` and `local_command_run` (`Set model to ...`), but not before the first message. When claude is idle no `result` follows it, so it starts no turn: see "Changed settings" below.
- A message with a command claude runs without the model (`/context`, `/effort low`) is a turn like any other: `started`, a `<synthetic>` answer, the echo, a `result`. The echo names the command an alias stands for (`/cost` is `/usage`), and so does the transcript.
- `rate_limit_event` tells how much of the account's limits is used; see [The account's limits](#the-accounts-limits).
- `command_lifecycle` says of a sent message that it is `queued`, `started`, then `completed` or `cancelled`. `started` is what begins a turn.
- `stream_event` holds the API's partial events. The whole block follows as an `assistant` line, one per block, before its `content_block_stop`; its uuid is that of the transcript line.
- `result` ends a turn. Interrupted: subtype `error_during_execution`, `terminal_reason` `aborted_streaming` or `aborted_tools`, after a user line `[Request interrupted by user...]`. An API error is a `result` with subtype `success` and `is_error`, after a `<synthetic>` assistant line with `is_api_error_message`.
- `parent_tool_use_id` marks what a subagent says and does; the thread leaves it out, as the main transcript has it in another file.
- A kind this build does not know shows nothing and is reported once per session through `OnProblem`; see [Kinds of messages](#kinds-of-messages).

## Kinds of messages

The kinds come from the types of `@anthropic-ai/claude-agent-sdk` 0.3.358 (`sdk.d.ts`, the release of claude 2.1.358: `SDKMessage`, `StdoutMessage`, `SDKControlRequest`), the names in claude's binary, which has some the types leave out, and what recordings and real transcripts hold. For a new claude compare the types of the SDK release with the same last number.

- **Shown:** `informational`, `compact_boundary` (a notice of level `compact`; after `/compact` the command's own output takes its place, at that level), `model_refusal_fallback` (the notice claude words itself: another model answers from here on), `local_command_output` (as the output of a command), and `session_writes_lost` when the transcript lost lines, which is told nowhere else.
- **Used:** the `task_*` ones and `background_tasks_changed` (what woke claude), `init`, `status`, `command_lifecycle`, `conversation_reset`.
- **Ignored, as the thread has nothing to show from them:** `vcs_state_changed` (`kind`, `branch`, `cwd`; it comes before the result of a tool that made a commit, not for `checkout -b` nor for a branch switched outside), `permission_check_status` (`tool_use_id`, `status`, seen as `checking`: claude checks whether a tool may run; the tool is shown as running meanwhile; not in the SDK's types), `permission_denied` (the tool's result says it), `model_refusal_no_fallback` (an error in the answer says it), `mirror_error` (only for a host that keeps transcripts itself), `memory_recall`, `notification` (a passing line of the terminal), `active_goal`, `per_turn_effort_changed`, and progress of claude's own. `shell_cwd` and `task_list_status` are named in the binary only and never came in a recording.
- **Content blocks:** `fallback` and `compaction` are marks a `system` line tells in words. In a message of the user only text, images and tool results are known.
- **Control requests:** `can_use_tool` is answered by the user. `elicitation` (an MCP server asks for input), `request_user_dialog`, `hook_callback`, `mcp_message` and any other are refused with an error and a notice. The last three come only to a host that offered them at `initialize`, which ours does not.

**What the user is told.** An unknown `system` message or line goes to the IDE's log as an error, for us, and nowhere else (`UnknownNews`): claude tells of itself there, new ones come with every release, and the SDK's own rule is to ignore them. An unknown type of message, an unknown content block, an unknown line of the transcript's tree with a `message`, and a line that cannot be read also bring up the bar "could not read a part of this session", since each may be something said in the conversation that the thread now lacks.

## The account's limits

`get_usage` with `skip_behaviors` (else claude scans the transcripts of seven days) and `detached` (later messages do not wait for the answer) gives them. Measured with claude 2.1.358:

- **It is free.** claude sends a `GET /api/oauth/usage`, no request to a model: before the first message the answer has an empty `model_usage`, no API time and no cost. It works before the first message and while a turn runs. A session waiting for the trust question has no process to ask.
- **Not to be asked often.** After ten requests in two and a half minutes the service answered 429, and claude asked it no more for 300 s, giving `five_hour` and `seven_day` from the headers of its last response instead. Hence one question a minute at most (`AccountLimits.EVERY`).
- **How old an answer is, it does not say.** claude answers from a snapshot shared by its processes (`cachedUsageUtilization` in `.claude.json`) while that is younger than about a minute; when the service cannot be reached, from an older one too (seen at two minutes, the bound is not known). So "Read" in the tooltip is when claude told, and the numbers may be a minute older, or more without a network.
- **Units.** `five_hour`, `seven_day` and `model_scoped[]` (`display_name`, such as Fable) have `utilization` in percent, rounded up, `utilization_precise` to one decimal, and `resets_at` as an ISO time. 1.2% is 2 in the first and 1 in the event, so the precise one is rounded; only `utilization` 100 means reached. `seven_day_opus` and `seven_day_sonnet` were null here.
- **No limits:** `rate_limits_available` false and `rate_limits` null, seen with an API key and without a login.
- **`rate_limit_event`** comes just before a `result`, but only when something changed: not after every turn. The two windows are in `rate_limit_info.unifiedWindows` as fractions with `resetsAt` in Unix seconds; the SDK's types leave that field out. `status` `rejected` with a `rateLimitType` names the limit that is reached (from the types, never seen).

`AccountLimits` holds what was told last, one per profile for all views of the IDE (`accountLimits`). It is asked when a view comes into sight, when its claude has started and after a turn, and takes events as they come. A turn that ends within the minute is made up for by the next look of a visible view, once a minute, which asks only then or when a window is over. An error, no answer within 30 s or an account without limits takes the numbers away; an answer that cannot be read is an IDE error once.

`LimitsLabel` shows them left of Send: `5h 6% · 7d 1%`, from 80% amber with a sign, from 95% red and bold, a reached one with the time it starts anew where there is room. `LimitsRow` gives it only what the chips leave on one line: both windows, else the one nearer to its end, else nothing. A window whose reset has passed is left out. No amounts of money are shown, though the answer has fields for them.

## What happens to a message sent while claude works

- **A tool runs:** claude reads it after the tool's result and goes on in the same API turn. One `result` names both messages in `user_message_uuids`. The transcript has no user line for it but an attachment `queued_command` with `source_uuid`. The contract's turn has one prompt, so the thread ends the turn there and starts another with the message.
- **Claude writes its answer:** the message waits and starts a turn of its own after the `result`. Several waiting ones are taken up together: one user line, the texts joined by a line break, with the last uuid and the others in `mergedSendUuids`. The thread shows one turn under the first uuid.
- **An interrupt** leaves the queue as it is (`still_queued` in its reply): the next message starts at once.

`SessionHost.queued` lists the messages that wait; they are no turns yet. The field shows them whole, scrolling above eight lines.

## Pasted text

claude's terminal and its desktop app write a paste into the prompt as `<pasted_content id="1a2b">`, a line break, the text, a line break, `</pasted_content id="1a2b">`; text sent over stream-json has no such marks unless the user typed them. `Prompt.of` takes the marks away wherever a prompt is read and keeps the places (`Prompt.pastes`), so the page, the field's history and the remote control never show them. Only a pair with one id counts, and what is between is taken as it is: anything else that looks like a mark is the user's words. claude itself writes a mark within a paste with a backslash (`<\pasted_content`), which is left so. The page shows a paste on a sheet of its own, of a long one six lines and a button; typed text is cut at 16 rem as before.

A message may also begin like a line of claude's own (`[Request interrupted by user`, `<local-command-stdout>`, `<task-notification>`), as one pasted from a log does. It is the user's when the transcript's line has a `promptSource` other than `system` and no other `origin` than `human`, or live when this host sent it (`UserText.isTyped`, `liveUser`). A leading `<system-reminder>` is still dropped: the desktop app puts its own there under the same marks.

## `/clear`

The process goes on under a new session id: `conversation_reset`, then `init` with the new id; the registry file keeps the pid and gets the new `sessionId`, as in the terminal, and a new transcript starts with the command. The thread is reset to that turn and `SessionHost.Listener.info` tells the id.

## One thread from two sources

`SessionThread.load` reads the transcript of a session no process runs, `event` takes the stream. Both give the same ids (see its KDoc), so overlap changes nothing; `SessionThreadTest` checks for every recording that live, transcript, and one after the other give the same turns. The times of a turn's start differ by milliseconds.

- The transcript has no line for the end of a turn. One that ends in an answer is done, one with the interrupt line interrupted, one with an API error failed, and any other was cut off with its process and counts as interrupted.
- A tool is `denied` when it did not run (`toolDenialKind`, live `non_execution_kind`); one stopped while it ran carries the same kind and is told apart by `toolCallEnded` / `call_ended` `stopped_during_run`.
- A notice of the host itself (a refused control request, an unexpected end) and some `informational` ones of claude are not in the transcript and are gone after reopening.

## Turns nobody prompted

Such a turn starts with a notice of the level `task` for a background task or a hook, and `wake` for a message or a continuation (`Wake.kt`), on one line in the page that opens where it does not fit, the same live and from the transcript: `Background task finished: <name>` (or `failed`, `stopped`), `Message from session "<name>"`, `Message from subagent "<name>"`, `Continued after the usage limit reset`, or `Woken by a hook or a background task` when claude names nothing, as for a hook with `asyncRewake`. Its id starts with `wake-`. claude names a command without a description by the command itself; the closed line then shows only its first part that does something (`shortCommand`: no `cd`, variables, `env` or redirections), and the whole is in the tooltip and in the opened line.

- **A message** of another session, or a background subagent's report, is a `user` line with `origin.kind` `peer` and one uuid in both sources, which is the turn's id. Between sessions a `command_lifecycle` `started` comes before it, for a subagent nothing does.
- **A background task** is a `user` line with a `<task-notification>` in the transcript, but the stream shows only `system/task_notification`, at the moment the task ends and with another uuid; the turn has the id of its first answer. claude takes it up after the turn it works on and after the prompts that wait. It may take note of one without a word (a `result` with that origin and no answer): the next answer without a prompt then names both. A foreground command gets a `task_notification` too; `background_tasks_changed` tells which are in the background.
- **A hook's** wake shows in the stream only as the `origin` of the `result`, so live its notice comes when the turn ends.
- **Read in the middle of a turn**, any of them is an attachment in the transcript, and a `user` line with an `origin` in the stream; it starts no turn and gives no notice.
- The continuation after a usage limit was seen in transcripts only, never live.

## Changed settings

Only a message or a wake opens a turn. A changed effort or mode leaves nothing in the thread: claude answers the request, and for a mode adds `system/status`. A model changed by `set_model` is an info notice at the end of the last turn.

The transcript has it as a `/model` command with its output in a `user` line, as when typed in the terminal; a `/model` sent as a message has its output in a `system` / `local_command` line, and stays a turn. claude records a change made while it works only after the turn, so the live notice waits for the `result` too. A change no message followed is recorded nowhere and is gone after reopening.

Any other command output that comes while claude is idle is a turn that is done at once.

## Rewound conversations

A rewind in the terminal (Esc Esc, `/rewind`) deletes nothing: the next message gets the line before the rewound one as its `parentUuid`. `rewoundLines` follows the parents from the last line and leaves out a message (a prompt, a wake, a compaction) off that path with everything after it. Being off the path is not enough by itself: results of parallel tools, hook output and the text of skills are side leaves of a talk nobody rewound. At a `compact_boundary`, whose parent is null, it goes on from `logicalParentUuid`, or from the line before when that one was written later. An unknown parent on the path is reported and the thread shown whole.

A rewind in the terminal followed by nothing, whose claude was then killed, leaves no trace in the tree, and the thread still shows the message; `/exit` writes lines on the new branch. One asked over stream-json leaves a line at once, which counts until a line of the conversation is written after it:

```
{"type":"last-prompt","leafUuid":"<the last line kept>" | null,"explicit":true,"rewound":true,"cutUuid":"<the first line taken out>","sessionId":"..."}
```

The scanner reads the same line: the context meter goes back to the tokens of the last reply kept (`UsageState.points`).

## Going back, and a new session from a message

Both are offered at every message of the user's (`sessionpage/PointActions`): two buttons beside its time and the same in the menu of the right button. My Air writes nothing into a transcript; claude does both. Measured with claude 2.1.358:

- **`rewind_conversation`** `{target_message_uuid, last_seen_user_message_uuid, interrupt_if_running, replaces_restart}` cuts before the target, in the same process and session, also at the first message. Without `last_seen_user_message_uuid` any target but the last message is refused as stale. `replaces_restart` stops the session's background tasks as well. A refusal is a success with `rewound: false` and a `reason` (`ControlProtocol.REFUSALS`). No event tells of it, so `SessionThread.rewound` takes the turns out once claude has answered.
- **The target** is the uuid the message was sent with; of messages claude read as one it is the last (`TranscriptPoint`).
- **Queued messages** are taken back first (`interrupt` with `cancel_queued`, which names them in `cancelled`), as claude refuses with `commands_queued`. They come back into the field after the message, above a draft that was there.
- **A compaction** ends what can be gone back to: a new process does not know the messages before it (`target_not_found`). So the button is off up to the last turn a compaction covers (`SessionThread.compacted`), although the process that compacted still could.
- **Files** go back only when the user ticks it. `rewind_files` `{user_message_id, dry_run}` needs `CLAUDE_CODE_ENABLE_SDK_FILE_CHECKPOINTING=true` in the environment of the turns in question, which `SessionTerminals` sets for every session it hosts. A dry run gives the list for the question; without a checkpoint (a turn of the terminal, a message sent into a running turn) the choice is not shown. A file comes back whole, with whatever anybody changed in it since; what Bash changed is not covered.
- **A new session** starts with `--session-id <new> --resume <source> --fork-session --resume-session-at <line> --name "Fork: ..."` (`SessionStart.Fork`). The line is the last that stays: the parent of the message's line, or the end of its answer. `--resume-session-at` works with `-p` only, also before a compaction and while the source works. Before the first message it is simply a new session.
- **The fork has no transcript until its first message.** Until then its thread is read from the source (`SessionHost.load(file, upTo)`), it stays out of the terminal, offers neither action, and starts again as a fork: where it began is in `~/.my-air/forks/<session>.json` (`SessionForkStore`). If the source was rewound past the line meanwhile, claude ends with "No message found".
- **The system prompt** is recorded in a transcript and copied with it. A fork of a session with a prompt of its own (a manager, a thread, a bot) would go on as that one, so every start of it has `--system-prompt-snapshot off` and a sentence that says what it is (`ForkOrigin.ownPrompt`). It is filed in the folder its source manages, else in that of its source.
- **Another model** has none of the conversation in its prompt cache; the popup says how many tokens its first message reads anew.

## The message field and the requests

`SessionInput` (`sessioninput/`) is one Swing component without knowledge of the page or the tab. Whoever holds it gives it each host (`attach`, before the start), what `start` answered (`started`), and passes the host's listener on to it. It outlives hosts, so a draft stays when the session goes to the terminal and back.

- **Draft.** Text and images are kept in `~/.my-air/drafts/<session>` (`SessionDrafts`), written half a second after an edit and when the field goes, so they survive a closed tab and an IDE restart. An empty field has no directory. The draft follows the session to its new id on `/clear`, and messages claude had not read when it ended with no tab open join it.

- **Sending.** Enter sends, Shift+Enter breaks the line, Escape first closes the list and otherwise interrupts a working turn. The text goes away only when the host took the message. Messages claude had not read when it ended (`SessionHost.unread`) come back in front of the draft, with their images. A message sent to an idle claude is in the queue for a moment; it is shown as queued only after 400 ms.
- **Lists.** `/` at the start of the message lists the commands of `initialize`; those `init` calls terminal-only are gray and refused, also when typed. `init` comes with the first turn only, so the names are kept in the application property `dev.myair.sessioninput.terminalCommands`; before the first session ever they are not marked. `@` lists what `git ls-files` gives (outside a repository a walk without hidden directories, at most 20 000 files), read on a pool thread anew for each `@`. The list never has the focus.
- **Images** are attachments, other files `@` mentions. Claude's limits are met before sending: at most 2000 pixels a side and 3.7 MB, as a JPEG when a PNG is heavier. A clipboard that also has text pastes the text (spreadsheets give a picture along).
- **Up** in an empty field walks back through the prompts of the thread, Down forward; an edited one is a draft and stays.
- **Chips** show a change once claude took it, and read model and effort again after every turn. The effort chip is disabled, with the reason as its tooltip, for a model without levels.
- **Settings outlive the process.** Model, effort and mode belong to a process of claude, so what a session was started with and what the user changed with the chips is kept in `~/.my-air/session-settings/<session>.json` (`store/SessionSettings.kt`), written at each change, and goes as flags to the next process: after a switch, a closed tab, an IDE restart, and under the new id after `/clear`. "Ask" must not turn back into a freer default. `nextSettings` decides:
  - A tab opened anew with flags of its own (a thread woken with the project's mode) cannot loosen the mode kept.
  - My Air is not told what the user changes in a terminal. When the process ends or its tab closes, the mode is read from the line below claude's prompt (`terminalMode`) and kept; then the stricter of the kept mode and the last `permissionMode` of the transcript counts. A change without a message after it is in neither when the IDE dies or while claude shows a dialog in place of that line. Model and effort changed there are not picked up.
  - A session the view never ran takes a strict last mode from its transcript, but not `auto` or `bypassPermissions`, which a script may have given it. In the terminal such a session stays as claude starts it.
  - A mode this build does not know stops the start.
- **Requests** wait in `RequestQueue` and show one at a time. A card never takes the focus by itself; Alt+Up moves there and Alt+Down or Escape back. The number keys answer a permission and choose options; Enter sends the answers of questions, and on a permission does nothing but in the reason field, where it denies. For 500 ms after a card appears nothing in it answers, so a double click or a key meant for the card before cannot allow the next. A permission can be answered only once what it would do is shown: an edit or write is compared with the file as it is, read off the EDT. Input the card does not draw is listed, and a suggested change this build has no words for is shown as its JSON.
- **Denying** sends claude who denied and the reason: a bare "no" was taken for a broken tool.
- **Width:** `SessionLooks.columnWidth` is the `width` the page gets, and `MARGIN_EM` the margin of `.thread` in its `session.css`; see [The look](#the-look).
- Text of claude's never reaches a Swing label or tooltip as HTML (`plainText()`, `wrapped()`).

To try it: `runIde`, then Tools › Try Session Input, which only the sandbox has. Tools › Stand-in Limits, there too, shows drawn-up limits, the next ones at each call (85%, 97%, the week at 97%, a reached one, one that is over after 15 s, none), until claude tells the real ones. So is Tools › Paste Stand-in Image: from then on Ctrl+V in a message field pastes a drawn image and leaves the clipboard of the machine alone. That holds only in an active window: in an inactive one Swing pastes by itself, so `ui.sh key` refuses Ctrl+V there; `ui.sh drop` gives an image without a clipboard.

## A reference from the editor

Add to Claude Session (`AddToSessionAction`, Alt+K, the editor's context menu) puts `@path#L10-L25`, `#L10` for one line or `@path` without a selection into the message field of an open session, unsent, and moves the focus there. A tab that follows a [background job](#a-session-a-background-job-runs) has no field: nothing is added, and the notification offers Open in Terminal and Try Again. The parts another action needs, such as remarks on changed lines, are `putIntoSession(project, file, show, text)` (`editor/PutIntoSession.kt`) and the pure rules in `editor/SessionChoice.kt`.

- **What claude does with it** (2.1.358, `-p` with haiku): it finds the file for relative and absolute paths, `/` or `\`, `(`, `[`, `#`, `@`, `,` and Polish letters in the name, and for a path with a space quoted with the lines inside or after the quotes; My Air writes them inside. The lines are only words to the model: a small file is attached whole, of one too large to attach the model reads the named lines with Read.
- **Which session** (`chooseSession`): among the sessions open as tabs in this window, folder tabs included, those working in the file's work tree count; the one looked at last is taken (`ActiveSession.recent`, since the project opened), or the only one. Otherwise a popup asks, with the sessions of other work trees and projects marked as such and a new session, which opens the composer on the file's work tree with the reference typed in. A detached session and one open in another window are not offered. A file in no repository counts as the window's project's.
- **The path** is relative to the directory of claude's process when the file lies in it. For a session in another work tree it is absolute: that tree's own copy may have other lines, and the user pointed at this one. So it is for a session that moved (`EnterWorktree`, `cd`), and in the composer of a new session for a file of a linked worktree, as the composer can still move the session elsewhere. A configuration picked there without a directory or worktree of its own leaves the session in the file's work tree (`inPlaceOf`).
- **The document** is saved first, as claude reads the disk. A file in an archive or of an old revision, and a notebook, whose cells have other lines than its JSON, disable the action, and its text says why.
- **In the view** the text goes to the caret with spaces around it (`apart`); a selection stays. An open permission or question is not touched, only the focus is in the field. While the trust question stands in place of the field, the text is in the field behind it and a notification says so.
- **In the terminal** it is pasted (bracketed, without Enter), and only while the line with the permission mode shows under claude's prompt (`terminalMode`), which it does while claude works too. A permission, a question, a menu and the start show none: then nothing is typed, and after 3 s (30 s when claude only starts) a notification offers Try Again and Open in Session View. Measured in a pseudo terminal: a paste at a permission opens a prompt beside it and answers nothing; in an `AskUserQuestion` it becomes the text of the own answer, which the next Enter would give, hence the check.

## The tab

A session tab has a look, `SessionLook`: `VIEW` (the default) or `TERMINAL`. Settings › Tools › My Air › "Open sessions in" chooses it for new, resumed and scheduled sessions and the runs of bots. The tab's URL keeps it: `&look=view` marks the view and no mark means the terminal, whatever the setting's default is, so a restored tab opens as it was. `myAir.xml` holds only what differs from the default, so a terminal left as it was while that was the default counts as the view now. The first tab of a new profile is always a terminal, as `claude -p` cannot sign in.

The manager of a plan, review, canvas or bot has the same two looks in its folder's tab, under a header of its own (`ManagerSession`):

- **Which one:** a manager shows as "Open sessions in" says (`managerLook`) unless a look was chosen for its folder. That is kept in `~/.my-air/folder-looks.json` (`FolderLookStore`), apart from the folders' own files, whose readers refuse a key they do not know; an older My Air never reads it and starts managers in the terminal. `SessionTerminals.choose` keeps what the user switches to, and a running session made a manager keeps the look its process has when that is another (`FolderTabs.keepLook`); a mere start keeps nothing, so other folders follow a changed setting. A manager that a background job runs shows in the terminal, as the view only follows a job; that is not a choice and is not kept. The entry of a deleted folder stays, as Folder History can bring the folder back.
- **Messages to a manager** (answers to a plan's questions, a review's buttons, a canvas click, a hand-over): `SessionPane.send` goes to `SessionTerminals.send`. While no claude takes messages (it starts, or the trust question is open) they are held and sent one by one after the first message; one that ended is started again. When that start fails, is given up, or attaches to a background job, they go to the message field, or to the draft when the view is gone.
- **Size:** the splitter keeps each half at its smallest size. `ManagerSession` asks for the width the field's buttons need, never for that of its title, and the height of a request with a few lines of the thread above it.

`SessionTerminals` runs both kinds of process under the same rules (detaching, retiring, close and exit confirmations, statuses, re-targeting by pid). What differs for a hosted one:

- **The view belongs to the process, not to the tab.** `SessionView` (package `sessionpage`) is the `SessionHost.Listener`; a pane borrows it. It outlives a tab's move, a restart and a spell in the terminal, where its page is given up (`rest`) and made anew.
- **Status:** the registry's, but `working` while the host works and `needs input` while a request is open, as the registry lags.
- **Exit code** says nothing, so any end claude was not told to make shows a bar with Start Again and Open in Terminal. So do a missing `claude`, a failed start and no answer to `initialize` within 60 s; the thread read from the transcript stays below.
- **Input:** one `SessionInput` per `SessionView`, below the page. `send` gives the text to the host as it is, never through a message file; text put into the prompt unsent (`type`, a skill from Session Context) goes to the caret of the field. Escape closes an enlarged diagram, wherever the focus is, and otherwise interrupts, in the page as in the field.
- **Figures:** the system prompt of a session started in the view ends with `session/figures-prompt.txt`, after the prompt of the folder the session manages (`sessionPrompt`). Claude takes a session's system prompt from its first request and builds it anew only after a compaction or `/clear`, so a session begun in the terminal learns of figures only then; one begun in the view and taken to the terminal shows them there as code.

### The trust question

`claude -p` does not ask whether to trust a folder: it runs the project's hooks and helpers and connects its MCP servers. So `SessionTerminals` asks before the first start of the view there (`TrustCard`); without a yes nothing starts, and Open in Terminal leaves the question to claude.

- **Which folder** (`trustScope`, measured with claude 2.1.358): in a repository a yes for any folder from the session's up to the top of its work tree counts, and in a linked worktree also one for the main checkout, but none above the repository; elsewhere any parent's counts. A `.git` file is believed only when the repository points back at it.
- **Whose yes** (`TrustedFolders`): claude's own (`hasTrustDialogAccepted` in `~/.claude.json`, or `.claude.json` of the profile), or one given here. That file is rewritten by every running claude, so My Air only reads it and keeps its own answers in `~/.my-air/trusted-folders.json`, per profile. The home directory is trusted for the one start only, as in claude.
- **What follows:** the terminal still asks by itself in a folder trusted only here, and until it was answered there claude ignores the `permissions.allow` and `additionalDirectories` of the project's settings.
- **Sessions nobody looks at** (scheduled, threads, started by an agent) wait too: they are listed as needing input ("trust in its folder"), a notification opens them, the remote control answers `needs_trust`, and a scheduled run's time to start counts from the answer.

### Never two processes of one session

- Every start, of either kind, first waits for the end of the process this IDE told to end (`SessionTerminals.ending`, up to 20 s, then an error in the tab), then goes through `SessionProcesses.free`, which every start on an existing session passes, a wake of a thread included: it reads the live registry and, when no entry has the session, waits for a process that has it all the same. claude deletes its entry about a second before it exits. Such a process is known by the last entry seen of it, else by the session in its command line, so also after a restart of the IDE. After 20 s nothing starts, the tab names the process, and nobody ends it. Not known is one that changed its session (`/clear`, `/resume`, `--continue`) and deleted its entry before this IDE first read the registry. A session another process runs shows "Running elsewhere" with Open Anyway, which counts for one start.
- **Switching** (`SessionTerminals.switch`: header button, tab menu, Tools) reads the registry anew, asks when the session works, ends the process and starts the other kind with `--resume` and the tab's own flags. The first message is not sent again. A session without a transcript yet starts with `--session-id`. A tab that shows a background job switches without a question, as the job goes on; only a folder's manager that runs as one stays in the terminal.
- **Exit:** a hosted claude would finish its turn after the IDE is gone, so `dispose` waits up to 3 s for the interrupted ones.

### A session a background job runs

A thread of a Claude project, or a session parked with `/bg`, runs as a `claude --bg` job. The view then follows it (`SessionTerminals.follow`) and starts no claude:

- **Why it only follows** (tried with claude 2.1.358): no command of claude answers a permission or question of a running job or sends it a message. `SendMessage` of another session arrives, but as that session's words and not the user's, and keys piped into `claude attach` do press buttons, but blindly, whichever dialog is up. So writing and answering take the job's terminal.
- **Live** (`TranscriptFollower`): every 700 ms the lines added to the transcript go into the same `SessionThread`. claude writes whole answers and tool calls, so nothing comes word by word. A call waiting for a permission is in the transcript already. A turn of the terminal has no line that ends it for sure, so it ends once the registry says `idle` and nothing new was written (`SessionThread.rest`), and goes on if more comes; of a job idle when the tab opens it has ended from the start. Going back in the job's terminal draws the thread anew.
- **In place of the message field** `JobCard` says what the job does, in the amber of a request when it waits, with the call it waits for. Open in Terminal attaches to the job. Stop Job and Write Here ends it, at once when it is idle, else after a question; in a narrow tab the buttons stand below each other. Going back and new sessions from a message are off meanwhile.
- **When the job is gone** (`JobWatch`) the hosted claude starts and the field is there, without reopening the tab; with no tab showing it, nothing starts. An entry missing from the registry counts as an ended job only after 3 s, or 15 s when it worked, as claude's daemon may start its process again; a registry that cannot be read counts for nothing. claude ends an idle job by itself after about an hour. When somebody else stopped a thread (the coordinator, Stop in the plan), nothing starts by itself: the bar offers Start Again.
- **Afterwards** a thread's session goes on under its own rules, see [projects.md](projects.md).

### The page

JCEF tells of each frame which parts changed, and the platform's handler (`JBCefNativeOsrHandler`, IU-263) copies those of the last frame only, when Swing paints. With two frames between two paints, such as the list of messages opening and then the caret in its field, all that the first one changed was missing on the screen until something repainted it: a list that did not show, a jump that left the place before. `WholeFrames` stands between the two and has every frame copied whole: 0.2 ms at a usual size and 0.6 ms at 2462×1119 (2560×1440 screen, scale 100%), of a paint of 1.8 and 6.2 ms, against 0.05 and 0.08 ms for the changed parts; a hidden tab is not painted and copies nothing. Only a screenshot of the IDE shows such a fault, as the page itself is right. `SessionPage` also asks for a whole repaint (`invalidate`) once size and theme hold still, and after a jump of the search or of the list of messages, which the page tells with `jumped`. The canvas page (`CanvasBrowser`) has the platform's handler still. A frame costs far more than its copy, as Swing paints the whole page for each, so nothing in the page may move smoothly without end: the dot of a running turn pulses in steps (`.pulse`), where a smooth one made up to 120 frames a second.

`SessionPage` holds `session/index.html` in JCEF. After the page's `ready` it gets the whole thread, taken under the host's lock (`SessionHost.withTurns`), so no change is lost or doubled; later changes are gathered for 30 ms (`PageQueue`). The page reaches nothing by itself: navigation and popups are refused, links go through the plugin, `openUrl` takes http(s) only and `openFile` only an existing file of this machine. A reader above the end stays there while an answer grows; a new prompt brings the end back. `openDiff` takes the edit back in the current file, or shows the edited parts alone when the file has changed there since.

Only the turns near the viewport are drawn; the others are gaps of their height, measured when they were last drawn and estimated before (`window.ts`). Drawing a turn replaces an estimate, which moves the end or the reader's place, so `ThreadView.settle` runs again after its own change, inside one frame. It cannot go round in circles there:

- **What is measured is what is taken:** a turn is a `flow-root`, or the margin of its first element (a turn without a prompt begins with a text) would stand outside the measured box, and the thread would be higher with the turn drawn than with its gap.
- **Measuring only adds turns** (`widened`), at least as many as are drawn, until a scroll, a message or a new size starts anew. So it ends after about log2 of the number of turns, whatever the heights are; React gives up after 50 rounds. An unforeseen height costs a few turns drawn too many until then.

An error that no part of the page catches (`Guard` keeps one in a text or diagram there) takes the thread down, and so does a thread the page refuses. The page then posts `ended`; `SessionView` closes it, as when its process dies, and says so above with Show Again, which makes a new page, and Open in Terminal. The process, the message field and open requests are not part of the page and go on.

`ui.sh say session=<id> text='...'` sends a message to a session shown this way too.

### The search

Ctrl+F, F3 and Shift+F3 (whatever the keymap has for Find, Find Next and Find Previous) anywhere in the view open the page's search and walk through its matches: `ThreadFind` registers them on `SessionView`, so they come before the editor's own. The page holds the whole thread, so the search is all in it (`session-web/src/find`):

- **What is searched** (`segments.ts`): messages with their pastes, answers, notices, edits, and of the tool work the inputs and results. Not the names of tools and inputs, nor the page's own words. A summary that repeats its input counts once, and so does an edit, in its diff in the thread. Case is ignored, any white space is a space, and no match runs from one block, row or cell into the next.
- **The model and the page read alike.** A match is found in the model, as the *n*th in an element named by `data-find` (`data-at` for a block of code or a chart in an answer), and `page.ts` looks up the *n*th in that element. So whatever Markdown.tsx, Step.tsx or a figure draws as text of the thread, `segments.ts` must have in the same order; `find.test.tsx` compares them, and `drive:real` counts matches the page does not show (`lost`).
- **Speed** (`search.ts`): counting and looking for the next match go on in slices of 8 ms, and the text of an item is read from its Markdown once. Marks are the browser's highlights (`CSS.highlights`): they change no element, so nothing is rendered or measured for them, and only what is drawn has them.
- **Going to a match** (`Find.tsx`): its turn is drawn wherever it is, the folds around it are opened (`Folds.lend`), then the page scrolls and measures until the match holds still. One already in sight does not move. The match before it gets its folds closed again, except those the reader touched meanwhile. A match in a diagram shows the diagram's source, one in a chart its table.
- **Claude's hidden work** (`showWork` false) is searched too. Only the step or notice with the match shows, where it stood, under "From Claude's hidden work, shown while you search" (`Revealed.tsx`), until the search goes on or closes.
- **The page stands still** while the search is open: it follows neither an answer nor a new message. The count goes on, at most five times a second. The end is followed again after closing if neither the search nor the reader went anywhere.
- **Closing** (Escape in the page, not in the message field, where it goes on interrupting) puts the folds back and keeps the match where it is, or the line that hides it (`KeepPlace.through`). The focus returns to what had it: the page tells `finding`, and `FindFocus` knows whether that was the message field.

### The list of messages

Alt+Shift+Y (`SessionMessagesAction`, "Go to Your Message..." in the tab's menu, Tools and Keymap) or the button at the left edge of the thread opens a list of the user's own messages over it. The list is all in the page (`session-web/src/outline`), which holds the whole thread, so messages of turns it has not drawn are there too.

- **What is listed** (`entries.ts`): every turn with a prompt, so messages claude read while it worked and commands as well. A turn without one (a message of another session or subagent, a background task, a hook, a continuation) was not begun by the user. Messages claude took up together are one turn and one row, as nothing tells where one ends; the field finds words of each. Messages My Air sends for the user, such as a review's button or the task a project's thread starts with, reach claude as the user's and are listed.
- **Compactions** are the notices of level `compact`: one of its own for an automatic compaction, and the output of a `/compact` that compacted something (`SessionThread.output`). They part the list with a thin line.
- **A row** has the time, the first line (of what was typed before what was pasted) and marks for images and pastes; days are named when there are several. The field looks through whole messages and shows the line that matches.
- **The place being read** is the last message at or above a line a little below the top of the page, at the very end the last one, and after a choice the chosen one, which near the end cannot come up to the top. The list opens there, and scrolling the thread carries the mark along.
- **Going to a message** draws its turn wherever it is, scrolls it to the top and measures until it holds still (`bring`, shared with the search), then outlines it for a moment with an animation that changes no element.
- **While it is open** the page follows nothing, as with the search (`FindView.pause`, which counts, since one opens before the other has closed), and the list is not rendered for an answer being written (`unlessSame`). Search and list take each other's place: the page tells of the one that opens before the one that closes, so `PageFocus`, which both share, keeps whom the keyboard goes back to and moves it only when the last one closes.
- **Closing:** with Escape, the shortcut, the button or a choice the keyboard returns to what had it, the message field included (`outlining { open, back }`, `ThreadOutline`). A press outside or the keyboard leaving the page closes it too, and then the keyboard stays where the user took it. The page waits 250 ms before it believes that the keyboard is gone: JCEF takes it away and gives it back whenever the plugin gives it to the page. An open menu has the keyboard for a while only (`permanentFocusOwner`), so a list opened from the tab's menu gives it back to the field too.
- **The button** stands in the margin of 1.5 rem the column always has, so it covers no text at any width.

### Files changed in a turn

Under a turn that has ended stands one line with the files it changed (`ChangedFiles.tsx`), also with claude's work hidden. `Turn.changes` is worked out from the turn's tool results alone, so it is the same live and from the transcript. Measured with claude 2.1.358:

- **What counts:** `Edit`, `Write` and `NotebookEdit` results (`structuredPatch`, `content`, `original_file` with `updated_file`), and `bashEditDiff` of a `Bash` result. A failed or refused call has no such details. Paths that differ in case or slashes are one file on Windows.
- **Lines** are those of the whole turn: `netChange` lays the patches on each other without the file, so a line changed twice counts once and one put back not at all; a file that ends as it began is not listed. Patches that do not fit on each other mean that something else changed the file in between: then no count is shown.
- **Commands:** `bashEditDiff` names what changed in the work tree while a command ran, new and deleted files too, with the lines of the first five. claude writes it only in a git repository, not for ignored files, not for `PowerShell` nor a failed command, and **not in the view's own sessions**, unless `bashEditDiffEnabled` is true in its settings (`--settings` works); terminal sessions have it by default. `shared` means that it cannot tell the change from another command's: not listed. Lines are taken only with `screened: false`, else the name alone.
- **Subagents:** neither the stream nor their transcripts have the details of their edits, so they are not listed.
- **What may be missing:** when a command, a subagent, an MCP tool or any tool not in `KNOWN_TOOLS` ran, `partial` makes the tooltip and the open list say that files may be missing. A turn where only such a tool changed something shows no line at all.

**The diff** (`openTurnDiff`, `turnVersions`) shows the contents around the turn, never the file as it is now nor git's:

- They come from the transcript: `originalFile` of the edit (null there, though not in the stream, for a file over 10 000 characters), the `content` of a write, else a neighbouring edit's content with the patch applied or taken back.
- For a large file claude's own backup is taken, `<profile>/file-history/<session>/<name>`, which `file-history-snapshot` and `file-history-delta` lines name: only one of the turn's own message, or one taken right before the edit, and only while nothing known changed the file since. claude deletes old backups.
- In the patches of the edit tools the tabs a line begins with are two spaces each. So an edit is redone with its `oldString` and `newString` and the patch only checks it; a patch that may have lost tabs is not taken back.
- What cannot be known exactly is not guessed: the diff then has the changed parts alone, without line numbers, and its titles say so. A file claude only named shows a sentence instead. When something else changed the file between two edits of the turn, the right title says that its changes are in there.

`TranscriptMessages` also compares, for real transcripts, the counted lines with a diff of the contents, which come from other fields.

### Remarks on changed lines

In the diff of a turn (not in that of a single edit) the user writes remarks on lines of either side: the mark in the gutter, the platform's "Add Review Comment" (Ctrl+Shift+X, also in the editor's menu) on the line of the caret or the selected ones. The package is `remarks/`; its viewer part is the platform's code review support (`showCodeReview`), which also serves the unified view and the one for a new or deleted file.

- **Kept** per session in `~/.my-air/remarks/<session>.json` (`RemarkStore`), under a file lock as two IDEs may write it. What stands in an open field when its diff closes is kept as a remark. They follow `/clear` to the next id, as the draft does.
- **Shown again** in every diff of that file and turn. The diff may show less of the file than before, as claude deletes its backups: a remark is found by the lines it quotes, the nearest first, and says so when they are not there.
- **Which side:** in the unified view a selection may cover both; the side of its last line counts. On the old side "removed" is said only when the turn took any of the lines away.
- **Not forgotten:** `RemarksBar` above the message field counts those in no message yet, with Put into Message and Show Diff; the toolbar of the diff has the same count and action. Both are of the whole session, not of one file or turn. In the terminal nothing tells of them.
- **The message** (`remarksMessage`) names file and lines (`src/a.kt:12-14`), quotes them (the ends of more than 40) and says the remark. The numbers are of the file as the turn left it, those of the old side as it was before. The file is compared with that content when the message is written; when it differs, claude is told to go by the quote. A diff of the changed parts alone gives no numbers, as they are not known.
- **Into the field, not sent** (`PutRemarks`): the session's tab is shown, or opened as from the lists, and the text goes below the draft (`append`), whatever is selected there; a permission or question stays open. The terminal gets one pasted line naming a file in `~/.my-air/messages`, without Enter, and only while claude shows its prompt (`terminalMode`); it cannot be edited there. When no field shows within 30 s, or at once when the tab follows a background job, a notification says so and the remarks are kept. Only what went into the field is forgotten.

`editor.putIntoSession` (Add to Claude Session) is not used: it chooses a session by the file, while here the session is known, and does not tell whether the text arrived.

### The look

One `SessionAppearance` (`sessioninput/Appearance.kt`) for all session views: font family, size and text colour, the code font and the colour of code within the text, the user's messages (block, bubble or plain, background, bold, Markdown), the width, whether claude's work shows, and whether selected text is copied. Colours are set per theme. The defaults follow the IDE: its label font one pixel larger, the theme's colours, 58 font sizes of width.

- **Where it is set:** Settings › Tools › My Air › Session View, where a choice shows in the open tabs at once and stays with Apply, or the header button (Terminal Font while the tab is in the terminal; also in the tab menu and Tools), which keeps every choice at once. The size also with Ctrl+wheel, when the IDE changes font sizes with it, and with the shortcuts of the editor's font size actions, the global ones included; they change it for all session views and keep it.
- **Stored** in `myAir.xml` as one JSON text (`sessionAppearance`) of what differs from the defaults. One that cannot be read is an IDE error at the start, the views take the defaults, and the editor of the look says why above its button Reset to Defaults; only a choice of the user's there replaces it, a size shortcut does not.
- **How it gets out:** `MyAirSettings` publishes `SessionAppearanceListener.TOPIC`; each `SessionView` gives its Swing parts their fonts anew (`refreshFonts`, for what was made with `inFont`) and sends the page a `theme`. The column's width is one number for both: `SessionAppearance.columnWidth`, cut to the tab on each side.
- **The place being read:** `KeepPlace.tsx` notes the first line in sight before the change and scrolls it back after it, since the browser's own anchoring gives up when margins change. It keeps to the same letter through several changes, or each step would go up a little. Heights measured before are forgotten, as they no longer hold. When the page itself gets another width, as by the divider of a folder's tab, it is too late to note the line, so `ThreadView` has it noted each time it settles (`note`) and put back (`restore`).
- **Claude's work** can be hidden ("Show Claude's work" in the look, or Show Claude's Work in the tab menu and Tools; `showWork`): the line of the tool calls, failed ones included, and that of a task that ended. Messages, texts, diffs, errors, interruptions, other notices and the time of the answer stay, and a turn at work says "Working for 12 s · Running a command". What claude asks above the message field is no part of it.
  - A turn that only worked with tools (`showsTurn`) keeps its index in `ThreadView`'s list but has no element, a height of 0 and no number in the feed, so ranges and pins need no other counting; what is always drawn at the end is the last turn that shows.
  - Switching keeps the line being read. When that is on the work itself, the nearest block after it that stays takes over (`KeepPlace.around`).
- **Scrollbars** are the browser's own, styled with `::-webkit-scrollbar` (JCEF draws them as Chrome does; `scrollbar-color` or `scrollbar-width` would turn that off). Their strip of 12 px is always there and only the thumb's colour fades, so nothing moves. `scrollbars.ts` shows the thread's while the user scrolls or is over the strip, and not when the page scrolls by itself.
- **Images of a message** open in the IDE's image viewer, from their count above the message and from claude's marks (`[Image #3]`) in it. The page knows only how many there are and the number of each; `openImage { turn, item: null, index }` asks for one.
  - **Which mark is whose:** claude numbers images over the whole session and writes the numbers beside the message (`imagePasteIds`), in the order of its image blocks; the marks in the text may stand in another. Without that list, with one of another length, and in a message that did not come from claude's own field (`promptSource` `sdk`, so the view's too) no mark is a link: it was typed by hand. Nor is one in pasted text.
  - **Where the pixels come from** (`PromptImages.kt`): the base64 block of the message's line in the session's transcript, found by the message's uuid, also in an attachment (`source_uuid`). Images sent through the host stay in it until it goes, as claude writes the line later and joins messages taken up together into one. Of such a joined line nobody knows whose image is which: the count then differs, and it counts as gone.
  - **What opens:** PNG, JPEG, GIF and WebP by their first bytes, up to 10 MB and 10 000 pixels a side; else a notification says why not.
  - **As a file in memory** (`SessionImageFile`), read only, named `Image #3, 24 Dec 19.57.png`: nothing is written to the disk, so nothing has to be deleted, and the tab is gone after a restart of the IDE. It is left out of the IDE's recent files and of Back and Forward: these hold the file, so also its pixels, after its tab is closed. Reopen Closed Tab still has the last ones, no more than the limit of tabs.
  - The `[Image: source: path]` lines claude writes after such a message are `isMeta` and never shown.
- **Images in the result of a tool** open the same way: from their count at the end of the step's line, which leaves the step folded, and from a link in the place of each among the result's text.
  - **What the page knows:** the result's text has `[image]` (`RESULT_IMAGE`) for each, and `ToolItem.images` says where, so the same word written by a tool is no link. The links leave the text as it is, for copying and for whatever searches it. An image behind the cut of a long result has null for its place and a link behind the note of the cut.
  - **Which forms occur** (about 2200 results in transcripts of claude 2.1): always base64 blocks, PNG and JPEG, of Read and of MCP servers, one or several, before, between and after texts, live as in the transcript. claude also saves those of an MCP server under `tool-results` and says so in a text of the result (`[Image: source: path]`), which stays text: the pixels are in the transcript anyway, and a result that only names a file holds no image.
  - **Where the pixels come from:** the block of the `tool_result` with the call's id (`ToolImage`), read from the transcript at the click, also while claude works; nothing is kept in memory for it. One that is not there, or no longer, is said in a notification, as is one of a type or size that does not open.
  - **Named** `Image 3, take_screenshot, 24 Dec 19.57.png`: its number among the images of the turn's tools, the file it was read from or the tool, and the time the turn began.
  - **No previews:** each would need a pass over the whole transcript, a message of its own to the page, `img-src data:` in its CSP, and would change the height of a step once it came.
  - A session begun from another one has no transcript before its first message; until then its images, those of messages too, are read from the other one's (`ViewTab.transcripts`).
- **The message's time** and its image count hang above the block, in the room its turn has before the prompt (above the first turn, the thread's own padding), so they take no height and keep the muted colour of the page's ground. That room and the line are in `rem`: a smaller room or a larger line would let them touch. A long message is cut at 16 rem, and Show all is there only where that hides something.
- **Copying by selecting** (`copySelection.ts`; the setting "Copy to clipboard on selection", named as the terminal's): a gesture of the user's, mouse or keys, that changed the selection copies it once it is over; a change without a gesture (an answer being written, another look) does not. The text is the browser's own (`Selection.toString()`), as with Ctrl+C; `user-select: none` keeps the page's own words (buttons, times, heads of figures) out of both. The turns between the two ends of a selection stay in the page, but Ctrl+A also covers turns that are left out of it: that is refused with a word in the corner, and Ctrl+C there still copies only what is loaded. The message field is left out, since text is selected there to be pasted over. In the sandbox run `ui.sh action id=dev.myair.CopyToStandIn` first: it sends every copy to the log instead of the clipboard.
- **Room between turns:** every turn leaves 1 rem after itself, that between paragraphs, so a turn nobody prompted goes on closely; a turn with a prompt has 2.25 rem more before it. Both are inside the turn they belong to, so a turn's height never depends on its neighbours (`ROOM_BEFORE_PROMPT` in `window.ts` follows).
- **The time of an answer** (`Given.tsx`) is that of the turn's end: at the right of its last line of text, on the work line of a turn without text, or beside "Interrupted", and on the line of the changed files where there is one. It is a float at the end of that line, so the browser itself puts it there where there is room and else below, where it hangs in the room after the turn: it covers nothing, takes no height and needs no measuring.
- **Contrast** below 4.5:1, of the text on the page and on the messages' background, is warned of and allowed.
- **Traps:** the platform's small colour picker is drawn inside the IDE's frame, under the popup, hence the colour dialog, which needs a listener or it copies the colour to the clipboard; and Swing replaces a font that is a `UIResource` when the theme changes, so `inFont` never sets one.
- **Code** has JetBrains Mono built into the page (`session-web/src/fonts`, its licence beside the page), as Windows lacks it; the page's CSP lets fonts come from `data:` for it. A code font set replaces it, in the requests above the message field too, which otherwise have the editor's. The colour set for code is that of inline code only.
- **Links** to a file have an icon of its type (`FileIcon.tsx`, drawn for the page) and no underline until pointed at; web links keep theirs. The icon stands in the link's left padding, which no line break parts from the name.
- **Lines in Swing** are as high as the page's, 1.6 font sizes (`EvenLines`). Swing goes by the height a font claims, which for Google Sans is 2.7 sizes, so the message field and the cards replace the font's metrics and put its letters in the middle.
- **Fonts offered** are those the browser finds too: the ones only the IDE's runtime brings (Inter, JetBrains Mono) are left out unless installed in Windows. The list for code has the monospaced ones among them. Diagrams keep theirs too and scale with it.
- A size or width in pixels does not follow the IDE's zoom; the defaults do.

## Checking against the real claude

`RealClaudeTest` drives `SessionHost` through streaming, a permission, a question, an interrupt, closing during a command and a resume, and prints what it sees. It spends tokens (haiku) and leaves a session behind, so it runs on request only:

```bash
MY_AIR_REAL_CLAUDE=C:/tmp/scratch ./gradlew test --tests '*RealClaudeTest' -i
```

`RealThreadTest` (package `projects`) does the same for a thread of a Claude project: it follows a real background job up to its permission, stops it, goes on with the session as the view does (mode, prompt, report hook) and wakes it again. Its directory must be one claude trusts, such as one under this repository's `build/`:

```bash
MY_AIR_REAL_THREAD=<repository>/build/real-thread ./gradlew test --tests '*RealThreadTest' -i
```

The recordings in `src/test/resources/sessionview` are real streams with the transcripts claude wrote meanwhile, without personal paths, signatures and tool lists; `rewound` is a transcript of the terminal alone.
