# dev.myair.bots

## Overview

Bot folders: the application service (`BotService`) that reads and writes `~/.my-air/bots/<folderId>/` (`bot.json`, `SOUL.md`, `MEMORY.md` with snapshots under `memory-history/`, and per-trigger `runs/`), evaluates weekly and interval triggers on a 30 s tick, claims slots atomically across open IDEs, optionally creates an isolated git worktree off the EDT, and launches detached Claude Code sessions with `SOUL.md` and `MEMORY.md` injected via `--append-system-prompt-file`. The data model and file store (`BotConfig`, `BotTrigger`, `TriggerKind`, `BotFiles`) live in `store/Bots.kt`; the tab and New Bot dialog live in `botview/`; the MCP tools live in `mcp/BotMcpToolset.kt`. Behaviour across packages: `docs/internals/bots.md`.

## Interface

- `BotSlots.kt` (pure): `WEEKLY_CATCH_UP`, `catchUpFor(trigger)`, `latestSlot(trigger, now)`, `nextSlot(trigger, now)`, `intervalTimes(from, until, everyMinutes)`, `dueSlot(bot, trigger, now, claimed)`, `triggerScheduleText(trigger)`, `daysText(days)`.
- `BotGatekeeperRunner.kt`: `GATEKEEPER_SCHEMA`, `GateDecision` (`Run`, `Skip`, `Error`), `ShellProbeResult`, pure `evaluateShellGate`, `gatekeeperHaikuArgs`, `gatekeeperHaikuPrompt`, `parseGatekeeperReply`, `promptWithGateContext`, `truncateProbeOutput`, `gatekeeperSummary`, plus off-EDT `runShellProbe`, `collectGitSnapshot`, `evaluateGatekeeper`.
- `BotRunRecords.kt` (pure): `BotRunState` (`STARTING`, `STARTED`, `RAN`, `FAILED`, `SKIPPED`, `GATE_SKIPPED`), `BotRunRecord`, `BotRunRecords` (`claim`, `exists`, `update`, `ofTrigger`, `ofBot`, `all`, `prune`, `broken`), `botVerdict`, `botRunBlocksNext`.
- `BotChanges.kt` (pure): `botsInStructure(all, structure)`, `managedBotFolder(bots, sessionId)`, `applyMemoryUpdate(current, mode, content)`, `object BotChanges` (`addTrigger`, `editedTrigger`, `updateTrigger`, `deleteTrigger`, `apply(bot, changesJson, now)` with ops `add_trigger`, `update_trigger`, `delete_trigger`, `set_enabled`, `set_settings`).
- `BotPrompts.kt` (pure): `BOT_MANAGER_FIRST_MESSAGE`, `resolveBotFolder(structure, botIds, folder)`, `botManagerPrompt(...)`, `botRunPrompt(...)`.
- `BotTemplates.kt` (pure): `BotTemplate`, `BOT_TEMPLATES` (`repo-gardener`, `daily-digest`, `dep-audit`, `test-watcher`, `custom`), `botFromTemplate(...)`.
- `BotService.kt`:
  - `@Service(APP) class BotService`, with `bots`, `onDiskIds`, `bot(folderId)`, `file(folderId)`, `soulFile(folderId)`, `memoryFile(folderId)`, `readSoul`, `writeSoul`, `readMemory`, `writeMemory`, `runsOf`, `subscribe`, `update`, `create`, `moveManagers`, `held(unread)`, `registerRunSession`, `sessionPrompt`, `refresh`, `launchRunNow`, `runNow`.
  - `data class StartedBotRun`, `class BotServiceStartup` (`postStartupActivity` in `plugin.xml`).

## Invariants

- `BotService` state (`bots`, listeners) is touched on the EDT only; reads and git worktree operations run off the EDT.
- `bots` holds only folders present in `structure.json`; an unreadable `bot.json` is kept as a failed `Result`. `onDiskIds` holds every `bot.json` on disk for `refuseKindPlacement`.
- A bot folder holds no plan, review, canvas or bot folder, and lies in none (`folders/KindPlacement.kt`).
- `BotChanges.apply` is all-or-none; any unknown op or field throws naming the 1-based change. Changing a trigger's schedule or re-enabling it sets `since = now` so prior slots do not fire.
- `BotPromptsTest` checks that `botManagerPrompt` names every `@McpTool` of `BotMcpToolset`.

## Verification

- `./gradlew test --tests 'dev.myair.bots.*' --tests 'dev.myair.store.BotsTest'`
