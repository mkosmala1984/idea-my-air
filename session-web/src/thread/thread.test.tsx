import { act } from "react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { openPage, text, TIME, tool, turn, type Page } from "../testing";
import type { Turn } from "../protocol";
import { sampleTurns } from "../sample";
import { PLAIN_LOOK } from "../store";
import { rowsOf } from "./DiffView";
import { parts, rangeAt, widened } from "./window";
import { clock, duration } from "./work";

let page: Page;
beforeEach(() => void (page = openPage()));
afterEach(() => {
  page.close();
  vi.useRealTimers();
});

const PATCH = { file: "E:/x/Scanner.kt", hunks: [{ oldStart: 7, newStart: 7, lines: [" a", "-b", "+c", "+d"] }] };
const work = () => page.root.querySelector<HTMLElement>(".work .fold")!;

describe("the actions at a message", () => {
  const action = (name: RegExp, message = 0) => [...page.root.querySelectorAll(".prompt")[message].querySelectorAll<HTMLElement>(".prompt-action")].find((b) => name.test(b.getAttribute("aria-label")!))!;
  const free = { type: "points", rewind: null, newSession: null, compacted: null } as const;
  const asked = () => page.posted.filter((m) => m.type !== "ready");

  it("ask the plugin for their turn", () => {
    page.reset(turn([]), turn([], { id: "u" }));
    page.apply(free);
    act(() => action(/^Rewind to here$/, 1).click());
    act(() => action(/^New session from here$/).click());
    expect(asked()).toEqual([{ type: "rewind", turn: "u" }, { type: "newSession", turn: "t", x: 0, y: 0 }]);
  });

  it("say why they are off, and then ask for nothing", () => {
    page.reset(turn([]), turn([], { id: "u" }));
    page.apply({ ...free, newSession: "Claude is still starting", compacted: "t" });
    expect(action(/^Rewind/).getAttribute("aria-label")).toMatch(/not possible: The conversation was compacted/);
    expect(action(/^Rewind/, 1).getAttribute("aria-disabled")).toBe("false");
    act(() => action(/^Rewind/).click());
    act(() => action(/^New session/, 1).click());
    expect(action(/^New session/, 1).dataset.tip).toBe("Claude is still starting");
    expect(asked()).toEqual([]);
  });

  it("stay as they are through another thread, and a turn nobody prompted has none", () => {
    page.apply(free);
    page.reset(turn([text("a", "Woken.")], { prompt: null }), turn([], { id: "u" }));
    expect(page.root.querySelectorAll(".prompt-action")).toHaveLength(2);
    expect(action(/^Rewind/).getAttribute("aria-disabled")).toBe("false");
  });

  it("are in the menu of the message, at the pointer", () => {
    page.reset(turn([]));
    const event = new MouseEvent("contextmenu", { bubbles: true, cancelable: true, clientX: 12, clientY: 34 });
    act(() => void page.root.querySelector(".prompt-text")!.dispatchEvent(event));
    expect(event.defaultPrevented).toBe(true);
    expect(asked()).toEqual([{ type: "promptMenu", turn: "t", x: 12, y: 34 }]);
  });
});

