import { expect, it } from "vitest";
import prompt from "../../../src/main/resources/session/figures-prompt.txt?raw";
import { parseChart } from "./chart";
import { configOf, mermaid } from "./diagrams";

const examples = [...prompt.replaceAll("\r\n", "\n").matchAll(/^```(\w+)\n([\s\S]*?)\n```$/gm)].map(([, lang, code]) => ({ lang, code }));

it("teaches both blocks in few words, with an example of each", () => {
  expect(examples.map((e) => e.lang).sort()).toEqual(["chart", "mermaid"]);
  expect(prompt.length).toBeLessThanOrEqual(1500);
});

it.each(examples)("shows claude a $lang block that is drawn", async ({ lang, code }) => {
  if (lang === "chart") return void parseChart(code);
  mermaid().initialize(configOf(false));
  await expect(mermaid().parse(code)).resolves.toBeTruthy();
});
