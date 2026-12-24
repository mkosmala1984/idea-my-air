import { describe, expect, it } from "vitest";
import { parseChart } from "./chart";
import { exactly, labelled, shortly, ticks, withUnit } from "./scale";

const chart = (value: unknown) => parseChart(JSON.stringify(value));

describe("the chart format", () => {
  it("takes a bar or a line of one series without a name", () => {
    expect(chart({ type: "bar", data: [["a", 1], ["b", -2.5]] })).toEqual({ type: "bar", title: null, unit: null, series: [null], rows: [{ label: "a", values: [1] }, { label: "b", values: [-2.5] }] });
  });

  it("takes several series with gaps", () => {
    expect(chart({ type: "line", title: "T", unit: "ms", series: ["x", "y"], data: [["a", 1, null], ["b", null, 2]] })).toMatchObject({ title: "T", unit: "ms", series: ["x", "y"], rows: [{ values: [1, null] }, { values: [null, 2] }] });
  });

  it("gives a stat its own unit or the chart's", () => {
    expect(chart({ type: "stat", unit: "s", data: [["a", 1], ["b", 2, "%"]] })).toMatchObject({ tiles: [{ unit: "s" }, { unit: "%" }] });
  });

  it.each([
    ["{type: 1}", /not valid JSON/],
    ['{"type":"bar","data":[["a",1e999]]}', /too large/],
    ['{"type":"line","data":[["a",5e-324]]}', /too small/],
    ['{"type":"bar","data":[["a",NaN]]}', /not valid JSON/],
    ["[]", /must be a JSON object, not a list/],
  ])("refuses %s", (code, message) => expect(() => parseChart(code)).toThrow(message));

  it.each([
    [{ data: [["a", 1]] }, /"type" is missing/],
    [{ type: "pie", data: [["a", 1]] }, /unknown type "pie"/],
    [{ type: "toString", data: [["a", 1]] }, /unknown type/],
    [{ type: "bar", data: [["a", 1]], color: "red" }, /no key "color"/],
    [{ type: "stat", data: [["a", 1]], series: ["x"] }, /no key "series"/],
    [{ type: "bar" }, /"data" must be/],
    [{ type: "bar", data: [] }, /"data" must be/],
    [{ type: "bar", data: [["a", "1"]] }, /row 1: a value must be a number, not text "1"/],
    [{ type: "bar", data: [["a", true]] }, /must be a number/],
    [{ type: "bar", data: [[2024, 1]] }, /label of row 1 must be text, not a number/],
    [{ type: "bar", data: [["a"]] }, /no value/],
    [{ type: "bar", data: [{ label: "a", value: 1 }] }, /row 1 must be a list/],
    [{ type: "bar", data: [["a", 1, 2]] }, /"series" must name/],
    [{ type: "bar", series: ["x"], data: [["a", 1, 2]] }, /names 1, but a row has 2 values/],
    [{ type: "bar", series: ["x", "x"], data: [["a", 1, 2]] }, /same name/],
    [{ type: "bar", series: ["x", "y"], data: [["a", 1, 2], ["b", 1]] }, /row 2 has 1 values, row 1 has 2/],
    [{ type: "line", series: ["x", "y"], data: [["a", 1, null]] }, /series "y" has no value/],
    [{ type: "line", data: [["a", ...Array(9).fill(1)]] }, /at most 8 series/],
    [{ type: "bar", data: Array(51).fill(["a", 1]) }, /at most 50 rows/],
    [{ type: "stat", data: [["a", null]] }, /must be a number/],
    [{ type: "bar", title: 5, data: [["a", 1]] }, /"title" must be text/],
  ])("refuses %j", (value, message) => expect(() => chart(value)).toThrow(message));
});

describe("an axis", () => {
  it.each([
    [0, 4200, [0, 2000, 4000, 6000]],
    [-31, 38, [-40, -20, 0, 20, 40]],
    [98, 99.5, [98, 98.5, 99, 99.5]],
    [5, 5, [4.5, 4.75, 5, 5.25, 5.5]],
    [0, 0, [0, 0.25, 0.5, 0.75, 1]],
  ])("of %d to %d has round marks", (low, high, marks) => expect(ticks(low, high)).toEqual(marks));

  it("encloses any numbers a chart may have", () => {
    for (const [low, high] of [[-1e300, 1e300], [1e-300, 3e-300], [1e15, 1e15 + 2], [0, 1e-300]]) {
      const marks = ticks(low, high);
      expect(marks.length).toBeLessThan(12);
      expect(marks[0]).toBeLessThanOrEqual(low);
      expect(marks.at(-1)).toBeGreaterThanOrEqual(high);
      expect(marks.every(Number.isFinite)).toBe(true);
    }
  });

  it("names its ends and evenly some places between", () => {
    expect(labelled(1, 5)).toEqual([0]);
    expect(labelled(3, 9)).toEqual([0, 1, 2]);
    expect(labelled(101, 5)).toEqual([0, 25, 50, 75, 100]);
  });
});

it("writes numbers with their units", () => {
  expect([1234.567, 0.012345, 1_250_000, -3].map(shortly)).toEqual(["1,234.57", "0.0123", "1.25M", "-3"]);
  expect(exactly(1234.5678)).toBe("1,234.5678");
  expect([["5", "ms"], ["5", "%"], ["-5", "$"], ["5", null]].map(([v, u]) => withUnit(v!, u))).toEqual(["5 ms", "5%", "-$5", "5"]);
});