describe("a turn's tool work", () => {
  const tools = [tool("1", "Read"), tool("2", "Read"), tool("3", "Bash"), tool("4", "mcp__x__y"), tool("5", "Bash", { state: "denied" })];

  it("is one line that says what was done and for how long", () => {
    page.reset(turn([text("a", "First."), tools[0], text("b", "Then."), ...tools.slice(1)]));
    expect(page.root.querySelectorAll(".work")).toHaveLength(1);
    expect(work().textContent).toBe("Worked 48 s: 2 reads, 2 commands, 1 other tool call, 1 denied");
    expect(page.root.textContent).not.toContain("result of 1");
  });

  it("opens to its steps, and a step to its input and result", () => {
    page.reset(turn(tools));
    act(() => work().click());
    expect(page.root.querySelectorAll(".steps .step")).toHaveLength(5);
    page.click(/Read 1/);
    expect(page.root.querySelector(".steps")!.textContent).toContain("result of 1");
    expect(page.root.querySelector(".step.denied")!.textContent).toContain("denied");
  });

  it("stays open while the turn goes on", () => {
    page.reset(turn([tools[0]], { state: "working", ended: null }));
    act(() => work().click());
    page.click(/Read 1/);
    page.apply({ type: "turn", turn: turn([...tools, text("z", "End")]) });
    expect(page.root.querySelectorAll(".steps .step")).toHaveLength(5);
    expect(page.root.textContent).toContain("result of 1");
  });

  it("counts the time and names what runs now while the turn works", () => {
    vi.useFakeTimers({ now: Date.parse(TIME) + 21_000 });
    page.reset(turn([tools[0], tool("9", "Edit", { state: "running", summary: "Scanner.kt", result: null })], { state: "working", ended: null }));
    expect(work().textContent).toBe("Working for 21 s: 1 read, 1 edit");
    expect(page.root.querySelector(".now")!.textContent).toBe("Editing Scanner.kt");
    act(() => vi.advanceTimersByTime(3000));
    expect(work().textContent).toContain("Working for 24 s");
  });

  it("keeps failed and denied steps in the fold, closed, marked and in their order", () => {
    const patch = { file: "a.kt", hunks: [{ oldStart: 1, newStart: 1, lines: ["+a"] }] };
    page.reset(turn([tool("1", "Bash", { state: "error", result: "Exit code 1", truncated: true }), tool("2", "Read"), tool("3", "Edit", { state: "error", patch }), tool("4", "Bash", { state: "denied" })]));
    expect(page.root.querySelector(".step, .fig")).toBeNull();
    expect(page.root.textContent).not.toContain("Exit code 1");
    expect(work().textContent).toContain("2 failed, 1 denied");
    act(() => work().click());
    expect([...page.root.querySelectorAll(".step")].map((s) => s.querySelector(".mark")?.textContent ?? "")).toEqual(["failed", "", "failed", "denied"]);
    expect(page.root.textContent).not.toContain("Exit code 1");
    page.click(/Bash 1/);
    expect(page.root.textContent).toContain("Exit code 1");
    expect(page.root.textContent).toContain("Cut");
  });

  it("asks for a step's file at the line it was read from", () => {
    page.reset(turn([tool("1", "Read", { input: { file_path: "E:/x/a.kt", offset: 30 } })]));
    act(() => work().click());
    page.click(/Read 1/);
    page.click("Open file");
    expect(page.posted.at(-1)).toEqual({ type: "openFile", path: "E:/x/a.kt", line: 30 });
  });
});

describe("an edit", () => {
  it("is a diff in the thread that opens in the IDE", () => {
    page.reset(turn([tool("e", "Edit", { patch: PATCH })]));
    expect(page.root.querySelector(".fig-head")!.textContent).toContain("Scanner.kt+2−1");
    page.click("Open diff");
    expect(page.posted.at(-1)).toEqual({ type: "openDiff", turn: "t", item: "e" });
  });

  it("numbers a removed line as in the old file and the others as in the new one", () => {
    expect(rowsOf(PATCH).map((row) => [row!.sign, row!.number])).toEqual([[" ", 7], ["-", 8], ["+", 8], ["+", 9]]);
  });

  it("shows no diff when it was denied", () => {
    page.reset(turn([tool("e", "Edit", { patch: PATCH, state: "denied" })]));
    expect(page.root.querySelector(".diff")).toBeNull();
  });
});

