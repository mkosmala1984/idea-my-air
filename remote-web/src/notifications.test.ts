import { describe, expect, it } from "vitest";
import { detectAlertEvents, type SessionSnapshot } from "./notifications";
import type { RemoteSession } from "./types";

function makeSession(overrides: Partial<RemoteSession>): RemoteSession {
  return {
    id: "s-1",
    title: "Refactor API",
    project: "E:/repo",
    projectName: "repo",
    cwd: "E:/repo",
    branch: "main",
    profile: "default",
    status: "IDLE",
    unread: false,
    pinned: false,
    settled: false,
    asks: false,
    openInIde: true,
    runningOutside: false,
    lastMessageEpochMs: 1000,
    briefGoal: null,
    briefCurrentTask: null,
    briefDone: 0,
    briefTotal: 0,
    folderId: null,
    ...overrides,
  };
}

describe("detectAlertEvents", () => {
  it("emits needs_input when transitioning to NEEDS_INPUT and finished when WORKING -> IDLE", () => {
    const prev = new Map<string, SessionSnapshot>([
      ["s-1", { status: "WORKING", unread: false }],
      ["s-2", { status: "WORKING", unread: false }],
      ["s-3", { status: "NEEDS_INPUT", unread: false }],
    ]);

    const events = detectAlertEvents(prev, [
      makeSession({ id: "s-1", title: "Alpha", status: "NEEDS_INPUT" }),
      makeSession({ id: "s-2", title: "Beta", status: "IDLE" }),
      makeSession({ id: "s-3", title: "Gamma", status: "NEEDS_INPUT" }),
      makeSession({ id: "s-4", title: "New", status: "NEEDS_INPUT" }),
    ]);

    expect(events.map((e) => [e.sessionId, e.kind])).toEqual([
      ["s-1", "needs_input"],
      ["s-2", "finished"],
    ]);
  });
});
