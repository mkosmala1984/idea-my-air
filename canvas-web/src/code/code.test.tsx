import { afterEach, describe, expect, it } from "vitest";
import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { Renderer, type ActionEvent } from "@openuidev/react-lang";
import { canvasLibrary } from "../library";
import { formatSourceRef, openFileParams, sourceAnchorKey } from "./anchor";
import { CodeSnippetsContext } from "./CodePeek";
import { tokenizeLine } from "./highlight";
import type { WireSnippet } from "../protocol";

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

describe("source anchors", () => {
  it("sourceAnchorKey matches Kotlin format", () => {
    expect(sourceAnchorKey("src/A.kt")).toBe("head:src/A.kt");
    expect(sourceAnchorKey("src/A.kt", 12)).toBe("head:src/A.kt:12");
    expect(sourceAnchorKey("src/A.kt", 12, 12)).toBe("head:src/A.kt:12");
    expect(sourceAnchorKey("src/A.kt", 12, 24)).toBe("head:src/A.kt:12-24");
    expect(sourceAnchorKey("src/A.kt", 5, 9, "base", "Foo.bar")).toBe("base:src/A.kt:5-9#Foo.bar");
    expect(sourceAnchorKey("src/A.kt", null, null, "diff", "MyClass")).toBe("diff:src/A.kt#MyClass");
  });

  it("formatSourceRef and openFileParams handle ranges, sides and symbols", () => {
    expect(formatSourceRef({ path: "src/A.kt", line: 10, endLine: 20, side: "diff" })).toBe("src/A.kt:10-20 (diff)");
    expect(formatSourceRef({ path: "src/A.kt", symbol: "MyClass" })).toBe("src/A.kt · MyClass");
    expect(formatSourceRef({ path: "src/A.kt", line: 1 }, "Custom")).toBe("Custom");
    expect(openFileParams({ path: "src/A.kt", line: 4, endLine: 8, side: "base", symbol: " run " }))
      .toEqual({ path: "src/A.kt", line: 4, endLine: 8, side: "base", symbol: "run" });
  });
});

describe("syntax tokenizer", () => {
  it("tokenizes keywords, strings, numbers, types and comments", () => {
    const kt = tokenizeLine('val count = 42 // Answer', "App.kt");
    expect(kt.filter((t) => t.kind !== "plain")).toEqual([
      { kind: "kw", text: "val" },
      { kind: "num", text: "42" },
      { kind: "cmt", text: "// Answer" },
    ]);
    const py = tokenizeLine('def greet(): # hi "x"', "app.py");
    expect(py.some((t) => t.kind === "kw" && t.text === "def")).toBe(true);
    expect(py.some((t) => t.kind === "cmt" && t.text === '# hi "x"')).toBe(true);
  });
});

describe("CodePeek component", () => {
  let root: Root | undefined;
  afterEach(() => act(() => root?.unmount()));

  async function renderPeek(doc: string, snippets: Record<string, WireSnippet>) {
    const events: ActionEvent[] = [];
    const host = document.createElement("div");
    document.body.appendChild(host);
    root = createRoot(host);
    await act(async () =>
      root!.render(
        <CodeSnippetsContext.Provider value={snippets}>
          <Renderer response={doc} library={canvasLibrary} isStreaming={false} onAction={(e) => events.push(e)} />
        </CodeSnippetsContext.Provider>,
      ),
    );
    return { host, events };
  }

  it("renders live lines, stale badge, OpenFile click, Copy click and line comments", async () => {
    const doc = `root = Stack([p])
p = CodePeek("src/App.kt", 10, 11, "head", "Entry")`;
    const key = "head:src/App.kt:10-11";
    const { host, events } = await renderPeek(doc, {
      [key]: { key, path: "src/App.kt", side: "head", startLine: 10, endLine: 11, totalLines: 50, lines: ["fun main() {", "}"], stale: true, error: null },
    });

    expect(host.textContent).toContain("src/App.kt:10-11");
    expect(host.textContent).toContain("Entry");
    expect(host.textContent).toContain("Changed since frame");
    expect(host.textContent).toContain("fun main() {");

    const openBtn = [...host.querySelectorAll("button")].find((b) => b.textContent === "Open");
    await act(async () => openBtn!.click());
    expect(events.at(-1)).toMatchObject({ type: "OpenFile", params: { path: "src/App.kt", line: 10, endLine: 11, side: "head" } });

    const copyBtn = [...host.querySelectorAll("button")].find((b) => b.textContent === "Copy");
    await act(async () => copyBtn!.click());
    expect(events.at(-1)).toMatchObject({ type: "CopyToClipboard", params: { text: "fun main() {\n}" } });

    const lineBtn = [...host.querySelectorAll("button")].find((b) => b.textContent === "11");
    await act(async () => lineBtn!.click());
    expect(events.at(-1)).toMatchObject({ type: "OpenFile", params: { path: "src/App.kt", line: 11, side: "head" } });
  });

  it("shows snippet error when source could not be resolved", async () => {
    const doc = `root = Stack([p])
p = CodePeek("missing.kt", 1, 5)`;
    const key = "head:missing.kt:1-5";
    const { host } = await renderPeek(doc, {
      [key]: { key, path: "missing.kt", side: "head", startLine: null, endLine: null, totalLines: null, lines: null, stale: false, error: "file 'missing.kt' does not exist" },
    });
    expect(host.textContent).toContain("file 'missing.kt' does not exist");
  });
});
