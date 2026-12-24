# Session view: the stream-json process and its thread

`sessionview/` hosts a `claude -p` that speaks stream-json and turns what it says into the thread the session view draws. The design and the contract with the page are in `docs/superpowers/specs/2026-12-24-session-view-design.md`; no tab uses the package yet. Everything below was observed with claude 2.1.358 on Windows. The format is that of claude's Agent SDK, undocumented, and may change with a release.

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
{"type":"control_request","request_id":"<ours>","request":{"subtype":"initialize" | "interrupt" | "set_model" | "set_permission_mode", ...}}
{"type":"control_response","response":{"subtype":"success","request_id":"<claude's>","response":{"behavior":"allow","updatedInput":{...},"updatedPermissions":[...]}}}
{"type":"control_response","response":{"subtype":"success","request_id":"<claude's>","response":{"behavior":"deny","message":"..."}}}
{"type":"control_response","response":{"subtype":"error","request_id":"<claude's>","error":"..."}}
```

- The message's `uuid` becomes that of its transcript line, which is what joins the live thread with the transcript.
- Images are base64 blocks (`source.type` `base64`), with or without text. A slash command goes as plain text.
- `AskUserQuestion` is answered by allowing it with its input plus `answers`, keyed by the question's text.
- `updatedPermissions` are entries of the request's `permission_suggestions`, as claude worded them.

## Lines on stdout

- `control_request` / `can_use_tool` asks for a permission (`agent_id` when a subagent asks); `control_cancel_request` withdraws it, as an interrupt does. Any other subtype, and a request that cannot be read, gets an error response and a notice in the thread: nothing is ever allowed without the user. `control_response` answers our requests and also echoes our answers under claude's ids.
- `system/init` comes at the start of every turn, with the session id, the model, the mode and `terminal_slash_commands` (`doctor`, `color`, `focus`, `reload-plugins`).
- `command_lifecycle` says of a sent message that it is `queued`, `started`, then `completed` or `cancelled`. `started` is what begins a turn.
- `stream_event` holds the API's partial events. The whole block follows as an `assistant` line, one per block, before its `content_block_stop`; its uuid is that of the transcript line.
- `result` ends a turn. Interrupted: subtype `error_during_execution`, `terminal_reason` `aborted_streaming` or `aborted_tools`, after a user line `[Request interrupted by user...]`. An API error is a `result` with subtype `success` and `is_error`, after a `<synthetic>` assistant line with `is_api_error_message`.
- `parent_tool_use_id` marks what a subagent says and does; the thread leaves it out, as the main transcript has it in another file.
- A kind this build does not know is reported once through `OnProblem` and shows nothing.

## What happens to a message sent while claude works

- **A tool runs:** claude reads it after the tool's result and goes on in the same API turn. One `result` names both messages in `user_message_uuids`. The transcript has no user line for it but an attachment `queued_command` with `source_uuid`. The contract's turn has one prompt, so the thread ends the turn there and starts another with the message.
- **Claude writes its answer:** the message waits and starts a turn of its own after the `result`. Several waiting ones are taken up together: one user line, the texts joined by a line break, with the last uuid and the others in `mergedSendUuids`. The thread shows one turn under the first uuid.
- **An interrupt** leaves the queue as it is (`still_queued` in its reply): the next message starts at once.

`SessionHost.queued` lists the messages that wait; they are no turns yet.

## `/clear`

The process goes on under a new session id: `conversation_reset`, then `init` with the new id; the registry file keeps the pid and gets the new `sessionId`, as in the terminal, and a new transcript starts with the command. The thread is reset to that turn and `SessionHost.Listener.info` tells the id.

## One thread from two sources

`SessionThread.load` reads the transcript of a session no process runs, `event` takes the stream. Both give the same ids (see its KDoc), so overlap changes nothing; `SessionThreadTest` checks for every recording that live, transcript, and one after the other give the same turns. The times of a turn's start differ by milliseconds.

- The transcript has no line for the end of a turn. One that ends in an answer is done, one with the interrupt line interrupted, one with an API error failed, and any other was cut off with its process and counts as interrupted.
- A turn without a prompt was started by a finished background task, a message of another session or a continuation after a usage limit.
- A tool is `denied` when it did not run (`toolDenialKind`, live `non_execution_kind`); one stopped while it ran carries the same kind and is told apart by `toolCallEnded` / `call_ended` `stopped_during_run`.
- Not handled: a conversation rewound in the terminal keeps its abandoned branch in the file, and the thread shows both. A notice of the host itself (a refused control request, an unexpected end) is not in the transcript and is gone after reopening.

## Checking against the real claude

`RealClaudeTest` drives `SessionHost` through streaming, a permission, a question, an interrupt, closing during a command and a resume, and prints what it sees. It spends tokens (haiku) and leaves a session behind, so it runs on request only:

```bash
MY_AIR_REAL_CLAUDE=C:/tmp/scratch ./gradlew test --tests '*RealClaudeTest' -i
```

The recordings in `src/test/resources/sessionview` are real streams with the transcripts claude wrote meanwhile, without personal paths, signatures and tool lists.
