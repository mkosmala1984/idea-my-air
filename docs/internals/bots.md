# Bots

Autonomous bot folders inspired by Orca Bots, stored locally under `~/.my-air/bots/<folderId>/` without bumping `structure.json`.

## Storage layout

```text
~/.my-air/bots/<folderId>/
├── bot.json               # BotConfig (format 1): enabled, profile, model, effort, dir, addDirs, worktree, base, allowedTools, disabledMcpServers, manager, triggers[], next
├── SOUL.md                # Plain Markdown role, rules, and operating boundaries
├── MEMORY.md              # Durable cross-run memory; prior non-empty versions snapshotted under memory-history/ (newest 20 kept)
├── memory-history/
│   └── memory-<utc>.md
└── runs/
    └── <triggerId>/
        └── <slot>.json    # Atomic claim-locked BotRunRecord (pruned after 90 days)
```

## Execution & prompts

- **Manager session**: shown beside `BotPanel` in `BotEditor` (`myair-bot://<folderId>`), in the terminal or the session view ([session-view.md](session-view.md#the-tab)). `SessionTerminals` injects `botManagerPrompt` (`SOUL.md` + `MEMORY.md` + `BotMcpToolset` summary + trigger list) via `--append-system-prompt-file`.
- **Triggered & worker sessions**: `BotService` ticks every 30 s once `ClaudeSessionsService.loaded` is true and at least one project is open.
  - Supports **Weekly** (selected weekdays at `HH:mm`, 12 h catch-up), **Interval** (selected weekdays every `N` minutes within `[from, until]`, catch-up capped at `min(interval, 2 h)`), and **Manual** triggers.
  - Atomic `BotRunRecords.claim` ensures at most one open IDE executes any slot; an overlapping `WORKING` / `NEEDS_INPUT` previous run of the same trigger records `SKIPPED`.
  - **Cheap Gatekeeper (Heartbeat)**: a trigger may carry an optional `BotGatekeeper` evaluated off the EDT *before* creating a worktree or starting a Claude session:
    - `shell` (0 tokens): runs a shell command in the bot's working directory and wakes the bot on `non_zero_exit`, `non_empty_output`, or `zero_exit`.
    - `haiku`: runs headless `claude -p --model haiku --no-session-persistence --output-format json --json-schema` over a custom probe command's output (or an automatic `git status`/`git log` snapshot) and `MEMORY.md`, waking the bot only when `shouldRun` is `true`.
    - When skipped, the run is recorded as `GATE_SKIPPED` (no worktree, no session, no unread noise). When woken, the gatekeeper's reason and truncated probe output are prepended to the trigger prompt. Manual runs bypass the gatekeeper unless `checkGatekeeper = true` (**Test Gate** button or `my_air_bot_run_now(check_gatekeeper = true)`).
  - `executeRun` settles its own start, however long the worktree and the gatekeeper take; the 30 s check judges a run of this IDE only once it is `STARTED`.
  - When `worktree` is enabled (per trigger or bot default), `BotService` creates an isolated git worktree off the EDT (`Git.repo` + `createWorktree`, defaulting to `repo.default` when `base` is null) on a new branch of the run's own off the base (`ownBranch`: `worktree-<base>-<date>-<id4>`; a worker's too unless `branch` names one), so no commit of a run moves the base and no run works in a worktree that already holds it, before starting `SessionTerminals.startDetached` on the EDT.
  - Every non-manager session filed in a bot folder (scheduled run, `my_air_bot_run_now`, `my_air_bot_spawn_worker`, or manual session) receives `botRunPrompt` (`SOUL.md` + `MEMORY.md` + memory-update instructions) via `--append-system-prompt-file`.
  - A run opens as "Open sessions in" says. In the session view nothing starts before the user trusts the run's folder; the session waits in the lists for the answer, and the time a run has to start counts from it (`BotService.waited`), as for scheduled runs.
  - Unread and pending run sessions stay held via `BotService.held(unread)` (passed to `SessionTerminals.retireIdle`), surfacing naturally in the Sessions Dashboard, Windows Taskbar widget, and mobile PWA (`remote-web/`) whenever they need input or have an unread reply.

## Placement & MCP tools

- Folder kind rules (`folders/KindPlacement.kt`): a bot folder holds no plan, review, canvas, or bot folder and lies in none.
- `BotMcpToolset` (`my-air-mcp.xml`): `my_air_bot_get`, `my_air_bot_soul_update`, `my_air_bot_memory_update`, `my_air_bot_triggers_apply`, `my_air_bot_run_now`, `my_air_bot_spawn_worker`.
- Existing `ScheduledTasks` (`~/.my-air/scheduled-tasks.json`) remain untouched alongside Bots.
