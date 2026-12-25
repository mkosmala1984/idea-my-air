import { act } from "react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { Item, Prompt, Turn } from "../protocol";
import { PLAIN_LOOK } from "../store";
import { openPage, text, turn, type Page } from "../testing";
import { entriesOf, rowsOf, unlessSame } from "./entries";

const prompt = (text: string, rest: Partial<Prompt> = {}): Prompt => ({ text, images: [], time: "2026-12-24T14:00:00.000Z", pastes: [], ...rest });
const said = (id: string, text: string, rest: Partial<Prompt> = {}, items: Item[] = []) => turn(items, { id, prompt: prompt(text, rest) });
const notice = (id: string, level: "info" | "wake" | "task" | "compact", text = "x"): Item => ({ kind: "notice", id, level, text, short: null });
const many = (n: number) => Array.from({ length: n }, (_, i) => said(`t${i}`, `Message ${i}`, {}, [text("a", "An answer")]));

describe("what the list holds", () => {
  const shown = (turns: Turn[], query = "") => rowsOf(entriesOf(turns), query).map((row) => (row.kind === "message" ? row.line : row.kind));

  it("is every message of the user's in the thread's order, and nothing that something else began", () => {
    expect(shown([
      said("a", "First"), turn([notice("n1", "wake", 'Message from session "T8"')], { id: "b", prompt: null }), said("c", "Sent while Claude worked"),
      turn([notice("n2", "task", "Background task finished: build")], { id: "d", prompt: null }), turn([text("x", "Woken")], { id: "e", prompt: null }), said("f", "/context"),
    ])).toEqual(["First", "Sent while Claude worked", "/context"]);
  });

  it("parts it where the conversation was compacted, also by the user, and only there", () => {
    expect(shown([said("a", "One", {}, [notice("n", "info", "Conversation compacted")]), said("b", "Two", {}, [notice("m", "compact")]), said("c", "/compact", {}, [notice("o", "compact")]), said("d", "Three")]))
      .toEqual(["One", "Two", "compaction", "/compact", "compaction", "Three"]);
  });

  it("names the days when there are several", () => {
    const [late, early] = [new Date(2026, 11, 23, 23, 50).toISOString(), new Date(2026, 11, 24, 0, 10).toISOString()];
    expect(shown([said("a", "One", { time: late }), said("b", "Two", { time: late })])).toEqual(["One", "Two"]);
    expect(shown([said("a", "One", { time: late }), said("b", "Two", { time: late }), said("c", "Three", { time: early })])).toEqual(["day", "One", "Two", "day", "Three"]);
    expect(shown([said("a", "One", { time: late }), said("c", "Three", { time: early })], "three")).toEqual(["day", "Three"]);
  });

  it("shows the first line the user typed, else the first pasted one", () => {
    const pasted = "log line\nmore\n\nWhat is this?\nTell me";
    expect(shown([said("a", "\n\n  Look here\nand there"), said("b", pasted, { pastes: [{ from: 0, to: 13 }] }), said("c", "log line", { pastes: [{ from: 0, to: 8 }] }), said("d", "", { images: [null] })]))
      .toEqual(["Look here", "What is this?", "log line", ""]);
    expect(shown([said("a", "x".repeat(100_000))])[0]).toHaveLength(300);
  });

  it("finds words anywhere in a message and shows the line that has them", () => {
    const turns = [said("a", "First line\nsecond with a Needle"), said("b", "No such word", {}, [notice("m", "compact")]), said("c", `${"long ".repeat(50)}needle at last`), said("d", "needle\nneedle again")];
    expect(shown(turns, " needle ")).toEqual(["second with a Needle", `…${"long ".repeat(6)}needle at last`, "needle"]);
  });

  it("is the same list while an answer is written, and another once a message comes or changes", () => {
    const before = entriesOf([said("a", "One"), said("b", "Two")]);
    expect(unlessSame(before, entriesOf([said("a", "One"), said("b", "Two", {}, [text("x", "An answer")])]))).toBe(before);
    expect(unlessSame(before, entriesOf([said("a", "One"), said("b", "Two\nand more")]))).not.toBe(before);
    expect(unlessSame(before, entriesOf([said("a", "One")]))).toHaveLength(1);
  });
});

