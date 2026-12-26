import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { openPage, text, turn, type Page } from "../testing";
import { fenceRenderers } from "./fences";
import { linkMessage } from "./links";

let page: Page;
beforeEach(() => void (page = openPage()));
afterEach(() => page.close());

const show = (markdown: string, streaming = false) => page.reset(turn([text("a", markdown, streaming)]));

describe("an answer from a model nobody trusts", () => {
  it("makes no element of raw HTML, only its text", () => {
    show('<img src=x onerror=alert(1)>\n\n<script>alert(1)</script>\n\nin <b onclick="x()">line</b> <iframe src="https://x.dev"></iframe>');
    expect(page.root.querySelector("img, script, iframe, b[onclick], .md b")).toBeNull();
    expect(page.root.textContent).toContain("<script>alert(1)</script>");
    expect(page.root.textContent).toContain('<b onclick="x()">line</b>');
  });

  it("puts no address where the browser would follow or load it", () => {
    show('![pic](https://x.dev/a.png) [web](https://x.dev) [js](javascript:alert(1)) ![d](data:image/png;base64,AA) [![badge](https://x.dev/b.svg)](https://x.dev/c) <https://x.dev/d>');
    expect(page.root.querySelector("[href], [src], [srcset], [action], [style*=url], img, link, form")).toBeNull();
  });

  it("asks the plugin to open a web link, and does nothing for a script", () => {
    show("[web](https://x.dev/a?b=1) and [js](javascript:alert(1)) and [data](data:text/html,x)");
    page.click("web");
    expect(page.posted.filter((m) => m.type !== "ready")).toEqual([{ type: "openUrl", url: "https://x.dev/a?b=1" }]);
    expect(page.root.querySelectorAll("[role=link]")).toHaveLength(1);
  });

  it("opens one link for a picture inside a link", () => {
    show("[![badge](https://x.dev/b.svg)](https://x.dev/c)");
    page.click(/badge/);
    expect(page.posted.filter((m) => m.type === "openUrl")).toEqual([{ type: "openUrl", url: "https://x.dev/c" }]);
  });

  it("shows the source of an answer nested too deep to draw, and tells the plugin", () => {
    show(`before\n\n${"> ".repeat(12_000)}deep\n\nafter`);
    expect(page.root.textContent).toContain("before");
    expect(page.root.textContent).toContain("after");
    expect(page.root.querySelector(".undrawn")).not.toBeNull();
    expect(page.posted.at(-1)).toMatchObject({ type: "scriptError" });
  });
});

describe("a link's address", () => {
  it.each([
    ["src/a.kt", { type: "openFile", path: "src/a.kt", line: null }],
    ["src/a.kt:12", { type: "openFile", path: "src/a.kt", line: 12 }],
    ["src/a.kt:12:5", { type: "openFile", path: "src/a.kt", line: 12 }],
    ["src/a.kt#L12-L20", { type: "openFile", path: "src/a.kt", line: 12 }],
    ["E:/dev/my%20air/a.kt", { type: "openFile", path: "E:/dev/my air/a.kt", line: null }],
    ["HTTPS://x.dev", { type: "openUrl", url: "HTTPS://x.dev" }],
    ["//evil.dev/share", null],
    ["\\\\evil.dev\\share", null],
    ["%5C%5Cevil.dev/share", null],
    ["file://evil.dev/share", null],
    ["javascript:alert(1)", null],
    ["https://", null],
    ["#anchor", null],
    ["Main.kt:12", { type: "openFile", path: "Main.kt", line: 12 }],
    ["build.gradle.kts:3:7", { type: "openFile", path: "build.gradle.kts", line: 3 }],
    ["tel:123", null],
    ["x.y:run", null],
  ])("%s", (url, message) => expect(linkMessage(url)).toEqual(message));
});

describe("a link to a file", () => {
  it.each([
    ["src/a.ts:4", "ts"], ["src/App.test.TSX", "react"], ["build.gradle.kts", "kotlin"], ["E:/x/Main.java#L3", "java"], ["a.mjs", "js"], ["a.css", "css"], ["a.html", "html"],
    ["package.json", "json"], ["docs/README.md", "markdown"], ["pom.xml", "xml"], ["run.sh", "shell"], ["a.sql", "sql"], ["a.png", "image"], ["Makefile", "plain"], ["src.ts/LICENSE", "plain"], ["a.constructor", "plain"],
  ])("%s has the icon of %s before its name", (url, kind) => {
    show(`[name](${url})`);
    expect(page.root.querySelector(".md a")!.firstElementChild!.getAttribute("class")).toBe(`file-icon of-${kind}`);
  });

  it("is copied and read out as its name alone, and a web link has no icon", () => {
    show("[a.ts](a.ts) and [web](https://x.dev)");
    expect([...page.root.querySelectorAll(".md a")].map((a) => a.textContent)).toEqual(["a.ts", "web"]);
    expect(page.root.querySelectorAll(".md svg:not([aria-hidden=true])")).toHaveLength(0);
    expect(page.root.querySelectorAll(".md svg")).toHaveLength(1);
  });
});

describe("Markdown", () => {
  it("draws nested lists, tasks and tables with their alignment", () => {
    show("3. a\n   - b\n     - c\n\n- [x] done\n\n| n |\n|--:|\n| 1 |");
    expect(page.root.querySelector("ol[start='3'] ul ul li")!.textContent).toBe("c");
    expect(page.root.querySelector<HTMLInputElement>("input[type=checkbox]")!.checked).toBe(true);
    expect(page.root.querySelector<HTMLElement>("td")!.style.textAlign).toBe("right");
  });

  it("resolves a reference defined further down, also inside a quote", () => {
    show("See [the docs][d].\n\n> [d]: https://x.dev");
    page.click("the docs");
    expect(page.posted.at(-1)).toEqual({ type: "openUrl", url: "https://x.dev" });
  });

  it("copies a code block as it was written", () => {
    show("```kotlin\nval a = \"<b>\"\n\nval b = 2\n```");
    expect(page.root.querySelector(".hljs-keyword")!.textContent).toBe("val");
    page.click("Copy");
    expect(page.posted.at(-1)).toEqual({ type: "copy", text: 'val a = "<b>"\n\nval b = 2' });
  });

  it("gives a registered fence its code and says whether it is whole", () => {
    fenceRenderers.probe = ({ code, closed }) => <i data-probe={String(closed)}>{code}</i>;
    try {
      show("```probe\nab", true);
      expect(page.root.querySelector("[data-probe]")!.outerHTML).toBe('<i data-probe="false">ab</i>');
      show("```probe\nab\n```\n", true);
      expect(page.root.querySelector("[data-probe]")!.outerHTML).toBe('<i data-probe="true">ab</i>');
    } finally {
      delete fenceRenderers.probe;
    }
  });
});
