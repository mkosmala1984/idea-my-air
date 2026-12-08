# remote

## Overview

Embedded HTTP + SSE server and PWA bridge for controlling My Air sessions remotely from an Android phone or tablet.
Binds on `0.0.0.0:<port>` (LAN) or `127.0.0.1:<port>` (for Tailscale Serve) independently of IntelliJ's built-in loopback server,
serving the bundled PWA from `resources/remote-web/` and exposing `/api/remote/...`.

## Interface

- `TranscriptFeed.kt` (no IDE dependencies, covered by `TranscriptFeedTest`):
  - `FeedToolCall`, `FeedTurn`, `TranscriptFeed`, `TranscriptFeed.read(file, previous)`
- `RemoteProtocol.kt` (no IDE dependencies, covered by `RemoteProtocolTest`):
  - `DEFAULT_REMOTE_PORT` (7890), `REMOTE_SESSION_COOKIE`, `MAX_REMOTE_IMAGE_BYTES`
  - DTOs: `RemoteCountsDto`, `RemoteBackgroundTaskDto`, `RemoteSessionDto` (including optional `contextTokens`, `contextWindow`, `contextPercent`, `contextLevel`, `cacheHitPercent`, `estimatedCostUsd`), `RemoteFolderDto`, `RemoteProjectDto`, `RemotePresetDto`, `RemoteStateResponse`, `TranscriptFeedResponse`, `ScreenSnapshotResponse`, `ProjectBranchesResponse`, `UploadImageResponse`, `RemoteGitFileDto`, `RemoteGitStatusResponse`, `RemoteGitDiffResponse`, `RemotePlanTaskDto`, `RemotePlanMilestoneDto`, `RemotePlanQuestionDto`, `RemotePlanDecisionDto`, `RemotePlanResponse`, `RemoteActionResponse`, `RemoteErrorResponse`
  - Requests & helpers: `PairRequest`, `ReplyRequest`, `KeysRequest`, `PinRequest`, `StartRemoteSessionRequest`, `UploadImageRequest`, `AnswerPlanQuestionsRequest`, `parsePairRequest`, `parseReplyRequest`, `parseKeysRequest`, `parsePinRequest`, `parseStartRemoteSessionRequest`, `parseUploadImageRequest`, `saveRemoteImage`, `parseAnswerPlanQuestionsRequest`, `validateRelativeRepoPath`, `resolveKeySequence`, `detectLanAddresses`, `parseTailscaleDnsName`, `detectTailscaleDnsName`, `RemoteApiException`, `remoteToJson`
- `RemoteAuth.kt`:
  - `RemoteAuth(tokenProvider)` — constant-time token check, cookie session store (`pair`, `isAuthorized`, `revokeAll`), `RemoteAuth.pairingUrl(host, port, token)`, `RemoteAuth.pairingUrlFromBase(baseUrl, token)`
- `RemoteServer.kt` (covered by `RemoteServerTest`):
  - `RemoteBackend` interface
  - `RemoteServer(bindHost, port, auth, backend, staticLoader, heartbeatSeconds)` (`Closeable`): REST endpoints, SSE `/api/remote/events`, static PWA assets with SPA fallback, `broadcast(event, payload)`
- `RemoteService.kt`:
  - `RemoteStartup` (`ProjectActivity`, registered in `plugin.xml`)
  - `RemoteService` (`@Service(APP)`, `Disposable`, `RemoteBackend`): `reconfigure()`, `revokeAllDevices()`, `statusText()`, `getInstance()`

## Invariants

- Disabled by default (`MyAirSettings.remoteEnabled = false`).
- All `/api/remote/*` endpoints except `/health`, `/auth`, `/pair`, and `/logout` require either a valid paired `HttpOnly` session cookie or `X-My-Air-Token`.
- Request parsers reject unknown JSON keys and flag-like git branch names starting with `-`.
- IDE services (`ClaudeSessionsService`, `ClaudeSessionOpener`, `SessionHosts`, `SessionPane`) are always touched on the EDT; git and transcript reads run off the EDT.

## Verification

- Run: `./gradlew test --tests 'dev.myair.remote.*'`
