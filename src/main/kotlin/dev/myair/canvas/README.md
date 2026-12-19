# dev.myair.canvas

## Overview

Canvas folders: the application service that reads and writes `~/.my-air/canvases/<folderId>/canvas.json`, the frame operations the MCP tools and (later) the tab apply, how frames learn their author from transcripts, and the canvas prompts. The model and the file (`Canvas`, `Frame`, `CanvasFiles`) live in `store/Canvases.kt`; the webview and its protocol in `canvasview/`; the tools in `mcp/CanvasMcpToolset.kt`. Behaviour across packages: `docs/internals/canvases.md`.

## Interface

- `CanvasService.kt`:
  - `@Service(APP) class CanvasService`, with `canvases`, `onDiskIds`, `canvas(folderId)`, `file(folderId)`, `subscribe(parent, listener)`, `update(folderId, op)`, `create(folderId, canvas)`, `moveManagers(switched)` and `refresh()`.
  - `class CanvasServiceStartup` (a `postStartupActivity` in `plugin.xml`).
  - Pure: `canvasesInStructure(all, structure)`, `shownFrames(sessions)`, `authorsDue(canvases, shows)`.
- `CanvasChanges.kt`: `managedCanvasFolder(canvases, sessionId)`, `addFrame(canvas, title, openui, now, sourceHashes)`, `setState(canvas, frame, state)`, `setAuthor(canvas, frame, session)`, `learnAuthors(canvas, folderId, shows)`, `patchFrame(canvas, frame, patch, expect, sourceHashes)`, `setSourceHashes(canvas, frame, hashes)`, `moveInFrame(canvas, frame, element, x, y, w, h)`, `editInFrame(canvas, frame, edit)`, and `object CanvasChanges` with `apply(canvas, changes)` (ops `remove_frame`, `set_title`, `clear`).
- `CanvasSources.kt`: `enum class SourceSide` (`HEAD`, `BASE`, `DIFF`), `data class SourceAnchor`, `data class ResolvedSource`, `data class CanvasSnippet`, `MAX_PEEK_LINES`, `DEFAULT_PEEK_WINDOW`, `sourceAnchorKey(...)`, `resolveCanvasPath(path, roots)`, `extractCanvasSources(openui)`, `resolveCanvasSource(...)`, `resolveCanvasSources(...)`, `sourceHashesOf(resolved)`, `snippetsOf(resolved)`.
- `CanvasTraces.kt`: `data class TraceAnchor`, `data class ResolvedTrace`, `data class CanvasTraceSnippet`, `data class TraceSessionLookup`, `traceAnchorKey(session, event)`, `extractCanvasTraces(openui)`, `resolveCanvasTrace(...)`, `resolveCanvasTraces(...)`, `traceSnippetsOf(resolved)`.
- `OpenUiMerge.kt`: `mergeOpenUi(existing, patch)` (a port of lang-core's `mergeStatements`) giving `data class OpenUiMerge(text, set, removed)`, `moveBoardElement(openui, element, x, y, w, h)`, `editBoard(openui, edit)` with `sealed interface BoardEdit` (`Add(board, kind, x, y)`, `Connect(board, from, to)`, `Remove(ids)`, `Text(element, text)`), `SHAPE_KINDS`, `openUiString(text)`, `openUiStatements(src)` with `data class OpenUiStatement(name, text)`, and `openUiRev(openui)`.
- `CanvasPrompts.kt`: `openUiPrompt` (resource `/canvas/system-prompt.txt`), `openUiDefaultReference()` (compact manager reference replacing `### Diagrams` with a pointer), `canvasRules()`, `canvasManagerPrompt(folderId, canvas)`, `canvasHandoverMessage(folderId, name, canvas)` (what `my_air_canvas_set_manager` and Add Canvas... send: the manager prompt without the OpenUI reference), `canvasLanguage(components?)` (what `my_air_canvas_language` returns), `openUiReference(components)` (the reference cut to the named components' groups) and `CANVAS_MANAGER_FIRST_MESSAGE`.

## Invariants

- `CanvasService` state (`canvases`, the listeners) is touched on the EDT only; reads run on one background thread and only the latest lands. It is the only writer of `canvas.json`. `update` reads the file from disk first (another IDE may have added a frame), as `ReviewService.update` does, and writes only when the canvas changed.
- `canvases` holds only folders of the structure; a `canvas.json` that cannot be read is a failed `Result`, never skipped. `onDiskIds` holds every `canvas.json` on disk, readable or not: what the placement rules (`folders/KindPlacement.kt`) know as canvas folders.
- Frame ids are `C<next>` and `next` is never lowered, also by `clear`, so a click on an old frame never reaches a new one. `addFrame` and `CanvasFiles.write` keep the newest 50 frames.
- `CanvasChanges.apply` is all or none; an unknown op or field fails naming the change (1-based) and the key.
- `mergeOpenUi` must merge as lang-core does: `OpenUiMergeTest` runs the cases of `canvas-web/src/merge/merge-cases.json`, which `cases.mjs` writes with lang-core itself and `merge.test.ts` keeps current. A patch is refused unless `expect` is the frame's current `openUiRev`, so a change made in between is never overwritten.
- An author once set is kept (`setAuthor`); authors are learned only for frames without one, from `ClaudeSession.shownFrames` of the same folder.
- The manager prompt goes in a file (`--append-system-prompt-file`): it spans lines and holds the 36k-character OpenUI prompt. `CanvasPromptsTest` checks that it names every `CanvasMcpToolset` tool.

## Side Effects

- Creates `~/.my-air/canvases/` and writes `canvas.json` files; watches the directory (`ClaudeHomeWatcher`) until disposed.

## Verification

- `./gradlew test --tests 'dev.myair.canvas.*'`
