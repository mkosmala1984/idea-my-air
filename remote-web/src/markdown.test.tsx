import React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { Markdown } from "./markdown";

describe("Markdown", () => {
  it("renders headings, lists, inline code, and fenced code blocks", () => {
    const html = renderToStaticMarkup(
      <Markdown text={"## Summary\n\n- Fixed `bug`\n- **Done**\n\n1. First\n2. Second\n\n```kt\nval x = 1\n```"} />,
    );
    expect(html).toContain("Summary");
    expect(html).toContain("<code class=\"inline-code\">bug</code>");
    expect(html).toContain("<strong>Done</strong>");
    expect(html).toContain("<ol class=\"md-list\">");
    expect(html).toContain("val x = 1");
  });

  it("renders markdown tables inside a scrollable wrapper", () => {
    const html = renderToStaticMarkup(
      <Markdown text={"| Step | PR |\n|---|---|\n| Lab 1 | `#7727` |"} />,
    );
    expect(html).toContain("md-table-wrap");
    expect(html).toContain("<th>Step</th>");
    expect(html).toContain("<td>Lab 1</td>");
    expect(html).toContain("<code class=\"inline-code\">#7727</code>");
  });
});
