# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

IntelliJ plugin "My Air" (Kotlin), a small take on JetBrains Air: lists Claude Code sessions, resumes them in editor tabs, tracks their live status, and switches to wherever a session already runs, across windows and across IDE instances. Windows only in practice (Win32 calls through JNA).

## Commands

```bash
./gradlew test buildPlugin                                   # all tests + build/distributions/my-air-0.1.0.zip
./gradlew test --tests dev.myair.store.TabStoreTest          # one class
./gradlew test --tests 'dev.myair.store.TabStoreTest.a withdrawn*' # one test (names are backtick sentences)
```

Run the sandbox IDE without the `CLAUDE*` variables of the Claude Code session that launches it. Inherited `CLAUDE_CODE_CHILD_SESSION` makes every `claude` started in a sandbox tab turn transcript saving off, and `--no-daemon` keeps a running Gradle daemon from passing them on:

```bash
env $(env | grep -o '^CLAUDE[A-Z_]*' | sed 's/^/-u /') ./gradlew --no-daemon runIde
```

Sandbox log: `.intellijPlatform/sandbox/my-air/IU-2026.3/log_runIde/idea.log` (appended across runs). Restart the sandbox after `buildPlugin`; it does not pick up a new build by itself.

The sandbox reads and writes your real `~/.my-air` and lists the sessions of `~/.claude`. `-PsandboxHome=<dir>` gives it a home of its own, to be filled with the `structure.json`, `plans/` and so on that a check needs (`<dir>/.claude/sessions` and `/projects` must exist); an entry in `<dir>/.claude/sessions/<n>.json` with the pid and `procStart` of any running process shows a session in any status. The `claude` started in its tabs still uses the real home.

The first start on a project asks to trust it. Untick "Add IDE and ... to the Microsoft Defender exclusions list" there before Trust Project: it is ticked by default and changes the antivirus settings of the machine.

Drive the sandbox's UI with `tools/sandbox-ui/ui.sh` (its head lists the commands): it clicks, fills fields, sends prompts to sessions and takes screenshots from inside the sandbox's process, so neither the mouse nor the focus moves, and it loads itself only into the `runIde` IDE of its own worktree, so sandboxes of several worktrees do not get in each other's way.

```bash
bash tools/sandbox-ui/ui.sh tree w=0; bash tools/sandbox-ui/ui.sh click w=0 text='Open Plan'; bash tools/sandbox-ui/ui.sh shot w=0 file=C:/tmp/ide.png
```

`ui.sh action id=<action id>` runs an action, `folder kind=Plan id=<folder id>` opens a folder's tab (the tree's menus close at once while the window is not active), `edit file=<path> lines=10-12` opens a file in a code editor with lines selected, `js code=<expression>` asks the page of the shown session view (`nth=1`: of the second one), `wheel` turns the mouse wheel, `hover` brings the mouse over a place, `tip` reads a tooltip, `drop` gives a file to a text field (`as=text`: its text, as a paste would, without the clipboard), `theme` and `size` change the looks, `cost` measures the processor time of the event thread and how long events waited. What a check needs and users must not get goes into the plugin only under the system property `myair.sandbox`, which `runIde` alone sets, as Tools › Try Session Input does (`sessioninput/SandboxSessionInput.kt`: the session view's bottom part on a real session of haiku in the project's directory).

An MCP tool is checked over real HTTP with `tools/sandbox-ui/mcp.py`. The sandbox's server is off at first: before the start, copy `options/mcpServer.xml` of your own IDE's config into `.intellijPlatform/sandbox/my-air/IU-*/config_runIde/options/` with another `mcpServerPort`. To see sessions run with a `-PsandboxHome`, make `<dir>/.claude` a junction to the real one (`mklink /J`); remove it with `rmdir`, never recursively.

```bash
python tools/sandbox-ui/mcp.py 64399 C:/tmp/proj my_air_session_resume '{"session":"<id>","prompt":"Go on"}'
```

With the screen off `runIde` does not start. `tools/headless-ide/run.sh` then runs a scenario (a Java class beside it) in a headless IDE with the built plugin and a home of its own, checks editors, diffs and Swing parts and writes screenshots; no JCEF pages, focus or key presses there. `ImagesScenario` opens the images of tool results in the image viewer and needs `RECORDING` or `TRANSCRIPT`:

```bash
./gradlew prepareSandbox && bash tools/headless-ide/run.sh RemarksScenario C:/tmp/remarks
./gradlew prepareSandbox && RECORDING=src/test/resources/sessionview/tool-images.transcript.jsonl bash tools/headless-ide/run.sh ImagesScenario C:/tmp/images
```