describe("a turn", () => {
  it("says how it ended when it did not end well", () => {
    page.reset(turn([], { id: "a", state: "interrupted" }), turn([], { id: "b", state: "failed" }), turn([], { id: "c" }));
    expect([...page.root.querySelectorAll(".ending > span")].map((e) => e.textContent)).toEqual(["Interrupted after 48 s", "Failed after 48 s"]);
  });

  it("shows its prompt as plain text with its images, and none when there was none", () => {
    page.reset(turn([], { id: "a", prompt: { text: "**x** <b>", images: [null, null], time: TIME, pastes: [] } }), turn([], { id: "b", prompt: null }));
    expect(page.root.querySelectorAll(".prompt")).toHaveLength(1);
    expect(page.root.querySelector(".prompt-text")!.innerHTML).toBe("**x** &lt;b&gt;");
    expect(page.root.querySelector(".prompt-meta")!.textContent).toContain("2 images");
    expect(page.root.querySelector(".prompt-meta + .prompt-text")).not.toBeNull();
  });

  describe("the images of its prompt", () => {
    const prompt = (text: string, images: (number | null)[], pastes: { from: number; to: number }[] = []) => page.reset(turn([], { prompt: { text, images, time: TIME, pastes } }));
    const marks = () => [...page.root.querySelectorAll<HTMLElement>(".image-mark")];
    const counts = () => [...page.root.querySelectorAll<HTMLButtonElement>(".prompt-meta button:not(.prompt-action)")];

    it.each([false, true])("open from their marks by mouse and keyboard, in the order claude numbered them (Markdown: %s)", (promptMarkdown) => {
      page.apply({ type: "theme", dark: false, look: { ...PLAIN_LOOK, promptMarkdown } });
      prompt("see [Image #4], **not** [Image #3] or [Image #9]", [3, 4]);
      page.apply({ type: "theme", dark: false, look: { ...PLAIN_LOOK, promptMarkdown } });
      expect(marks().map((mark) => mark.textContent)).toEqual(["[Image #4]", "[Image #3]"]);
      expect(marks()[0].getAttribute("aria-label")).toBe("Open Image #4");
      act(() => marks()[0].click());
      expect(page.posted.at(-1)).toEqual({ type: "openImage", turn: "t", item: null, index: 1 });
      act(() => void marks()[1].dispatchEvent(new KeyboardEvent("keydown", { key: "Enter", bubbles: true })));
      expect(page.posted.at(-1)).toEqual({ type: "openImage", turn: "t", item: null, index: 0 });
      expect(page.root.querySelector(".prompt-text")!.textContent).toContain("or [Image #9]");
    });

    it("are not guessed from a mark that is pasted, typed by hand or in an answer", () => {
      prompt("[Image #1]", [null]);
      expect(marks()).toEqual([]);
      prompt("log\n[Image #1]", [1], [{ from: 4, to: 14 }]);
      expect(marks()).toEqual([]);
      page.reset(turn([text("a", "See [Image #1]")], { prompt: { text: "x", images: [1], time: TIME, pastes: [] } }));
      expect(marks()).toEqual([]);
    });

    it("open from their count, which gives several a number each", () => {
      prompt("x", [null]);
      expect(counts().map((button) => button.textContent)).toEqual(["1 image"]);
      act(() => counts()[0].click());
      expect(page.posted.at(-1)).toEqual({ type: "openImage", turn: "t", item: null, index: 0 });
      prompt("x", [null, 5]);
      expect(counts().map((button) => button.textContent)).toEqual(["2 images"]);
      act(() => counts()[0].click());
      expect(counts().map((button) => button.getAttribute("aria-label") ?? button.textContent)).toEqual(["Open image 1 of 2", "Open image 2 of 2", "2 images"]);
      act(() => counts()[1].click());
      expect(page.posted.at(-1)).toEqual({ type: "openImage", turn: "t", item: null, index: 1 });
      prompt("x", [4, 5]);
      act(() => counts()[0].click());
      expect(counts().map((button) => button.textContent)).toEqual(["#4", "#5", "2 images"]);
    });
  });

  describe("the images of a tool's result", () => {
    const shots = tool("a", "mcp__x__shot", { result: "Before [image]\n[image]\nAfter\n[image]", images: [15, 29] });
    const links = () => [...page.root.querySelectorAll<HTMLElement>(".step-body .image-mark")];
    const counts = () => [...page.root.querySelectorAll<HTMLButtonElement>(".step-images button")];
    const openWork = () => act(() => page.root.querySelector<HTMLElement>(".work .fold")!.click());
    const openStep = () => act(() => page.root.querySelector<HTMLElement>(".step .fold")!.click());

    it("are links in their places among its text, each for its own image, and leave the text as it was", () => {
      page.reset(turn([shots]));
      openWork();
      openStep();
      const result = page.root.querySelector(".result")!;
      expect(result.textContent).toBe(shots.result);
      expect([...result.childNodes].map((node) => (node instanceof HTMLElement ? node.getAttribute("aria-label") : node.textContent))).toEqual(["Before [image]\n", "Open image 1 of 2", "\nAfter\n", "Open image 2 of 2"]);
      act(() => links()[1].click());
      expect(page.posted.at(-1)).toEqual({ type: "openImage", turn: "t", item: "a", index: 1 });
      act(() => void links()[0].dispatchEvent(new KeyboardEvent("keydown", { key: "Enter", bubbles: true })));
      expect(page.posted.at(-1)).toEqual({ type: "openImage", turn: "t", item: "a", index: 0 });
    });

    it("are counted at the folded step and open from there, which leaves it folded", () => {
      page.reset(turn([shots, tool("b", "Read", { result: "[image]", images: [0] }), tool("c", "Bash", { result: "[image]" })], { prompt: { text: "x", images: [null], time: TIME, pastes: [] } }));
      openWork();
      expect(counts().map((button) => button.textContent)).toEqual(["2 images", "1 image"]);
      act(() => counts()[1].click());
      expect(page.posted.at(-1)).toEqual({ type: "openImage", turn: "t", item: "b", index: 0 });
      act(() => counts()[0].click());
      expect(counts().map((button) => button.getAttribute("aria-label") ?? button.textContent)).toEqual(["Open image 1 of 2", "Open image 2 of 2", "2 images", "Open the image of this result"]);
      act(() => counts()[1].click());
      expect(page.posted.at(-1)).toEqual({ type: "openImage", turn: "t", item: "a", index: 1 });
      expect(page.root.querySelector(".step-body")).toBeNull();
    });

    it("whose place was cut off are links behind the cut", () => {
      page.reset(turn([tool("a", "Read", { result: "[image]\nlong", truncated: true, images: [0, null] })]));
      openWork();
      openStep();
      expect(links().map((link) => [link.getAttribute("aria-label"), link.closest(".result") !== null])).toEqual([["Open image 1 of 2", true], ["Open image 2 of 2", false]]);
    });

    it("are hidden with claude's work", () => {
      page.reset(turn([shots, text("t", "Done")]));
      page.apply({ type: "theme", dark: false, look: { ...PLAIN_LOOK, showWork: false } });
      expect(counts()).toEqual([]);
    });
  });

  it("looks the same watched to its end as read back", () => {
    const whole = sampleTurns()[0];
    const answer = whole.items.at(-1)!;
    if (answer.kind !== "text") throw new Error("the sample's last item is its answer");
    page.reset(whole);
    const read = page.root.querySelector(".thread")!.innerHTML;
    page.reset({ ...whole, state: "working", ended: null, items: [...whole.items.slice(0, -1), { ...answer, markdown: "", streaming: true }] });
    for (let i = 0; i < answer.markdown.length; i += 11) page.apply({ type: "delta", turn: whole.id, item: answer.id, text: answer.markdown.slice(i, i + 11) });
    page.apply({ type: "turn", turn: whole });
    expect(page.root.querySelector(".thread")!.innerHTML).toBe(read);
  });

  it("tells a screen reader that it started and ended", () => {
    page.reset();
    page.apply({ type: "turn", turn: turn([], { state: "working", ended: null }) });
    page.apply({ type: "turn", turn: turn([]) });
    expect(page.root.querySelector("[role=status]")!.textContent).toBe("Claude has finished");
  });
});

