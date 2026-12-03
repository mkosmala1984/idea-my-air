import React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { Markdown } from "./markdown";

describe("Markdown", () => {
  it("renders headings, lists, inline code, and fenced code blocks", () => {
    const html = renderToStaticMarkup(
      <Markdown text={"## Summary\n\n- Fixed `bug`\n- **Done**\n\n```kt\nval x = 1\n```"} />,
    );
    expect(html).toContain("Summary");
    expect(html).toContain("<code class=\"inline-code\">bug</code>");
    expect(html).toContain("<strong>Done</strong>");
    expect(html).toContain("val x = 1");
  });
});
