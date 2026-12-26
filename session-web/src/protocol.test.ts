import { describe, expect, it } from "vitest";
import { installBridge } from "./bridge";
import { checkMessage, type PageMessage, type PluginMessage } from "./protocol";
import { sampleTurns, streamTurn } from "./sample";
import { NO_POINTS, PLAIN_LOOK, reduce, type Thread, type ThreadMessage } from "./store";
import { text, TIME, tool, turn } from "./testing";

const EMPTY: Thread = { epoch: 0, turns: [], dark: false, look: PLAIN_LOOK, points: NO_POINTS };
const parse = (value: unknown) => checkMessage(JSON.parse(JSON.stringify(value)));

describe("what the plugin sends", () => {
  it("is taken when it is as the contract says", () => {
    expect(() => parse({ type: "reset", turns: sampleTurns(), dark: true, look: PLAIN_LOOK })).not.toThrow();
    expect(() => parse({ type: "theme", dark: true, look: PLAIN_LOOK })).not.toThrow();
    expect(() => parse({ type: "points", rewind: "why", newSession: null, compacted: null })).not.toThrow();
  });

  const whole = turn([tool("a", "Read")]);
  it.each<[string, unknown, RegExp]>([
    ["an unknown type", { type: "clear" }, /unknown type "clear"/],
    ["an inherited name as type", { type: "toString" }, /unknown type/],
    ["an unknown field", { type: "theme", dark: true, look: PLAIN_LOOK, zoom: 2 }, /unknown field zoom/],
    ["a missing field", { type: "theme", dark: true }, /no field look/],
    ["a look without its size", { type: "theme", dark: true, look: { ...PLAIN_LOOK, fontSize: undefined } }, /no field fontSize/],
    ["a font that would end its style", { type: "theme", dark: true, look: { ...PLAIN_LOOK, fontFamily: 'x"; } body { display: none' } }, /fontFamily is not allowed/],
    ["a code font that would end its style", { type: "theme", dark: true, look: { ...PLAIN_LOOK, codeFamily: 'x", y' } }, /codeFamily is not allowed/],
    ["a code color that is a name", { type: "theme", dark: true, look: { ...PLAIN_LOOK, codeColor: "red" } }, /codeColor is not allowed/],
    ["a color that is more than one", { type: "theme", dark: true, look: { ...PLAIN_LOOK, textColor: "url(https://x.dev)" } }, /textColor is not allowed/],
    ["a color of a message that is a name", { type: "theme", dark: true, look: { ...PLAIN_LOOK, promptColor: "red" } }, /promptColor is not allowed/],
    ["a size that is a string", { type: "theme", dark: true, look: { ...PLAIN_LOOK, fontSize: "14px" } }, /fontSize is not a number/],
    ["a look that does not say whether claude's work shows", { type: "theme", dark: true, look: { ...PLAIN_LOOK, showWork: undefined } }, /no field showWork/],
    ["a look that does not say whether to copy", { type: "theme", dark: true, look: { ...PLAIN_LOOK, copySelection: null } }, /copySelection is not a boolean/],
    ["a paste that ends behind the text", { type: "turn", turn: { ...turn([]), prompt: { text: "ab", images: [], time: TIME, pastes: [{ from: 1, to: 3 }] } } }, /pastes\[0\]\.to is not a number from 1 to 2/],
    ["a width of nothing", { type: "theme", dark: true, look: { ...PLAIN_LOOK, width: 0 } }, /width is not a number/],
    ["an unknown style of messages", { type: "theme", dark: true, look: { ...PLAIN_LOOK, promptStyle: "card" } }, /promptStyle is unknown/],
    ["points without the last compacted turn", { type: "points", rewind: null, newSession: null }, /no field compacted/],
    ["a reason that is none", { type: "points", rewind: false, newSession: null, compacted: null }, /points\.rewind is not a string/],
    ["an unknown field of a turn", { type: "turn", turn: { ...whole, model: "opus" } }, /unknown field model/],
    ["an unknown item kind", { type: "turn", turn: { ...whole, items: [{ kind: "image", id: "x" }] } }, /unknown kind "image"/],
    ["an unknown tool state", { type: "turn", turn: turn([{ ...tool("a", "Read"), state: "queued" as never }]) }, /state is unknown/],
    ["an image where the result has none", { type: "turn", turn: turn([tool("a", "Read", { result: "x[image]", images: [0] })]) }, /images\[0\] is not the place of an image/],
    ["two images in one place", { type: "turn", turn: turn([tool("a", "Read", { result: "[image]", images: [0, 0] })]) }, /images\[1\] is not the place of an image/],
    ["a time that is none", { type: "turn", turn: { ...whole, started: "just now" } }, /not an ISO-8601 time/],
    ["an input that is a string", { type: "turn", turn: turn([{ ...tool("a", "Read"), input: "{}" as never }]) }, /input is not an object/],
    ["an item id used twice", { type: "turn", turn: turn([tool("a", "Read"), tool("a", "Read")]) }, /an id twice/],
    ["a diff line without its sign", { type: "turn", turn: turn([tool("a", "Edit", { patch: { file: "a", hunks: [{ oldStart: 1, newStart: 1, lines: ["x"] }] } })]) }, /without its sign/],
  ])("throws on %s", (_name, message, error) => expect(() => parse(message)).toThrow(error));
});

