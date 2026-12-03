# Android Remote Control (PWA + Embedded HTTP/SSE Server)

## Goal

Let the user remotely inspect, open, start, and reply to My Air Claude Code sessions from an Android phone or tablet while IntelliJ IDEA with My Air is running on Windows.

## Decisions

- **Network**: Local Wi-Fi (LAN) first (`0.0.0.0:<port>`), with a bind-mode switch (`LAN` / `Loopback`) so switching to `tailscale serve https / http://127.0.0.1:<port>` later needs zero code changes.
- **Client**: Responsive PWA (`remote-web/`, React 19 + TypeScript + Vite) bundled into the plugin resources (`src/main/resources/remote-web/`), supporting both 1-column Android phone layout and 2-column Android tablet layout.
- **Host lifecycle**: Embedded inside the My Air IntelliJ plugin (no separate daemon). Runs a dedicated JDK `com.sun.net.httpserver.HttpServer` with virtual threads so IntelliJ's built-in loopback server (`63342`) stays private.
- **Tab behavior**: Opening or replying to a session from Android opens a normal editor tab in IntelliJ (focusing an existing tab if already open).

## Architecture

### Package `dev.myair.remote`

Pure, JUnit 5-testable layer (no IDE platform services):
- `RemoteProtocol.kt`: strict JSON DTOs and request parsers (unknown fields rejected):
  - `RemoteStateResponse`: sessions (id, title, project, cwd, branch, profile, status, unread, pinned, settled, lastMessageEpochMs, brief, asks, openInIde), folders, presets, open projects, profiles, attention counts.
  - `TranscriptFeedResponse`: session id, byte offset, list of `FeedTurn` (index, prompt, promptTimestamp, assistantBlocks, toolCalls, timestamp), `hasPendingPrompt`.
  - `ScreenSnapshotResponse`: `available`, `lines`, `status`, `reason`.
  - `ReplyRequest(text)`, `KeysRequest(key, text)`, `StartRemoteSessionRequest(projectDir, folderId, preset, prompt, worktree, baseBranch, profile)`.
  - `RemoteApiError(code, message)`.
- `TranscriptFeed.kt`: incremental append-only parser over `<sessionId>.jsonl` (building on `ClaudeSessionScanner.forEachCompleteLine` and `promptText`), producing full conversation turns (human prompt, assistant Markdown blocks, tool calls with name/summary/error flag).
- `RemoteAuth.kt`: pairing URL builder (`http://<host>:<port>/#pair=<token>`), session cookie issuance/validation (HttpOnly, SameSite=Lax), constant-time token check via `isValidApiToken`, and QR code matrix generator (or SVG QR) for Settings UI.
- `RemoteServer.kt`: JDK `HttpServer` with virtual-thread executor:
  - Static PWA assets from classpath (`/remote-web/`) with SPA fallback to `index.html`.
  - Auth gate on `/api/remote/*` (accepts valid session cookie or `X-My-Air-Token` header; `/api/remote/pair` exchanges token for session cookie; `/api/remote/health` returns minimal ok/version).
  - SSE stream `GET /api/remote/events` pushing `state` change notifications and heartbeats every 15s.
  - REST endpoints:
    - `GET /api/remote/state`
    - `GET /api/remote/sessions/{id}/messages?after=<offset>`
    - `GET /api/remote/sessions/{id}/screen`
    - `POST /api/remote/sessions/{id}/open`
    - `POST /api/remote/sessions/{id}/reply`
    - `POST /api/remote/sessions/{id}/keys`
    - `POST /api/remote/sessions/{id}/seen`
    - `POST /api/remote/sessions/{id}/settle`
    - `POST /api/remote/sessions/start`

IDE integration layer:
- `RemoteService.kt` (`@Service(APP)`): manages `RemoteServer` lifecycle based on `MyAirSettings` (`remoteEnabled`, `remoteBindMode`, `remotePort`, `remoteToken`), subscribes to `ClaudeSessionsService` and `SessionTerminals` to broadcast SSE updates, implements `RemoteBackend` calling `ClaudeSessionOpener`, `SessionHosts`, `SessionPane`, `ClaudeSessionsService`, and `PresetStore`.
- `SessionPane` additions:
  - `screenLines(maxLines: Int): List<String>?` reading the visible Ghostty terminal editor's document text (last non-empty lines).
  - `sendKeys(raw: String): Boolean` sending control/key sequences via `view.sendText(raw)`.
  - `isReady(): Boolean` indicating the terminal view is attached.
- `MyAirSettings` / `MyAirConfigurable`:
  - `remoteEnabled: Boolean` (default `false`), `remotePort: Int` (default `7890`), `remoteBindLan: Boolean` (default `true`), `remoteToken: String?`.
  - Settings panel with enable toggle, bind mode (LAN / Loopback for Tailscale), port, copyable LAN URL, token regenerate button, and rendered QR code.

### Frontend `remote-web/`

- Vite + React 19 + TypeScript + Vitest (same toolchain as `canvas-web/`).
- Builds into `src/main/resources/remote-web/` (with `manifest.webmanifest`, app icon SVG/PNG).
- Views:
  - Pairing screen (auto-pairs from `#pair=<token>` QR link, or manual token paste).
  - Attention queue (`Needs Input`, `Unread`, `Working`, `Recent`) + All/Folders filter + search input.
  - Chat view: Markdown rendering, collapsible tool calls, live SSE refresh, composer with send button, "Open in IDE" and "Settle" actions.
  - Interactive TUI drawer (auto-shown when `NEEDS_INPUT`, toggleable anytime): monospace terminal screen preview + touch buttons (`1`, `2`, `3`, `↑`, `↓`, `Enter`, `Esc`, `Ctrl+C`).
  - New session modal/sheet: project, optional folder, optional preset, optional worktree + base branch, first prompt.
  - Responsive: 1-column on phone (`< 768px`), 2-column split on tablet (`>= 768px`).

## Future Phases (Out of Scope for MVP)

- Multi-IDE leader election / HTTP proxy across multiple IntelliJ instances via `ides/<pid>.json`.
- Tailscale Serve automation + Android Web Push (VAPID) notifications.
- Image upload from Android gallery/camera to `~/.my-air/images/` as `@path`.
