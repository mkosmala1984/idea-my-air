import { act } from "react";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import type { ChangedFile, Changes } from "../protocol";
import { checkMessage } from "../protocol";
import { PLAIN_LOOK } from "../store";
import { openPage, text, tool, turn, type Page } from "../testing";

let page: Page;
beforeEach(() => void (page = openPage()));
afterEach(() => page.close());

const file = (path: string, rest: Partial<ChangedFile> = {}): ChangedFile => ({ path: `E:\\p\\${path.replaceAll("/", "\\")}`, shown: path, state: "changed", added: 2, removed: 1, ...rest });
const changed = (files: ChangedFile[], partial = false) => turn([text("a", "Done."), tool("1", "Edit")], { changes: { files, partial } });
const line = () => page.root.querySelector<HTMLElement>(".changes .fold")!;
const rows = () => [...page.root.querySelectorAll(".changes li")];
const asked = () => page.posted.filter((m) => m.type !== "ready");

describe("the files a turn changed", () => {
  it("are one line with their number and lines, which opens to the list", () => {
    page.reset(changed([file("src/a.kt"), file("b.md", { state: "created", added: 5, removed: 0 }), file("c.md", { state: "deleted", added: 0, removed: 4 })]));
    expect(line().textContent).toBe("3 files changed+7 −5");
    expect(rows()).toHaveLength(0);
    act(() => line().click());
    expect(rows().map((r) => r.textContent)).toEqual(["src/a.kt+2 −1Open file", "b.mdnew+5 −0Open file", "c.mddeleted+0 −4"]);
    expect(rows()[0].querySelector(".file-icon.of-kotlin")).not.toBeNull();
  });

  it("are not there while claude works, nor for a turn that changed none", () => {
    page.reset(turn([tool("1", "Edit")]), turn([tool("2", "Edit", { state: "running" })], { id: "u", state: "working", ended: null }));
    expect(page.root.querySelector(".changes")).toBeNull();
  });

  it("open as diffs of the turn, one or all, and as files", () => {
    page.reset(changed([file("src/a.kt"), file("b.md")]));
    page.click("Open all diffs");
    act(() => line().click());
    act(() => rows()[0].querySelector<HTMLElement>(".changed-file")!.click());
    act(() => rows()[1].querySelector<HTMLElement>(".quiet")!.click());
    expect(asked()).toEqual([{ type: "openTurnDiff", turn: "t", path: null }, { type: "openTurnDiff", turn: "t", path: "E:\\p\\src\\a.kt" }, { type: "openFile", path: "E:\\p\\b.md", line: null }]);
  });

  it("say when others may be missing, and only then", () => {
    page.reset(changed([file("a.kt")], true));
    expect(line().title).toMatch(/may be missing/);
    act(() => line().click());
    expect(page.root.querySelector(".changed")!.textContent).toMatch(/Commands, subagents or other tools ran too/);
    page.reset(changed([file("a.kt")]));
    expect(page.root.querySelector(".changes")!.outerHTML).not.toMatch(/missing/);
  });

  it("have no sum when the lines of one are not known", () => {
    page.reset(changed([file("a.kt"), file("b.bin", { added: null, removed: null })]));
    expect(line().textContent).toBe("2 files changed");
    act(() => line().click());
    expect(rows()[1].textContent).toBe("b.binOpen file");
  });

  it("show the first ten of a long list until asked for all", () => {
    page.reset(changed(Array.from({ length: 30 }, (_, i) => file(`f${i}.kt`))));
    act(() => line().click());
    expect(rows()).toHaveLength(10);
    page.click("Show all 30 files");
    expect(rows()).toHaveLength(30);
    page.click("Show fewer files");
    expect(rows()).toHaveLength(10);
  });

  it("stay when claude's work is hidden, also of a turn that did nothing else", () => {
    page.reset(turn([tool("1", "Write")], { prompt: null, changes: { files: [file("a.kt")], partial: false } }));
    page.apply({ type: "theme", dark: false, look: { ...PLAIN_LOOK, showWork: false } });
    expect(page.root.querySelector(".work")).toBeNull();
    expect(line().textContent).toBe("1 file changed+2 −1");
  });

  it("have the time of the answer on their line, as the last of the turn", () => {
    page.reset(changed([file("a.kt")]));
    expect(page.root.querySelectorAll(".given")).toHaveLength(1);
    expect(page.root.querySelector(".changes .line > .given")).not.toBeNull();
  });
});

describe("the contract", () => {
  const parse = (changes: unknown) => checkMessage(JSON.parse(JSON.stringify({ type: "turn", turn: { ...turn([]), changes } })));
  const good: Changes = { files: [file("a.kt")], partial: false };
  it.each<[string, unknown, RegExp]>([
    ["an empty list", { files: [], partial: false }, /files is empty/],
    ["a file listed twice", { files: [file("a.kt"), file("a.kt")], partial: false }, /an id twice/],
    ["an unknown state", { files: [{ ...file("a.kt"), state: "moved" }], partial: false }, /state is unknown/],
    ["one count without the other", { files: [{ ...file("a.kt"), added: null }], partial: false }, /only one count/],
    ["no word on what may be missing", { files: [file("a.kt")] }, /no field partial/],
  ])("throws on %s", (_name, changes, error) => {
    expect(() => parse(good)).not.toThrow();
    expect(() => parse(changes)).toThrow(error);
  });
});
