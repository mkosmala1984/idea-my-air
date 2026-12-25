# Other session viewers: what is worth taking

Made on 2026-12-25 from the READMEs of the projects below. Their code was not read and the apps were not run, so a feature listed here is what the project says of itself. "My Air" is the `session-view` branch, checked with a search of the code.

## Projects read

| Project | Stars | What it is |
|---|---|---|
| [stablyai/orca](https://github.com/stablyai/orca) | 212 k | Desktop and mobile app for many agents; chat or terminal |
| [winfunc/opcode](https://github.com/winfunc/opcode) | 22 k | Desktop GUI with timeline and checkpoints |
| [siteboon/claudecodeui](https://github.com/siteboon/claudecodeui) | 15 k | Web and mobile UI |
| [zhukunpenglinyutong/jetbrains-cc-gui](https://github.com/zhukunpenglinyutong/jetbrains-cc-gui) | 8 k | IntelliJ plugin with a chat view |
| [matt1398/claude-devtools](https://github.com/matt1398/claude-devtools) | 4 k | Transcript inspector: context, subagents, compaction |
| [jhlee0409/omnilogue](https://github.com/jhlee0409/omnilogue) | 2.4 k | History of many assistants |
| [daaain/claude-code-log](https://github.com/daaain/claude-code-log) | 1.3 k | Transcripts to HTML and Markdown |
| [johannesjo/parallel-code](https://github.com/johannesjo/parallel-code) | 1.1 k | Agents in worktrees with review built in |
| [jazzyalex/agent-sessions](https://github.com/jazzyalex/agent-sessions) | 1 k | macOS history with a quota meter |
| [savannahfeder/agentbox](https://github.com/savannahfeder/agentbox) | 500 | An inbox of agents |
| [Swttch/swttch](https://github.com/Swttch/swttch) | 400 | JetBrains plugin like the VS Code one |
| [S40911120/recensa](https://github.com/S40911120/recensa) | 73 | Web reader of transcripts |
| [HizTam/codex-history-viewer](https://github.com/HizTam/codex-history-viewer) | 53 | VS Code history extension |
| [karanb192/hindcast](https://github.com/karanb192/hindcast) | 12 | macOS reader with a scrubbable timeline |

## Worth taking, best first

1. **Comments on changed lines, sent back to Claude** (Orca, Parallel Code). Mark lines in the diff of a turn, write remarks, send them as one message with file and lines. Builds on "files changed in a turn" (T1119).
2. **What a subagent did** (claude-devtools, Recensa, Hindcast). A step that ran a subagent unfolds to that subagent's own steps, and a permission it asks for links there. The view leaves subagent lines out today; their transcripts are separate files.
3. **Send the selection from the editor** (Swttch). A shortcut puts `@file#L10-L25` into the message field of the open session. The field has `@` completion of files already; an action from the editor was not found.
4. **What fills the context** (claude-devtools). Tokens by CLAUDE.md, skills, files, tool output and messages, and how the context grew and was compacted. The split per category is an estimate in their tool. My Air shows the total only.
5. **Compactions as places to go to** (Recensa, claude-devtools). A list of them, with a jump. Fits the list of own messages planned as `spis`.
6. **Timeline at the edge** (Hindcast, claude-code-log). One mark per message, change and error beside the scrollbar; a click goes there.
7. **Export of a conversation** to Markdown or HTML (claude-devtools, claude-code-log, Hindcast). Must leave out or warn of private content.
8. **Bookmarks and notes on a message** (codex-history-viewer, Recensa).
9. **Keeping old transcripts** (claude-devtools, Hindcast). According to Hindcast claude deletes transcripts by file age, 30 days by default (`cleanupPeriodDays`). A warning or a longer period would do; an archive is a second copy of private data.
10. **Which session uses up the limit** (agent-sessions). Beside the account limits shown at Send.

## My Air has it already

Rewind and a new session from a message, chat or terminal for one conversation, diagrams, full-text search over sessions, pins, worktrees, scheduled runs, bots with `SOUL.md`, account limits, a list of sessions that need the user.

## Not proposed

Own servers, tunnels and mobile apps (claude has Remote Control; the user's view works beside it), cost in dollars (a subscription is used), other agents than Claude, voice input, pets and themes.