describe("the list in the page", () => {
  let page: Page;
  beforeEach(() => void (page = openPage()));
  afterEach(() => {
    page.close();
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  const toggle = () => page.apply({ type: "outline" });
  const list = () => page.root.querySelector(".outline");
  const field = () => page.root.querySelector<HTMLInputElement>(".outline input")!;
  const rows = () => [...page.root.querySelectorAll<HTMLElement>(".outline-row")];
  const lines = () => rows().map((row) => row.querySelector(".outline-line")!.textContent);
  const active = () => page.root.querySelector('.outline-row[aria-selected="true"] .outline-line')?.textContent;
  const reading = () => page.root.querySelector(".outline-row[aria-current] .outline-line")?.textContent;
  const drawnTurns = () => [...page.root.querySelectorAll<HTMLElement>("[data-turn]")].map((t) => t.dataset.turn);
  const key = (name: string, target: Element = document.activeElement!, rest: KeyboardEventInit = {}) => {
    const event = new KeyboardEvent("keydown", { key: name, bubbles: true, cancelable: true, ...rest });
    act(() => void target.dispatchEvent(event));
    return event;
  };
  const type = (query: string) => act(() => {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, "value")!.set!.call(field(), query);
    field().dispatchEvent(new Event("input", { bubbles: true }));
  });
  const told = () => page.posted.filter((m) => m.type !== "ready");
  /** jsdom lays nothing out, so all turns would be in sight: here only the last ones are. */
  const atTheEnd = () => {
    vi.spyOn(HTMLElement.prototype, "scrollHeight", "get").mockReturnValue(100_000);
    vi.spyOn(HTMLElement.prototype, "scrollTop", "get").mockReturnValue(1e6);
  };

  /** Its end is far below, so what is being read is what stands at the top. */
  const aboveTheEnd = () => {
    vi.spyOn(HTMLElement.prototype, "scrollHeight", "get").mockReturnValue(100_000);
    vi.spyOn(HTMLElement.prototype, "scrollTop", "get").mockReturnValue(0);
  };

  it("opens for the plugin and by its button, takes the keyboard, and closes the same way", () => {
    page.reset(said("a", "One"), said("b", "Two"));
    toggle();
    expect([lines(), document.activeElement === field()]).toEqual([["One", "Two"], true]);
    toggle();
    expect(list()).toBeNull();
    act(() => page.root.querySelector<HTMLElement>(".outline-button")!.click());
    expect(list()).not.toBeNull();
    act(() => page.root.querySelector<HTMLElement>(".outline-button")!.click());
    expect(list()).toBeNull();
    expect(told()).toEqual([true, false, true, false].map((open) => ({ type: "outlining", open, back: !open })));
  });

  it("has all messages of a thread the page has drawn only the end of, and goes to one that is not drawn", () => {
    atTheEnd();
    page.reset(...many(60));
    expect(drawnTurns()).not.toContain("t20");
    toggle();
    expect(lines()).toEqual(Array.from({ length: 60 }, (_, i) => `Message ${i}`));
    const drawn: (string | undefined)[][] = [];
    const marked = vi.spyOn(HTMLElement.prototype, "animate").mockImplementation(function (this: HTMLElement) {
      drawn.push([this.closest<HTMLElement>("[data-turn]")!.dataset.turn, this.className]);
      return {} as Animation;
    });
    const wanted = vi.spyOn(HTMLElement.prototype, "scrollTop", "set");
    act(() => rows()[20].click());
    expect(drawn).toEqual([["t20", "prompt"]]);
    expect(marked).toHaveBeenCalledOnce();
    expect(wanted).toHaveBeenCalled();
    expect(list()).toBeNull();
    expect(told().at(-1)).toEqual({ type: "outlining", open: false, back: true });
  });

  it("says when the page went elsewhere, for the plugin to have it painted anew, and only then", () => {
    page.reset(...many(5));
    const jumps = () => page.posted.filter((m) => m.type === "jumped").length;
    toggle();
    key("ArrowUp");
    key("Escape");
    expect(jumps()).toBe(0);
    toggle();
    act(() => rows()[1].click());
    expect(jumps()).toBe(1);
  });

  it("marks the message being read and offers it, and the one gone to when it is opened again", () => {
    vi.spyOn(HTMLElement.prototype, "getBoundingClientRect").mockImplementation(function (this: HTMLElement) {
      const turn = this.dataset.turn;
      return turn ? new DOMRect(0, (Number(turn.slice(1)) - 2) * 100, 10, 100) : new DOMRect();
    });
    aboveTheEnd();
    page.reset(...many(5));
    toggle();
    expect([reading(), active()]).toEqual(["Message 2", "Message 2"]);
    act(() => rows()[4].click());
    toggle();
    expect([reading(), active()]).toEqual(["Message 4", "Message 4"]);
  });

  it("marks the message before a turn nobody prompted as the one being read", () => {
    aboveTheEnd();
    page.reset(said("a", "One"), said("b", "Two"), turn([text("x", "Woken")], { id: "c", prompt: null }));
    vi.spyOn(HTMLElement.prototype, "getBoundingClientRect").mockImplementation(function (this: HTMLElement) {
      return this.dataset.turn === "c" ? new DOMRect(0, 0, 10, 100) : this.dataset.turn ? new DOMRect(0, -200, 10, 10) : new DOMRect();
    });
    toggle();
    expect(reading()).toBe("Two");
  });

  it("is worked with the keys alone", () => {
    page.reset(...many(30));
    toggle();
    for (let i = 0; i < 5; i++) key("PageUp");
    expect(active()).toBe("Message 0");
    expect(key("ArrowDown").defaultPrevented).toBe(true);
    expect([active(), field().getAttribute("aria-activedescendant")]).toEqual(["Message 1", "outline-t1"]);
    key("PageDown");
    expect(active()).toBe("Message 9");
    key("ArrowUp");
    expect(active()).toBe("Message 8");
    type("message 1");
    expect([lines().length, active()]).toEqual([11, "Message 1"]);
    key("ArrowDown");
    const marked = vi.spyOn(HTMLElement.prototype, "animate");
    key("Enter");
    expect((marked.mock.contexts[0] as HTMLElement).textContent).toContain("Message 10");
    expect(list()).toBeNull();
  });

  it("says when nothing matches, and Enter then goes nowhere", () => {
    page.reset(said("a", "One"));
    toggle();
    type("zebra");
    expect([lines(), page.root.querySelector(".outline-none")!.textContent]).toEqual([[], "No matches"]);
    key("Enter");
    key("ArrowDown");
    expect(list()).not.toBeNull();
  });

  it("takes Escape before Claude's turn is interrupted, and gives the focus back", () => {
    page.reset(said("a", "One"));
    const scroller = page.root.querySelector<HTMLElement>(".scroller")!;
    scroller.focus();
    toggle();
    key("Escape");
    expect([list(), document.activeElement]).toEqual([null, scroller]);
    expect(told().some((m) => m.type === "interrupt")).toBe(false);
    key("Escape");
    expect(told().at(-1)).toEqual({ type: "interrupt" });
  });

  it("closes on a press outside and when the keyboard leaves the page, and then leaves the keyboard there", () => {
    vi.useFakeTimers();
    page.reset(said("a", "One"));
    toggle();
    act(() => void list()!.dispatchEvent(new Event("pointerdown", { bubbles: true })));
    expect(list()).not.toBeNull();
    act(() => void page.root.querySelector(".thread")!.dispatchEvent(new Event("pointerdown", { bubbles: true })));
    expect(list()).toBeNull();
    expect(told().at(-1)).toEqual({ type: "outlining", open: false, back: false });
    toggle();
    const focus = vi.spyOn(document, "hasFocus").mockReturnValue(true);
    const leave = () => act(() => {
      window.dispatchEvent(new Event("blur"));
      vi.advanceTimersByTime(1000);
    });
    // Away and back again, as whenever the plugin gives the page the keyboard.
    leave();
    expect(list()).not.toBeNull();
    focus.mockReturnValue(false);
    leave();
    expect(list()).toBeNull();
    expect(told().at(-1)).toEqual({ type: "outlining", open: false, back: false });
  });

  it("stays open and as it is while an answer is written, moves nothing, and takes in a new message", () => {
    page.reset(said("a", "One"), said("b", "Two"));
    toggle();
    key("ArrowUp");
    const was = rows();
    const scrolls = vi.spyOn(HTMLElement.prototype, "scrollTop", "set");
    page.apply({ type: "turn", turn: { ...said("c", "Three"), state: "working", ended: null, items: [text("x", "A", true)] } });
    for (let i = 0; i < 100; i++) page.apply({ type: "delta", turn: "c", item: "x", text: " word" });
    expect([lines(), active(), document.activeElement === field()]).toEqual([["One", "Two", "Three"], "One", true]);
    expect(rows().slice(0, 2)).toEqual(was);
    expect(scrolls).not.toHaveBeenCalled();
  });

  it("follows the end again after closing when it did before", () => {
    page.reset(said("a", "One"));
    toggle();
    const scrolls = vi.spyOn(HTMLElement.prototype, "scrollTop", "set");
    page.apply({ type: "turn", turn: said("b", "Two") });
    expect(scrolls).not.toHaveBeenCalled();
    key("Escape");
    expect(scrolls).toHaveBeenCalled();
  });

  it("no longer has the messages a rewind took back", () => {
    page.reset(...many(4));
    toggle();
    page.apply({ type: "reset", turns: many(2), dark: false, look: PLAIN_LOOK });
    expect(list()).toBeNull();
    expect(told().at(-1)).toEqual({ type: "outlining", open: false, back: false });
    toggle();
    expect(lines()).toEqual(["Message 0", "Message 1"]);
  });

  it("takes the place of the search, and the search its", () => {
    page.reset(said("a", "One"));
    page.apply({ type: "find", step: 0 });
    toggle();
    expect([page.root.querySelector(".find"), document.activeElement]).toEqual([null, field()]);
    page.apply({ type: "find", step: 0 });
    expect(list()).toBeNull();
    expect((document.activeElement as HTMLInputElement).placeholder).toBe("Find in the conversation");
    // The plugin hears of the new one first, else it would take the keyboard away from the page in between.
    expect(told().filter((m) => m.type !== "jumped")).toEqual([
      { type: "finding", open: true },
      { type: "outlining", open: true, back: false }, { type: "finding", open: false },
      { type: "finding", open: true }, { type: "outlining", open: false, back: false },
    ]);
    // Neither is open any more once this one closes, so the page follows its end again.
    key("Escape");
    const scrolls = vi.spyOn(HTMLElement.prototype, "scrollTop", "set");
    page.apply({ type: "turn", turn: said("b", "Two") });
    expect(scrolls).toHaveBeenCalled();
  });

  it.each([1, -1] as const)("closes for the search that a step (%i) opens too", (step) => {
    page.reset(said("a", "One"));
    toggle();
    page.apply({ type: "find", step });
    expect([list(), page.root.querySelector(".find") === null]).toEqual([null, false]);
    key("Escape");
    expect(page.root.querySelector(".find")).toBeNull();
    expect(told().some((m) => m.type === "interrupt")).toBe(false);
  });

  it("marks images and pasted text, and writes nothing of a message as HTML nor copies any", () => {
    page.reset(said("a", "<img src=x onerror=alert(1)>", { images: [null, null] }), said("b", "pasted", { pastes: [{ from: 0, to: 6 }] }), said("c", "", { images: [null] }), said("d", "plain"));
    toggle();
    expect(rows().map((row) => [...row.querySelectorAll<HTMLElement>(".outline-mark")].map((mark) => mark.title))).toEqual([["2 images"], ["Pasted text"], ["1 image"], []]);
    expect([lines()[0], lines()[2], page.root.querySelector("img")]).toEqual(["<img src=x onerror=alert(1)>", "1 image", null]);
    key("a", field(), { ctrlKey: true });
    act(() => rows()[0].click());
    expect(told().some((m) => m.type === "copy")).toBe(false);
  });

  it("is not offered where the user wrote nothing", () => {
    page.reset(turn([text("x", "Woken")], { prompt: null }));
    expect(page.root.querySelector(".outline-button")).toBeNull();
    toggle();
    expect(page.root.querySelector(".outline-none")!.textContent).toBe("No messages yet");
  });
});
