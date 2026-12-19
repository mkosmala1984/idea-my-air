import { afterEach, describe, expect, it } from "vitest";
import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { Renderer, type ActionEvent } from "@openuidev/react-lang";
import { canvasLibrary } from "../library";
import type { WireTraceSnippet } from "../protocol";
import { highlightQuoteSpan, TraceSnippetsContext } from "./TraceQuote";

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

describe("TraceQuote and Trace Peek Drawer", () => {
  let root: Root | undefined;
  afterEach(() => act(() => root?.unmount()));

  it("highlightQuoteSpan matches across collapsed whitespace", () => {
    expect(highlightQuoteSpan("Use  local\n  git notes instead", "local git notes")).toEqual([
      "Use  ",
      "local\n  git notes",
      " instead",
    ]);
    expect(highlightQuoteSpan("abc", "missing")).toBeNull();
  });

  it("renders quote button, expands Trace Peek Drawer with highlighted quote, and emits OpenSession", async () => {
    const doc = `root = Stack([q])
q = TraceQuote("sess-12345678", 2, "local git notes")`;
    const key = "sess-12345678#2";
    const traces: Record<string, WireTraceSnippet> = {
      [key]: {
        key,
        session: "sess-12345678",
        event: 2,
        quote: "local git notes",
        sessionTitle: "Plan trace feature",
        turnIndex: 1,
        userPrompt: "Should we push trailers?",
        workSummary: "Worked · 2 steps",
        workSteps: ["Read src/Git.kt", "Searched notes"],
        replyText: "No, use local git notes so nothing leaks to Bitbucket.",
        citedText: "No, use local git notes so nothing leaks to Bitbucket.",
        citedKind: "assistant",
        error: null,
      },
    };
    const events: ActionEvent[] = [];
    const host = document.createElement("div");
    document.body.appendChild(host);
    root = createRoot(host);
    await act(async () =>
      root!.render(
        <TraceSnippetsContext.Provider value={traces}>
          <Renderer response={doc} library={canvasLibrary} isStreaming={false} onAction={(e) => events.push(e)} />
        </TraceSnippetsContext.Provider>,
      ),
    );

    const trigger = host.querySelector<HTMLButtonElement>(".myair-tracequote-trigger");
    expect(trigger?.textContent).toContain("local git notes");
    expect(host.querySelector(".myair-trace-drawer")).toBeNull();

    await act(async () => trigger!.click());
    expect(host.querySelector(".myair-trace-drawer")).not.toBeNull();
    expect(host.textContent).toContain("Plan trace feature");
    expect(host.textContent).toContain("Worked · 2 steps");
    expect(host.querySelector("mark.myair-trace-highlight")?.textContent).toBe("local git notes");

    const openBtn = [...host.querySelectorAll("button")].find((b) => b.textContent?.includes("Open Session"));
    await act(async () => openBtn!.click());
    expect(events.at(-1)).toMatchObject({ type: "OpenSession", params: { session: "sess-12345678" } });
  });
});