it("follows the theme and font size it is given", () => {
  page.reset();
  page.apply({ type: "theme", dark: true, look: { ...PLAIN_LOOK, fontSize: 17 } });
  expect(document.documentElement.dataset.theme).toBe("dark");
  expect(document.documentElement.style.fontSize).toBe("17px");
});

describe("the look the user set", () => {
  const root = document.documentElement;

  it("goes into the page, and back to the page's own when it is taken away", () => {
    page.reset(turn([]));
    page.apply({ type: "theme", dark: false, look: { ...PLAIN_LOOK, fontFamily: "Georgia", textColor: "#112233", promptColor: "#ffeecc", promptStyle: "bubble", promptBold: true, width: null } });
    expect(root.style.getPropertyValue("--family")).toMatch(/^"Georgia", /);
    expect(["--ink", "--prompt-ground", "--width"].map((name) => root.style.getPropertyValue(name))).toEqual(["#112233", "#ffeecc", "100vw"]);
    expect(root.dataset).toMatchObject({ prompt: "bubble", promptWeight: "bold", promptGround: "own" });
    page.apply({ type: "theme", dark: false, look: PLAIN_LOOK });
    expect(["--family", "--ink", "--prompt-ground", "--width"].map((name) => root.style.getPropertyValue(name))).toEqual(["", "", "", "812px"]);
    expect(root.dataset).toMatchObject({ prompt: "block", promptWeight: "normal", promptGround: "theme" });
  });

  it("shows a prompt as Markdown when asked to, with no HTML of its own", () => {
    page.reset(turn([], { prompt: { text: "**x** <b>y</b>\nnext", images: [], time: TIME, pastes: [] } }));
    page.apply({ type: "theme", dark: false, look: { ...PLAIN_LOOK, promptMarkdown: true } });
    const prompt = page.root.querySelector(".prompt-text")!;
    expect(prompt.querySelector("strong")!.textContent).toBe("x");
    expect(prompt.querySelector("b")).toBeNull();
    expect(prompt.textContent).toBe("x <b>y</b>\nnext");
  });
});

