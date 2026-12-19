import { describe, expect, it } from "vitest";
import { formatSelectionMarkdown, selectionAskPayload } from "./selection";
import { collectSections } from "../nav/ContentsRail";
import { routeCanvasEmbedScroll } from "../scroll/embedScroll";

describe("selection formatting and Ask payload", () => {
  const rect = { top: 10, left: 20, width: 100, height: 20 };

  it("formats prose selection as a Markdown blockquote", () => {
    const md = formatSelectionMarkdown({ kind: "text", text: "first line\nsecond line", rect });
    expect(md).toBe("Selected text:\n> first line\n> second line");
  });

  it("formats code selection with file path, range and side", () => {
    const md = formatSelectionMarkdown({ kind: "code", text: "val x = 1", path: "src/A.kt", startLine: 4, endLine: 6, side: "base", rect });
    expect(md).toBe("Selected code (`src/A.kt:4-6` (base)):\n```\nval x = 1\n```");
  });

  it("builds Ask payload with optional question and structured selection context", () => {
    const payload = selectionAskPayload({ kind: "code", text: "return null", path: "src/A.kt", startLine: 12, endLine: 12, rect }, "Why null?");
    expect(payload).toEqual({
      message: "src/A.kt:12 Why null?",
      context: { selection: { kind: "code", text: "return null", path: "src/A.kt", startLine: 12, endLine: 12 } },
    });
  });
});

describe("ContentsRail section collection", () => {
  it("collects headings and data-canvas-section elements while skipping nested board bodies", () => {
    const root = document.createElement("div");
    root.innerHTML = `
      <h2>Overview</h2>
      <div data-canvas-section="Code: App.kt"></div>
      <div class="myair-board-frame-body"><h3>Ignored inside board</h3></div>
      <h3>Details</h3>
    `;
    const sections = collectSections(root);
    expect(sections.map((s) => [s.label, s.level])).toEqual([
      ["Overview", 1],
      ["Code: App.kt", 2],
      ["Details", 2],
    ]);
  });
});

describe("smart embed scroll latching", () => {
  it("intercepts unmodified vertical wheel over an unfocused board and leaves Ctrl+wheel alone", () => {
    const root = document.createElement("div");
    const board = document.createElement("div");
    board.className = "myair-board";
    root.appendChild(board);
    document.body.appendChild(root);

    let scrolledBy = 0;
    const origScrollBy = window.scrollBy;
    window.scrollBy = ((arg: ScrollToOptions | number) => {
      if (typeof arg === "object" && arg.top != null) scrolledBy += arg.top;
    }) as typeof window.scrollBy;

    const cleanup = routeCanvasEmbedScroll(root);
    try {
      const plain = new WheelEvent("wheel", { deltaY: 60, cancelable: true, bubbles: true });
      board.dispatchEvent(plain);
      expect(plain.defaultPrevented).toBe(true);
      expect(scrolledBy).toBe(60);

      const zoom = new WheelEvent("wheel", { deltaY: 60, ctrlKey: true, cancelable: true, bubbles: true });
      board.dispatchEvent(zoom);
      expect(zoom.defaultPrevented).toBe(false);
    } finally {
      cleanup();
      window.scrollBy = origScrollBy;
      root.remove();
    }
  });
});