describe("the thread", () => {
  it("adds a turn, replaces the one of the same id and appends deltas to its text", () => {
    let thread = reduce(EMPTY, { type: "turn", turn: turn([]) });
    thread = reduce(thread, { type: "turn", turn: turn([text("a", "Hel", true)], { state: "working", ended: null }) });
    thread = reduce(thread, { type: "delta", turn: "t", item: "a", text: "lo" });
    expect(thread.turns).toHaveLength(1);
    expect(thread.turns[0].items[0]).toMatchObject({ markdown: "Hello" });
  });

  it("throws on a delta for what is not there or no longer streams", () => {
    const thread = reduce(EMPTY, { type: "turn", turn: turn([text("a", "done")]) });
    expect(() => reduce(thread, { type: "delta", turn: "x", item: "a", text: "" })).toThrow(/unknown turn/);
    expect(() => reduce(thread, { type: "delta", turn: "t", item: "x", text: "" })).toThrow(/unknown item/);
    expect(() => reduce(thread, { type: "delta", turn: "t", item: "a", text: "" })).toThrow(/not a streaming text/);
  });

  it("follows the sample's stream to its end", async () => {
    let thread = EMPTY;
    const send = (message: PluginMessage) => void (thread = reduce(thread, parse(message) as ThreadMessage));
    await streamTurn(send, "live", 0);
    expect(thread.turns[0]).toMatchObject({ state: "done" });
    expect(thread.turns[0].items.map((i) => i.id)).toEqual(["s1", "s2", "s3", "s4"]);
  });
});

describe("the bridge", () => {
  const page = () => {
    const win = new EventTarget() as unknown as Window;
    const posted: PageMessage[] = [];
    const bridge = installBridge(win, () => {});
    return { win, posted, bridge, connect: () => (win.mySessionPost = (json) => posted.push(JSON.parse(json))) };
  };

  it("holds what it posts until the plugin sets mySessionPost, then sends it in order", () => {
    const { posted, bridge, connect } = page();
    bridge.post({ type: "ready" });
    bridge.post({ type: "copy", text: "a" });
    connect();
    bridge.post({ type: "copy", text: "b" });
    expect(posted).toEqual([{ type: "ready" }, { type: "copy", text: "a" }, { type: "copy", text: "b" }]);
  });

  it("reports a message it cannot read once, and throws", () => {
    const { win, posted, bridge, connect } = page();
    connect();
    let thrown: unknown;
    try {
      win.mySession.apply('{"type":"nonsense"}');
    } catch (error) {
      thrown = error;
    }
    bridge.report(thrown);
    expect(posted).toHaveLength(1);
    expect(posted[0]).toMatchObject({ type: "scriptError", message: expect.stringContaining("nonsense") });
  });

  it("reports an error of the page's scripts, and not that sizes changed while they were told of", () => {
    const { win, posted, connect } = page();
    connect();
    win.dispatchEvent(new ErrorEvent("error", { message: "ResizeObserver loop completed with undelivered notifications." }));
    win.dispatchEvent(new ErrorEvent("error", { message: "Script error." }));
    expect(posted).toEqual([{ type: "scriptError", message: "Script error." }]);
  });

  it("says that it ended when it cannot show the thread it is given", () => {
    const { win, posted, bridge, connect } = page();
    connect();
    let thrown: unknown;
    try {
      win.mySession.apply('{"type":"reset","turns":3,"dark":false,"look":{}}');
    } catch (error) {
      thrown = error;
    }
    bridge.report(thrown);
    expect(posted).toEqual([{ type: "ended", message: expect.stringContaining("reset.turns is not a list") }]);
  });
});
