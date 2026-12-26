import { expect, it } from "vitest";
import { TIME } from "../testing";
import { beginning, partsOf } from "./prompt";

it("parts what was typed from what was pasted, without the empty lines between them", () => {
  const text = "see\n\n  log\n\nend";
  expect(partsOf({ text, images: [], time: TIME, pastes: [{ from: 5, to: 10 }] })).toEqual([{ pasted: false, text: "see" }, { pasted: true, text: "  log" }, { pasted: false, text: "end" }]);
  expect(partsOf({ text: "", images: [null], time: TIME, pastes: [] })).toEqual([{ pasted: false, text: "" }]);
});

it("shows the beginning of a paste only when it hides more than its button takes", () => {
  const lines = (n: number) => Array.from({ length: n }, (_, i) => `${i}`).join("\n");
  expect(beginning(lines(8))).toBeNull();
  expect(beginning(lines(9))).toBe(lines(6));
  expect(beginning("x".repeat(900))).toBeNull();
  expect(beginning("x".repeat(599) + "😀".repeat(400))).toBe("x".repeat(599));
});