it("keeps selected text selected while the answer grows", () => {
  page.reset(turn([text("a", "Some words here", true)], { state: "working", ended: null }));
  const node = page.root.querySelector(".md p")!.firstChild!;
  getSelection()!.setBaseAndExtent(node, 5, node, 10);
  page.apply({ type: "delta", turn: "t", item: "a", text: " and more" });
  expect(page.root.querySelector(".md p")!.textContent).toBe("Some words here and more");
  expect(getSelection()!.toString()).toBe("words");
});

describe("the turns in the page", () => {
  const heights = [100, 200, 300, 400, 500];

  it("are those the viewport touches", () => {
    expect(rangeAt(heights, 0, 50)).toEqual({ first: 0, last: 0 });
    expect(rangeAt(heights, 100, 601)).toEqual({ first: 1, last: 3 });
    expect(rangeAt(heights, 5000, 6000)).toEqual({ first: 4, last: 4 });
    expect(rangeAt([], 0, 100)).toEqual({ first: -1, last: -1 });
  });

  it("keep the room of the ones left out", () => {
    expect(parts(heights, [{ first: 1, last: 1 }, { first: 4, last: 4 }])).toEqual([{ gap: 100, after: -1 }, { turn: 1 }, { gap: 700, after: 1 }, { turn: 4 }]);
  });
});

