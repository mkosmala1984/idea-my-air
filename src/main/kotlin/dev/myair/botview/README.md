# dev.myair.botview

## Overview

The bot tab (`myair-bot://<folderId>`), showing `BotPanel` (Overview & Runs, Soul & Memory editors, Triggers & Settings) beside the terminal of its manager session (`ManagerTabEditor`), plus the `New Bot...` dialog with built-in templates and `SOUL.md` import.

## Interface

- `BotFiles.kt`: `BotVirtualFile`, `BotFileSystem` (`PROTOCOL = "myair-bot"`), `botManagerStart` (pure), `@Service(APP) class BotTabs` (`tabs`, `startManager`, `profileToCheck`, `botOf`, `managerPrompt`).
- `BotOpener.kt`: `object BotOpener` (`open(project, folderId)`).
- `BotTabsProviders.kt`: `BotTabTitleProvider`, `BotFileIconProvider`.
- `BotEditor.kt`: `BotEditorProvider` (`typeId = "myair-bot"`), `BotEditor : ManagerTabEditor`.
- `BotPanel.kt`: `BotPanel` (header with Active/Paused toggle and Run Now, tabbed Overview & Runs, Soul & Memory with Save/Open File, Triggers & Settings).
- `BotTriggerDialog.kt`: `BotTriggerDialog` (add/edit Weekly, Interval, or Manual triggers).
- `NewBot.kt`: `botParent` (pure), `botFolderName` (pure), `startBot`, `NewBotDialog` (template selector + `Import SOUL.md...`), `NewBotAction` (tree popup), `NewBotToolsAction` (`ToolsMenu`).

## Invariants

- `BotPanel` loads `SOUL.md`, `MEMORY.md`, and run records off the EDT and guards unsaved local edits against background refreshes.
- `BotEditor` integrates into `ShownSessions` (`sessionFileOf` / `tabFileOf`) and `ClaudeSessionOpener` so cross-IDE tab focus and retargeting work identically to Plan, Review, and Canvas tabs.
