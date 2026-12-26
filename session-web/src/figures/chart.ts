// The chart block's format. Documented in README.md beside this file and taught to claude by figures-prompt.txt.

export interface Plot {
  type: "bar" | "line";
  title: string | null;
  unit: string | null;
  /** One name per value of a row; a single series may have none. */
  series: (string | null)[];
  rows: { label: string; values: (number | null)[] }[];
}

export interface Stat {
  type: "stat";
  title: string | null;
  tiles: { label: string; value: number; unit: string | null }[];
}

export type Chart = Plot | Stat;

/** What is wrong with a block, in words for the person who reads the thread. */
export class ChartError extends Error {}

const KEYS = { bar: ["type", "title", "unit", "series", "data"], line: ["type", "title", "unit", "series", "data"], stat: ["type", "title", "unit", "data"] };
const MOST_ROWS = { bar: 50, line: 1000, stat: 12 };
/** As many as there are colours that can be told apart. */
export const MOST_SERIES = 8;

export function parseChart(code: string): Chart {
  const chart = json(code);
  if (!isObject(chart)) throw new ChartError(`the block must be a JSON object, not ${kindOf(chart)}`);
  const type = chart.type;
  if (type !== "bar" && type !== "line" && type !== "stat") {
    throw new ChartError(type === undefined ? '"type" is missing; it is "bar", "line" or "stat"' : `unknown type ${show(type)}; it is "bar", "line" or "stat"`);
  }
  for (const key of Object.keys(chart)) if (!KEYS[type].includes(key)) throw new ChartError(`a ${type} chart has no key ${show(key)}; it has ${KEYS[type].join(", ")}`);
  const title = optionalText(chart.title, '"title"');
  const unit = optionalText(chart.unit, '"unit"');
  if (!Array.isArray(chart.data) || chart.data.length === 0) throw new ChartError('"data" must be a list of rows such as ["Label", 12]');
  if (chart.data.length > MOST_ROWS[type]) throw new ChartError(`a ${type} chart takes at most ${MOST_ROWS[type]} rows, this one has ${chart.data.length}`);
  const rows = chart.data.map((row: unknown, i) => {
    if (!Array.isArray(row)) throw new ChartError(`row ${i + 1} must be a list such as ["Label", 12], not ${kindOf(row)}`);
    return { label: text(row[0], `the label of row ${i + 1}`), rest: row.slice(1) as unknown[] };
  });
  if (type === "stat") {
    return {
      type, title,
      tiles: rows.map(({ label, rest }, i) => {
        if (rest.length < 1 || rest.length > 2) throw new ChartError(`row ${i + 1} of a stat must be [label, number] or [label, number, unit]`);
        return { label, value: number(rest[0], i), unit: rest.length === 2 ? text(rest[1], `the unit of row ${i + 1}`) : unit };
      }),
    };
  }
  const width = rows[0].rest.length;
  if (width === 0) throw new ChartError("row 1 has no value");
  if (width > MOST_SERIES) throw new ChartError(`at most ${MOST_SERIES} series fit in one chart, this one has ${width}`);
  const values = rows.map(({ label, rest }, i) => {
    if (rest.length !== width) throw new ChartError(`row ${i + 1} has ${rest.length} values, row 1 has ${width}`);
    return { label, values: rest.map((value) => (value === null ? null : number(value, i))) };
  });
  const series = seriesOf(chart.series, width);
  series.forEach((name, s) => {
    if (values.every((row) => row.values[s] === null)) throw new ChartError(`series ${name === null ? s + 1 : show(name)} has no value`);
  });
  return { type, title, unit, series, rows: values };
}

function json(code: string): unknown {
  try {
    return JSON.parse(code);
  } catch (error) {
    throw new ChartError(`not valid JSON: ${(error as Error).message}`);
  }
}

function seriesOf(series: unknown, width: number): (string | null)[] {
  if (series === undefined) {
    if (width > 1) throw new ChartError(`rows have ${width} values, so "series" must name each of them`);
    return [null];
  }
  if (!Array.isArray(series)) throw new ChartError(`"series" must be a list of names, not ${kindOf(series)}`);
  if (series.length !== width) throw new ChartError(`"series" names ${series.length}, but a row has ${width === 1 ? "1 value" : `${width} values`}`);
  const names = series.map((name, i) => text(name, `the name of series ${i + 1}`));
  if (new Set(names).size !== names.length) throw new ChartError("two series have the same name");
  return names;
}

function number(value: unknown, row: number): number {
  if (typeof value !== "number") throw new ChartError(`row ${row + 1}: a value must be a number, not ${kindOf(value)} ${show(value)}`);
  // JSON.parse makes Infinity of 1e999. Short of that, sums and steps of an axis need some room.
  const size = Math.abs(value);
  if (size > 1e300 || (size > 0 && size < 1e-300)) throw new ChartError(`row ${row + 1}: ${size > 1 ? "too large" : "too small"} a number`);
  return value;
}

function text(value: unknown, what: string): string {
  if (typeof value !== "string") throw new ChartError(value === undefined ? `${what} is missing` : `${what} must be text, not ${kindOf(value)}`);
  if (value.trim() === "") throw new ChartError(`${what} is empty`);
  return value;
}

const optionalText = (value: unknown, what: string) => (value === undefined ? null : text(value, what));

const isObject = (value: unknown): value is Record<string, unknown> => typeof value === "object" && value !== null && !Array.isArray(value);

function kindOf(value: unknown): string {
  if (value === null) return "null";
  if (Array.isArray(value)) return "a list";
  return { object: "an object", string: "text", number: "a number", boolean: "a truth value" }[typeof value as string] ?? "nothing";
}

const show = (value: unknown) => {
  const shown = JSON.stringify(value) ?? "";
  return shown.length > 40 ? `${shown.slice(0, 39)}…` : shown;
};
