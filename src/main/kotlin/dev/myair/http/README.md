# http

## Overview

Local loopback HTTP API (`/api/my-air/...`) registered on IntelliJ's built-in web server (`com.intellij.httpRequestHandler`) so browser extensions (such as the Shop PR Stacks Chrome extension) can start a new Claude Code session in a fresh worktree on a PR branch with a chosen prompt.

## Interface

- `MyAirApiProtocol.kt` (no IDE dependencies, covered by `MyAirApiProtocolTest`):
  - `API_TOKEN_HEADER = "X-My-Air-Token"`, `SESSION_KINDS = setOf("session", "canvas", "review", "quick-review")`
  - `StartSessionRequest` (with `kind`, `prNumber`, `model`, `effort`, `variants`, and `launchVariants()`), `StartSessionResponse` (with optional `folderId`, `kind`, and `sessions`), `OpenProjectInfo`, `HealthResponse` (with `models` and `efforts`), `ApiErrorResponse`
  - `generateApiToken()`, `isValidApiToken(expected, provided)`
  - `parseStartSessionRequest(body)`, `toJson(value)`
  - `remoteMatchesRepo(remoteUrl, repo)`, `resolveBranchRef(branch, branches, remote)`, `resolveDestRef(dest, branches, remote)`
- `MyAirHttpHandler` (`MyAirHttpHandler.kt`, registered in `META-INF/plugin.xml`):
  - `GET /api/my-air/health` — returns open projects (with `origin` remote URL), IDE built-in server port, saved `Preset` names, `MODELS`, `EFFORTS`, and supported `kinds`.
  - `POST /api/my-air/sessions/start` (and alias `POST /api/my-air/quick-review` defaulting `kind` to `"quick-review"`) — matches an open project (by `dir` or `repo` slug), optionally runs `git fetch`, fast-forwards an unused local branch if behind `origin/<branch>`, creates a worktree (`createWorktree`) per variant, records `dest` as `myAirBase`, and starts each as a plain session (`ClaudeSessionOpener.startNew`), a canvas folder (`CanvasService` + `CanvasTabs` + `CanvasOpener`), a review folder (`ReviewService` + `ReviewTabs` + `ReviewOpener`), or a lightweight Quick Review conductor session (`QuickReviewConfigStore` + `buildQuickReviewPreflight` + `quickReviewClaudeArgs`).

## Invariants

- Disabled by default (`MyAirSettings.httpApiEnabled = false`); requests without a valid `X-My-Air-Token` receive `401 Unauthorized`.
- Branch names starting with `-` or failing `git check-ref-format --branch` are rejected.
- All git operations run off the Netty I/O thread and off the EDT; IDE/UI calls run on the EDT.

## Verification

- Run: `./gradlew test --tests 'dev.myair.http.*'`