describe("claude's work, when the user hid it", () => {
  const PATCH_DONE = { patch: { file: "a", hunks: [{ oldStart: 1, newStart: 1, lines: ["+a"] }] } };
  const notice = (level: "wake" | "task" | "error", text: string, short: string | null = null) => ({ kind: "notice" as const, id: `n ${text}`, level, text, short });
  const show = (showWork: boolean) => page.apply({ type: "theme", dark: false, look: { ...PLAIN_LOOK, showWork } });
  const turns = () => [...page.root.querySelectorAll<HTMLElement>("[data-turn]")].map((t) => `${t.dataset.turn} ${t.getAttribute("aria-posinset")}/${t.getAttribute("aria-setsize")}`);
  const only = (id: string, items: Turn["items"], rest: Partial<Turn> = {}) => turn(items, { id, prompt: null, ...rest });

  it("leaves the messages, texts, edits, errors and other notices, and comes back as it was", () => {
    page.reset(
      turn([text("a", "First."), tool("1", "Bash"), tool("2", "Edit", PATCH_DONE), text("b", "Last.")]),
      only("task", [notice("task", "Background task finished: x"), tool("3", "Bash", { state: "error" })]),
      only("told", [notice("task", "Background task finished: y"), tool("4", "Bash"), text("c", "It works.")]),
      only("peer", [notice("wake", "Message from session \"z\""), tool("5", "Bash")]),
      only("failed", [tool("6", "Bash"), notice("error", "API error")], { state: "failed" }),
      only("stopped", [tool("7", "Bash")], { state: "interrupted" }),
      only("tools", [tool("8", "Bash")]),
    );
    const before = page.root.querySelector(".thread")!.innerHTML;
    expect(turns()).toHaveLength(7);
    show(false);
    expect(turns()).toEqual(["t 1/5", "told 2/5", "peer 3/5", "failed 4/5", "stopped 5/5"]);
    expect(page.root.querySelector(".work")).toBeNull();
    const shown = page.root.querySelector(".thread")!.textContent!;
    for (const words of ["First.", "Last.", "It works.", "Message from session", "API error", "Failed", "Interrupted"]) expect(shown).toContain(words);
    for (const words of ["Worked", "Background task", "command"]) expect(shown).not.toContain(words);
    expect(page.root.querySelectorAll(".fig")).toHaveLength(1);
    show(true);
    expect(page.root.querySelector(".thread")!.innerHTML).toBe(before);
  });

  it("says that claude works, for how long and with what kind of thing, and no command", () => {
    vi.useFakeTimers({ now: Date.parse(TIME) + 12_000 });
    show(false);
    const running = tool("9", "Bash", { state: "running", summary: "secret.sh", result: null });
    page.apply({ type: "turn", turn: only("t", [notice("task", "Background task finished: secret"), running], { state: "working", ended: null }) });
    expect(page.root.querySelector(".thread")!.textContent).toBe("Working for 12 s · Running a command");
    page.apply({ type: "turn", turn: only("t", [running, { ...running, id: "10", name: "mcp__x__secret" }], { state: "working", ended: null }) });
    expect(page.root.querySelector(".thread")!.textContent).toBe("Working for 12 s · Using a tool");
    page.apply({ type: "turn", turn: only("t", [tool("9", "Bash")]) });
    expect(page.root.querySelector(".thread")!.textContent).toBe("");
  });

  it("puts the time of an answer on its last text, and below the message of a turn without any", () => {
    show(false);
    page.apply({ type: "turn", turn: turn([text("a", "One"), tool("1", "Bash")]) });
    expect(page.root.querySelectorAll(".given")).toHaveLength(1);
    expect(page.root.querySelector(".md p > .given")).not.toBeNull();
    page.apply({ type: "turn", turn: turn([tool("1", "Bash")]) });
    expect(page.root.querySelector(".prompt + .given")).not.toBeNull();
  });
});

it("names a finished command in short until opened", () => {
  page.reset(turn([{ kind: "notice", id: "w", level: "task", text: "Background task finished: cd a && ./gradlew test", short: "Background task finished: ./gradlew test" }], { prompt: null }));
  const line = page.button(/^Background task/);
  expect([line.textContent, line.title]).toEqual(["Background task finished: ./gradlew test", "Background task finished: cd a && ./gradlew test"]);
  act(() => line.click());
  expect(line.textContent).toBe(line.title);
});

