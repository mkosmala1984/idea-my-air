import { act } from "react";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { openPage, text, turn, type Page } from "../testing";
import { briefly } from "./diagrams";

let page: Page;
beforeEach(() => void (page = openPage()));
afterEach(() => page.close());

const fence = (lang: string, code: string, end = "\n```") => `before\n\n\`\`\`${lang}\n${code}${end}`;
const show = (markdown: string, streaming = false) => page.reset(turn([text("a", markdown, streaming)]));
const error = () => page.root.querySelector(".fig-error")?.textContent;

describe("a chart block", () => {
  const two = '{"type":"bar","title":"T","unit":"ms","series":["Old","New"],"data":[["a",1200,3],["b",null,-4]]}';

  it("is code until its fence closes, however wrong it looks", () => {
    show(fence("chart", '{"type":"ba', ""), true);
    expect(page.root.querySelector("pre")!.textContent).toBe('{"type":"ba');
    expect(error()).toBeUndefined();
  });

  it("is drawn with a legend for two series and none for one", () => {
    show(fence("chart", two));
    expect([...page.root.querySelectorAll(".legend li")].map((e) => e.textContent)).toEqual(["Old", "New"]);
    expect([...page.root.querySelectorAll(".bar-value")].map((e) => e.textContent)).toEqual(["1,200", "3", "–", "-4"]);
    show(fence("chart", '{"type":"line","data":[["a",1],["b",2]]}'));
    expect(page.root.querySelector(".plot path")).not.toBeNull();
    expect(page.root.querySelector(".legend")).toBeNull();
  });

  it("turns into a table and back, and copies its source", () => {
    show(fence("chart", two));
    page.click("Table");
    expect([...page.root.querySelectorAll("tr")].map((row) => [...row.children].map((c) => c.textContent))).toEqual([["", "Old, ms", "New, ms"], ["a", "1,200", "3"], ["b", "–", "-4"]]);
    page.click("Chart");
    expect(page.root.querySelector(".plot")).not.toBeNull();
    page.click("Copy");
    expect(page.posted.at(-1)).toEqual({ type: "copy", text: two });
  });

  it("puts labels in as text", () => {
    show(fence("chart", '{"type":"stat","title":"<img src=x>","data":[["<b>x</b>",1]]}'));
    expect(page.root.querySelector(".chart img, .chart dl b")).toBeNull();
    expect(page.root.querySelector(".chart dt")!.textContent).toBe("<b>x</b>");
  });

  it("shows what is wrong and its source, and the rest of the answer", () => {
    show(`${fence("chart", '{"type":"pie"}')}\n\nafter`);
    expect(error()).toContain('unknown type "pie"');
    expect(page.root.querySelector("pre")!.textContent).toBe('{"type":"pie"}');
    expect(page.root.textContent).toContain("after");
    expect(page.posted.some((m) => m.type === "scriptError")).toBe(false);
  });
});

describe("a mermaid block", () => {
  // jsdom cannot lay a diagram out: what a drawn one looks like is checked by scripts/drive.mjs.
  it("shows what is wrong and its source once its fence closes", async () => {
    show(fence("mermaid", "flowchart LR\n  A[x (y)] --> B", ""), true);
    await act(() => new Promise((done) => setTimeout(done, 50)));
    expect(error()).toBeUndefined();
    show(fence("mermaid", "flowchart LR\n  A[x (y)] --> B"));
    // What arrives inside act shows once it ends.
    for (let i = 0; i < 80 && !error(); i++) await act(() => new Promise((done) => setTimeout(done, 50)));
    expect(error()).toMatch(/Parse error on line 2, near ".*\("/);
    expect(page.root.querySelector("pre")!.textContent).toBe("flowchart LR\n  A[x (y)] --> B");
    expect(page.posted.some((m) => m.type === "scriptError")).toBe(false);
  });

  it("says when it is no diagram Mermaid knows", () => {
    expect(briefly(new Error("No diagram type detected matching given configuration for text: graphs\n a"), "graphs\n a")).toBe('Mermaid knows no diagram type "graphs"');
  });
});
