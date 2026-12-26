import { act } from "react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { Item, Look, Turn } from "../protocol";
import { longThread, sampleTurns } from "../sample";
import { PLAIN_LOOK } from "../store";
import { openPage, text, TIME, tool, turn, type Page } from "../testing";
import { BREAK, countOf, plain } from "./match";
import { read, SEARCHED } from "./page";
import { Search, type From, type Match } from "./search";
import { entriesOf, segmentsOf } from "./segments";

const hits = (name: string) => [...((CSS.highlights as unknown as Map<string, Set<Range>>).get(name) ?? [])];

describe("what counts as a match", () => {
  it("ignores case and kinds of white space, and keeps every character in its place", () => {
    expect(plain("A\tB\u00a0C\nD")).toBe("a b c d");
    expect(plain("İstanbul X")).toHaveLength("İstanbul X".length);
    expect(plain("İstanbul X").endsWith("stanbul x")).toBe(true);
    expect(countOf(plain("aAaA"), "aa")).toBe(2);
  });
});

/** The search over [turns] alone, and what it goes to from the start with each step. */
function walk(turns: Turn[], query: string, showWork = true, back = false): Match[] {
  const search = new Search();
  search.show(turns, showWork);
  search.ask(query);
  const seen: Match[] = [];
  let from: From = { turn: turns[0].id, key: "", above: () => 0 };
  for (let i = 0; i < search.snapshot().total!; i++) search.seek(from, back, (match) => {
    seen.push(match!);
    from = { match: match!, itself: false };
  });
  return seen;
}

describe("the search over the thread", () => {
  const turns = [
    turn([text("a", "One **nee**dle"), tool("1", "Bash", { input: { command: "find needle" }, result: "needle needle" }), text("b", "`needle`"), tool("2", "Bash", { input: { command: "x" }, result: "a needle" })], { prompt: { text: "Where is the NEEDLE?", images: [], time: TIME, pastes: [] } }),
    turn([{ kind: "notice", id: "n", level: "error", text: "needle", short: null }], { id: "u", prompt: null }),
  ];

  it("finds messages, answers, commands, outputs and notices in the order the page shows them", () => {
    expect(walk(turns, "needle").map((m) => `${m.turn} ${m.place}`)).toEqual([
      "t prompt#0", "t item a#text", "t step 1#input command", "t step 1#result", "t step 1#result", "t step 2#result", "t item b#text", "u item n#text",
    ]);
  });

  it("goes back in the opposite order, and around the end", () => {
    const places = (back: boolean) => walk(turns, "needle", true, back).map((m) => [m.place, m.nth]);
    expect(places(true)).toEqual(places(false).reverse());
  });

  it("finds hidden work where it stood, and says which piece it is", () => {
    expect(walk(turns, "needle", false).map((m) => [m.place, m.hidden])).toEqual([
      ["prompt#0", null], ["item a#text", null], ["step 1#input command", "1"], ["step 1#result", "1"], ["step 1#result", "1"], ["item b#text", null], ["step 2#result", "2"], ["item n#text", null],
    ]);
  });

  it("finds an edit once, in its diff", () => {
    const patch = { file: "a", hunks: [{ oldStart: 1, newStart: 1, lines: ["-old", "+needle"] }] };
    expect(walk([turn([tool("e", "Edit", { input: { file_path: "a", old_string: "old", new_string: "needle" }, patch, result: "ok" })])], "needle").map((m) => m.place)).toEqual(["diff e#patch"]);
    expect(walk([turn([tool("e", "Edit", { state: "error", input: { new_string: "needle" }, patch, result: "no" })])], "needle").map((m) => m.place)).toEqual(["step e#patch"]);
  });

  it("does not join two blocks into a match, but lines of one paragraph", () => {
    const search = (markdown: string, query: string) => walk([turn([text("a", markdown)], { prompt: null })], query).length;
    expect(search("one\ntwo", "one two")).toBe(1);
    expect(search("one\n\ntwo", "one two")).toBe(0);
    expect(search("| one | two |\n|--|--|\n| a | b |", "onetwo")).toBe(0);
  });

  it("takes no longer than a slice at a time, and counts all in the end", async () => {
    let clock = 0;
    const now = vi.spyOn(performance, "now").mockImplementation(() => (clock += 5));
    try {
      const search = new Search();
      search.show(longThread(12), true);
      search.ask("scan");
      expect(search.snapshot().total).toBeNull();
      await vi.waitFor(() => expect(search.snapshot().total).toBeGreaterThan(20));
      search.close();
    } finally {
      now.mockRestore();
    }
  });
});