describe("the time of an answer", () => {
  const PLACES: [string, Turn, string][] = [
    ["a paragraph", turn([text("a", "One\n\nTwo")]), "p:last-of-type > .given"],
    ["a list, in its last point", turn([text("a", "- a\n- b\n  - c")]), "li li > span > .given"],
    ["a code block", turn([text("a", "One\n\n```\nx\n```")]), ".md > .fig + .given"],
    ["tool work alone", turn([tool("1", "Bash")]), ".work .fold + .given"],
    ["tool work after the last text", turn([text("a", "One"), tool("1", "Bash")]), ".work .fold + .given"],
    ["an edit after the last text", turn([text("a", "One"), tool("1", "Edit", { patch: { file: "a", hunks: [{ oldStart: 1, newStart: 1, lines: ["+a"] }] } })]), ".turn > .fig + .given"],
    ["an interruption", turn([text("a", "One")], { state: "interrupted" }), ".ending > .given"],
  ];
  it.each(PLACES)("stands once, at the end of %s", (_name, one, place) => {
    page.reset(one);
    expect(page.root.querySelectorAll(".given").length).toBe(1);
    expect(page.root.querySelector(place)).not.toBeNull();
  });

  it("comes when the turn ends and tells a screen reader what it is", () => {
    page.reset(turn([text("a", "One", true)], { state: "working", ended: null }));
    expect(page.root.querySelector(".given")).toBeNull();
    page.apply({ type: "turn", turn: turn([text("a", "One")], { state: "working", ended: null }) });
    expect(page.root.querySelector(".given")).toBeNull();
    page.apply({ type: "turn", turn: turn([text("a", "One")]) });
    const given = page.root.querySelector<HTMLTimeElement>("time.given")!;
    expect(given.textContent).toBe(`Answered ${clock("2026-12-24T14:00:48.000Z")}`);
    expect(given.dateTime).toBe("2026-12-24T14:00:48.000Z");
    expect(given.title).toMatch(/^Answered 24 December 2026, \d\d:00:48, after 48 s$/);
  });
});

it("writes times and durations for people", () => {
  expect([400, 48_000, 60_000, 185_000, 4_320_000, 7_200_000].map(duration)).toEqual(["0 s", "48 s", "1 min", "3 min 5 s", "1 h 12 min", "2 h"]);
  const noon = new Date(2026, 11, 24, 12, 5);
  expect(clock(noon.toISOString(), new Date(2026, 11, 24, 20))).toBe("12:05");
  expect(clock(noon.toISOString(), new Date(2026, 11, 25))).toBe("24 Dec, 12:05");
});

describe("measuring what is drawn", () => {
  it("draws at least twice as many turns each time it needs more, so it takes few rounds in a thread of any length", () => {
    let range = { first: 99_999, last: 99_999 };
    let rounds = 0;
    // Each round shows only the one before to be in sight as well.
    for (; range.first > 0; rounds++) range = widened(range, { first: range.first - 1, last: 99_999 }, 100_000);
    expect(rounds).toBeLessThan(20);
    expect(widened({ first: 4, last: 6 }, { first: 5, last: 5 }, 10)).toEqual({ first: 4, last: 6 });
    expect(widened({ first: 4, last: 6 }, { first: 6, last: 7 }, 10)).toEqual({ first: 4, last: 9 });
  });

  // jsdom lays nothing out: every turn is 300 high here and takes [extra] more in the thread than that.
  for (const extra of [0, 12, 200, -40]) it(`ends for turns that take ${extra} more room drawn than as a gap`, () => {
    const proto = HTMLElement.prototype;
    let viewport = 1000;
    const tops = new WeakMap<Element, number>();
    const total = (el: Element) => [...el.querySelectorAll<HTMLElement>("[data-gap]")].reduce((sum, gap) => sum + parseFloat(gap.style.height), 0) + el.querySelectorAll("[data-turn]").length * (300 + extra);
    vi.spyOn(proto, "clientHeight", "get").mockImplementation(() => viewport);
    vi.spyOn(proto, "scrollHeight", "get").mockImplementation(function (this: HTMLElement) { return Math.max(viewport, total(this)); });
    vi.spyOn(proto, "scrollTop", "get").mockImplementation(function (this: HTMLElement) { return Math.min(tops.get(this) ?? 0, this.scrollHeight - viewport); });
    vi.spyOn(proto, "scrollTop", "set").mockImplementation(function (this: HTMLElement, y: number) { tops.set(this, Math.max(0, Math.min(y, this.scrollHeight - viewport))); });
    vi.spyOn(proto, "getBoundingClientRect").mockImplementation(function (this: HTMLElement) { return new DOMRect(0, 0, 800, this.dataset.turn ? 300 : 0); });
    try {
      for (viewport = 700; viewport < 1100; viewport += 9) {
        page.reset(...Array.from({ length: 60 }, (_, i) => turn([text("a", "An answer")], { id: `t${i}`, prompt: null })));
        expect(page.root.querySelectorAll("[data-turn]").length).toBeGreaterThan(3);
      }
    } finally {
      vi.restoreAllMocks();
    }
  });
});