The two JCEF pages are npm projects built into the plugin's resources, and the built file is committed: `canvas-web/` (canvas frames) and `session-web/` (a session's thread, `src/main/resources/session/index.html`; its contract with the plugin is `session-web/src/protocol.json`). After a change in one:

```bash
cd session-web && npm ci && npm test && npm run build
npm run drive -- C:/tmp/shots                                # session-web only: checks the built page in a headless Chrome of its own, with screenshots
```

Real, long transcripts find what samples do not. `TranscriptMessages` writes what the page gets for each of them (kept outside the repository, it is private text) and counts how much is known of the files their turns changed, and `drive:real` opens, scrolls, resizes and streams into them and prints counts only:

```bash
MY_AIR_TRANSCRIPTS=C:/tmp/list.txt MY_AIR_MESSAGES=C:/tmp/messages ./gradlew test --tests '*TranscriptMessages' -i   # list.txt: a path per line
cd session-web && npm run drive:real -- C:/tmp/messages                      # HIDE_WORK=1 before it: with claude's work hidden
```

`session-web`'s page opened in a browser shows a sample thread; `#t=dark`, `#turns=500`, `#stream=0`, `#size=16`, `#prompt=bubble` and `#markdown=1` after the address pick a variant.

Tools › Install My Air Build and Restart (`InstallMyAirBuildAction`, shown only in a project with `build/distributions/my-air-*.zip`) installs that zip over the running My Air (`PluginInstaller.installAfterRestart`: the platform's startup script swaps the folder) and restarts the IDE without the platform's own question; it ends every `claude` running in its tabs, so it asks first when one of them works (`ExitConfirmation`).

## Build setup

- Compiles against the locally installed IDE (`local("E:/dev/apps/jetbrains/IntelliJ IDEA Ultimate")`, IU-263.7307.200; `sinceBuild` 263), not a downloaded one. Its classes are Java 25 (class version 69), hence `jvmToolchain(25)` with the IDE's own JBR registered in `gradle.properties`.
- Tests are plain JUnit 5 without the IntelliJ test framework. IDE jars are on the test classpath, so tests may use libraries the IDE ships (Gson, JNA), but not platform services. Keep logic that needs tests out of IDE-service code, as `retarget` (`TabRetargeting.kt`) and `TabStore` are.
- `ClaudeHomeWatcherTest` and `TabStoreTest` measure real file-system events and timings.
- `air-plugin/` is the unpacked JetBrains Air plugin (gitignored), kept as a reference only: inspect it with `javap`, never put it on the classpath. `docs/air-plugin-analysis.md` says how to decompile and search it and what its session tabs do; add what a new analysis finds there.

## Where the data comes from

All state is read from files `claude` writes; the plugin talks to a `claude` process only in `sessionview`. Unknown registry statuses and missing fields throw rather than being skipped: a new `claude` release that changes these formats should fail loudly. A problem in the live registry fails the whole refresh, and the Claude Sessions panel says so above its lists; a transcript line is left out alone and reported as an IDE error, so one damaged file never stops the others (`store/Problems.kt`). Details of each source: [docs/internals/data-sources.md](docs/internals/data-sources.md).

- **Profiles** (`store/Profiles.kt`): separate Claude Code config directories (`CLAUDE_CONFIG_DIR`) listed in `~/.my-air/profiles.json`; `default` is `~/.claude`, implicit. Every reader runs per profile and is merged; one session id in two profiles throws.
- **Transcripts** `<profile>/projects/<encoded-cwd>/<sessionId>.jsonl` (`ClaudeSessionScanner`): the directory name is lossy, so the cwd comes from the first line carrying one; one session may lie in several files; the date is the last message's timestamp, not the file's mtime; the scan is incremental and cached in `~/.my-air/scan-cache-*.json`.
- **Live registry** `<profile>/sessions/<pid>.json` (`LiveSessionRegistry`): an entry counts only if the pid's start time equals `procStart`; `/clear` and `/resume` keep the pid and rewrite `sessionId`; `bg`/`daemon`/`spare` kinds have special rules.
- **Tab store** `~/.my-air/` (`TabStore`), owned by this plugin: `ides/<pid>.json`, `requests/<pid>/`, `pins.json`, plus presets, plans, projects, reviews, scheduled tasks and the search index. Writes go to a temp file and are moved into place (`writeAtomically`).

## How the pieces fit

Packages under `dev.myair`, by feature: `claude` (reading `claude`'s files: `ClaudeSession`, scanner, registry, watcher), `store` (files in `~/.my-air` and `writeAtomically`), `folders` (folder model, `structure.json` store and history, MCP change lists), `mcp` (the toolset and its queries and JSON), `service` (`ClaudeSessionsService`, the taskbar board, tab re-targeting), `editor` (session tabs and `ClaudeSessionOpener`), `tabs` (finding tabs and windows, cross-IDE sync), `actions` (menu actions, worktrees, `Git`), `toolwindow` (the Claude Sessions panel), `prompt` (the new-session panel of the empty editor area), `planview` (the plan tab), `projects` (Claude projects: a plan's coordinator and its threads), `review` and `reviewview` (review folders and their tab), `canvas` and `canvasview` (canvas folders and their webview), `projects` (Claude projects: a plan whose manager runs its tasks as threads), `bots` and `botview` (autonomous bot folders, `SOUL.md`/`MEMORY.md`, triggers, `BotEditor`), `schedule` (scheduled tasks), `sessionview` (a session run over stream-json: its process and its thread), `sessionpage` (that thread in a tab: the JCEF page and its bridge), `sessioninput` (the bottom of its view: the message field and the requests claude waits on), `remarks` (remarks on lines of a turn's diff, brought to the session as one message), `dashboard`, `search`, `branchdiff`. Each package has a `README.md` with its own notes. Tests sit in the package of what they test. Classes named in `plugin.xml` and `my-air-mcp.xml` are found at runtime only, so a move must update them.

`ClaudeHomeWatcher` feeds `ClaudeSessionsService` (application service), which refreshes on file events plus every 60 s, holds the session list and live statuses, re-targets open tabs by pid (`retarget`) and notifies the tool-window panels.

Feature internals live in `docs/internals/`; read the one for the area you are changing before editing it:

| Area | File |
|------|------|
| Watcher, terminal-backed session tabs, `ClaudeSessionOpener`, `TabsSync`, close confirmations | [sessions-and-tabs.md](docs/internals/sessions-and-tabs.md) |
| New sessions in worktrees, session configurations (`presets.json`), the composer (`PromptPanel`) | [new-sessions.md](docs/internals/new-sessions.md) |
| Session tree and pinned list, Session Context, Branch Diff integration | [session-ui.md](docs/internals/session-ui.md) |
| Session view: the stream-json process, its protocol, the thread of turns, the message field and the requests | [session-view.md](docs/internals/session-view.md) |
| Plan folders (`structure.json` v3-5), plan tab, plan managers | [plans.md](docs/internals/plans.md) |
| Claude projects: a plan whose manager runs threads (`projects/`), reports, waking, memory | [projects.md](docs/internals/projects.md) |
| Review folders, reviewers, `my_air_review_*` tools | [reviews.md](docs/internals/reviews.md) |
| Canvas folders: `canvas.json`, `CanvasService`, placement rules, `my_air_canvas_*` tools and the render check, the canvas tab, its manager and clicks, New Canvas... and the tree | [canvases.md](docs/internals/canvases.md) |
| Bot folders: `bot.json`, `SOUL.md`, `MEMORY.md`, `BotService`, triggers, worktree runs, `my_air_bot_*` tools, `BotEditor`, New Bot... | [bots.md](docs/internals/bots.md) |
| Sessions dashboard, scheduled tasks | [dashboard-and-schedule.md](docs/internals/dashboard-and-schedule.md) |
| `taskbar/` WPF app and `board.json` | [taskbar.md](docs/internals/taskbar.md) |
| Decompiled JetBrains Air reference | [air-plugin-analysis.md](docs/air-plugin-analysis.md) |

Rules that hold across features:

- Keep logic that needs tests out of IDE-service code (as `retarget` and `TabStore`); tests have no platform services.
- Never read git, the registry or files on the EDT; the panels read off the EDT and rebuild when the answer lands.
- Session system-prompt text (`SessionSystemPrompt.kt`) must name every tool of `FoldersMcpToolset` (`SessionSystemPromptTest` checks it).
- `structure.json` is versioned; a build that writes a newer version stops older installs reading it, so bump only when a new field is used.
- When you change behaviour described in `docs/internals/`, update that file in the same commit (moved verbatim from the former CLAUDE.md, so it may lag the code: trust the code).
- When you add, remove or rename a public class or function, update the `README.md` of its package too (the interface index); `docs/internals/` describes behaviour across packages, the READMEs list what each package holds, and neither repeats the other.

Code, comments and strings are in English.