describe("the search in the page", () => {
  let page: Page;
  beforeEach(() => void (page = openPage()));
  afterEach(() => page.close());

  const field = () => page.root.querySelector<HTMLInputElement>(".find input")!;
  const count = () => page.root.querySelector(".find-count")?.textContent;
  const ask = (step: -1 | 0 | 1 = 0) => page.apply({ type: "find", step });
  const type = (query: string) => act(() => {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, "value")!.set!.call(field(), query);
    field().dispatchEvent(new Event("input", { bubbles: true }));
  });
  const key = (name: string, target: Element = document.activeElement!, rest: KeyboardEventInit = {}) => {
    const event = new KeyboardEvent("keydown", { key: name, bubbles: true, cancelable: true, ...rest });
    act(() => void target.dispatchEvent(event));
    return event;
  };
  const current = () => hits("find-current").map(String);
  const at = () => hits("find-current")[0]?.startContainer.parentElement!;
  const look = (changes: Partial<Look>) => page.apply({ type: "theme", dark: false, look: { ...PLAIN_LOOK, ...changes } });
  const expanded = () => [...page.root.querySelectorAll(".thread [aria-expanded=true]")].length;
  const many = (n: number, items: (i: number) => Item[]) => Array.from({ length: n }, (_, i) => turn(items(i), { id: `t${i}`, prompt: { text: `Message ${i}`, images: [], time: TIME, pastes: [] } }));
  const drawnTurns = () => [...page.root.querySelectorAll<HTMLElement>("[data-turn]")].map((t) => t.dataset.turn);

  it("reads the same text in the page as in the thread, for every kind of thing in it", () => {
    const strange = ["1. a\n\n   ```js\n   let x = 1\n   ```\n2. b<br>c ~~d~~ [e](https://x.dev) ![f](g) [h][i][^1]\n\n[i]: a/b.kt\n[^1]: Note *k*\n\n> q\n> > r\n\n<b>html</b>\n\n| a | b |\n|--|--|\n| 1 |\n| 2 | 3 | 4 |\n\n- [x] done\n- one\n  - two\n\n***\n\n    indented\n\n~~~\nopen", "```mermaid\nflowchart LR\n A --> B"];
    page.apply({ type: "reset", dark: false, look: PLAIN_LOOK, turns: [...sampleTurns(), turn(strange.map((markdown, i) => text(`s${i}`, markdown)), { id: "strange", prompt: { text: "typed\n\npasted\n\nmore", images: [], time: TIME, pastes: [{ from: 7, to: 13 }] } })] });
    const words = (text: string) => text.split(BREAK).map((part) => part.trim()).filter((part) => part !== "");
    let compared = 0;
    for (const one of [...sampleTurns().slice(-1), { id: "strange" }].map(({ id }) => id)) {
      const whole = one === "strange" ? turn(strange.map((markdown, i) => text(`s${i}`, markdown)), { id: "strange", prompt: { text: "typed\n\npasted\n\nmore", images: [], time: TIME, pastes: [{ from: 7, to: 13 }] } }) : sampleTurns().at(-1)!;
      const said = new Map<string, string[]>();
      for (const segment of entriesOf(whole, true).flatMap(segmentsOf)) {
        const name = `${segment.place} ${segment.at}`;
        // A chart shows its table, and a diagram its source, only once opened.
        if (!segment.folds.length && !segment.more) said.set(name, [...(said.get(name) ?? []), ...words(segment.text)]);
      }
      const element = page.root.querySelector(`[data-turn="${one}"]`)!;
      for (const part of element.querySelectorAll<HTMLElement>(SEARCHED)) {
        const name = `${part.closest<HTMLElement>("[data-find]")!.dataset.find} ${part.dataset.at ?? null}`;
        if (!said.has(name)) continue;
        expect(words(read(part).text), name).toEqual(said.get(name));
        compared++;
      }
    }
    expect(compared).toBeGreaterThan(8);
  });

  it("opens with Ctrl+F or when the plugin asks, counts, and goes forth and back with the keys", () => {
    page.reset(turn([text("a", "one cat, two Cats"), text("b", "no dog, a cat")]));
    expect(key("f", document.body, { ctrlKey: true }).defaultPrevented).toBe(true);
    expect(document.activeElement).toBe(field());
    expect(page.posted.at(-1)).toEqual({ type: "finding", open: true });
    type("cat");
    expect([count(), current()]).toEqual(["1 of 3", ["cat"]]);
    expect(hits("find")).toHaveLength(3);
    key("Enter");
    expect([count(), current()]).toEqual(["2 of 3", ["Cat"]]);
    key("F3");
    expect(count()).toBe("3 of 3");
    key("Enter");
    expect(count()).toBe("1 of 3");
    key("Enter", field(), { shiftKey: true });
    expect(count()).toBe("3 of 3");
    key("F3", field(), { shiftKey: true });
    expect(count()).toBe("2 of 3");
    ask(1);
    expect(count()).toBe("3 of 3");
    type("catx");
    expect([count(), current(), hits("find")]).toEqual(["No matches", [], []]);
  });

  it("keeps the match while its word is typed on", () => {
    page.reset(turn([text("a", "ca cat cat cable")]));
    ask();
    type("c");
    key("Enter");
    expect(count()).toBe("2 of 4");
    type("ca");
    type("cat");
    expect(count()).toBe("1 of 2");
    key("Enter");
    type("ca");
    expect(count()).toBe("3 of 4");
  });

  it("draws the turn a match is in when it was left out of the page", () => {
    page.reset(...many(60, (i) => [text("a", i === 20 ? "the needle" : "hay")]));
    // jsdom lays nothing out, so all would be in sight: only the last turns are.
    const box = vi.spyOn(HTMLElement.prototype, "scrollHeight", "get").mockReturnValue(100_000);
    const top = vi.spyOn(HTMLElement.prototype, "scrollTop", "get").mockReturnValue(1e6);
    try {
      page.reset(...many(60, (i) => [text("a", i === 20 ? "the needle" : "hay")]));
      expect(drawnTurns()).not.toContain("t20");
      ask();
      type("needle");
      expect(count()).toBe("1 of 1");
      expect(drawnTurns()).toContain("t20");
      expect(at().closest<HTMLElement>("[data-turn]")!.dataset.turn).toBe("t20");
    } finally {
      box.mockRestore();
      top.mockRestore();
    }
  });

  it("opens the folds around a match, puts them back when it goes on and when it closes, and leaves the reader's own", () => {
    page.reset(turn([tool("1", "Bash", { result: "first needle" }), tool("2", "Bash", { result: "second needle" }), tool("3", "Bash"), text("b", "a needle here")]));
    act(() => page.root.querySelector<HTMLElement>(".work .fold")!.click());
    act(() => page.root.querySelectorAll<HTMLElement>(".step .fold")[2].click());
    expect(expanded()).toBe(2);
    ask();
    type("needle");
    expect([count(), at().className, expanded()]).toEqual(["1 of 3", "result", 3]);
    key("Enter");
    expect(at().closest(".step")!.querySelector(".summary")!.textContent).toBe("Bash 2");
    expect(expanded()).toBe(3);
    key("Enter");
    expect([count(), expanded()]).toEqual(["3 of 3", 2]);
    key("F3", field(), { shiftKey: true });
    expect(expanded()).toBe(3);
    key("Escape");
    expect([expanded(), page.root.querySelector(".find"), hits("find")]).toEqual([2, null, []]);
  });

  it("leaves open what the reader opened or closed again meanwhile", () => {
    page.reset(turn([tool("1", "Bash", { result: "a needle" })]));
    ask();
    type("needle");
    const step = () => page.root.querySelector<HTMLElement>(".step .fold")!;
    act(() => step().click());
    act(() => step().click());
    key("Escape", field());
    act(() => page.root.querySelector<HTMLElement>(".work .fold")!.click());
    expect(step().getAttribute("aria-expanded")).toBe("true");
  });

  it("opens what a long diff, a long paste and a diagram do not show at first", () => {
    const lines = Array.from({ length: 40 }, (_, i) => `+line ${i} ${i === 30 ? "needle" : ""}`);
    const paste = Array.from({ length: 30 }, (_, i) => (i === 25 ? "needle" : `row ${i}`)).join("\n");
    page.reset(turn([tool("e", "Write", { input: { file_path: "a" }, patch: { file: "a", hunks: [{ oldStart: 1, newStart: 1, lines }] } }), text("m", "```chart\n{\"type\":\"bar\",\"data\":[[\"needle\",3]]}\n```")], { prompt: { text: paste, images: [], time: TIME, pastes: [{ from: 0, to: paste.length }] } }));
    ask();
    type("needle");
    expect([count(), at().className]).toEqual(["1 of 3", "pasted-text"]);
    key("Enter");
    expect(at().textContent).toBe("+line 30 needle");
    expect(page.root.querySelector(".pasted")!.textContent).not.toContain("needle");
    key("Enter");
    expect([count(), at().tagName]).toEqual(["3 of 3", "TH"]);
  });

  it("shows only the piece of hidden work a match is in, also of a turn that shows nothing else", () => {
    look({ showWork: false });
    page.apply({ type: "reset", dark: false, look: { ...PLAIN_LOOK, showWork: false }, turns: [turn([text("a", "Text"), tool("1", "Bash"), tool("2", "Bash", { result: "a needle" })]), turn([tool("3", "Bash", { result: "needle" })], { id: "u", prompt: null })] });
    expect(drawnTurns()).toEqual(["t"]);
    ask();
    type("needle");
    expect([count(), page.root.querySelectorAll(".revealed .step").length, at().className]).toEqual(["1 of 2", 1, "result"]);
    key("Enter");
    expect([count(), drawnTurns(), page.root.querySelectorAll(".revealed").length]).toEqual(["2 of 2", ["t", "u"], 1]);
    look({ showWork: true });
    expect(page.root.querySelector(".revealed")).toBeNull();
    look({ showWork: false });
    key("Escape");
    expect([drawnTurns(), page.root.querySelector(".revealed")]).toEqual([["t"], null]);
  });

  it("counts on while an answer is written, and stays at its match", () => {
    vi.useFakeTimers();
    try {
      page.reset(turn([text("a", "cat cat")]), turn([text("b", "a cat", true)], { id: "u", state: "working", ended: null }));
      ask();
      type("cat");
      key("Enter");
      expect(count()).toBe("2 of 3");
      const place = at();
      const scrolls = vi.spyOn(HTMLElement.prototype, "scrollTop", "set");
      for (let i = 0; i < 5; i++) page.apply({ type: "delta", turn: "u", item: "b", text: " and a cat" });
      act(() => vi.advanceTimersByTime(300));
      expect([count(), current()]).toEqual(["2 of 8", ["cat"]]);
      expect(at()).toBe(place);
      expect(scrolls).not.toHaveBeenCalled();
      // A step that is finished only now stands before the match.
      page.apply({ type: "turn", turn: turn([tool("1", "Bash", { result: "cat" }), text("a", "cat cat")]) });
      act(() => vi.advanceTimersByTime(300));
      expect(count()).toBe("3 of 9");
      scrolls.mockRestore();
    } finally {
      vi.useRealTimers();
    }
  });

  it("takes Escape before Claude's turn is interrupted, and gives the focus back", () => {
    page.reset(turn([tool("1", "Bash", { result: "needle" })]));
    const fold = page.root.querySelector<HTMLElement>(".work .fold")!;
    const box = vi.spyOn(fold, "getBoundingClientRect").mockReturnValue(new DOMRect(0, -5, 10, 10));
    const height = vi.spyOn(HTMLElement.prototype, "clientHeight", "get").mockReturnValue(500);
    fold.focus();
    ask();
    type("needle");
    key("Escape");
    expect(document.activeElement).toBe(fold);
    expect(page.posted.filter((m) => m.type === "finding")).toEqual([{ type: "finding", open: true }, { type: "finding", open: false }]);
    key("Escape", document.body);
    expect(page.posted.at(-1)).toEqual({ type: "interrupt" });
    box.mockRestore();
    height.mockRestore();
  });

  it("says when the page went elsewhere, for the plugin to have it painted anew", () => {
    page.reset(turn([text("a", "needle and needle")]));
    const jumps = () => page.posted.filter((m) => m.type === "jumped").length;
    ask();
    expect(jumps()).toBe(0);
    type("needle");
    const typed = jumps();
    expect(typed).toBeGreaterThan(0);
    key("Enter");
    expect(jumps()).toBe(typed + 1);
    key("Escape");
    expect(jumps()).toBe(typed + 2);
  });

  it("finds an answer that cannot be drawn in the source it shows", () => {
    page.reset(turn([text("a", `${">".repeat(20_000)} needle`)]));
    ask();
    type("needle");
    expect([count(), at().className]).toEqual(["1 of 1", "undrawn"]);
  });

  it("closes with the thread it was opened in", () => {
    page.reset(turn([]));
    ask();
    page.reset(turn([], { id: "u" }));
    expect(page.root.querySelector(".find")).toBeNull();
    expect(page.posted.at(-1)).toEqual({ type: "finding", open: false });
  });

  it("writes nothing of the thread as HTML and copies nothing", () => {
    page.reset(turn([text("a", "<img src=x onerror=alert(1)>")]));
    ask();
    type("<img src=x");
    key("a", field(), { ctrlKey: true });
    key("ArrowLeft", field(), { shiftKey: true });
    expect([count(), page.root.querySelector("img")]).toEqual(["1 of 1", null]);
    expect(page.posted.some((m) => m.type === "copy")).toBe(false);
  });
});
