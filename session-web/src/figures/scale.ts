// Numbers as text and as places on an axis.

const exact = new Intl.NumberFormat("en-US", { maximumFractionDigits: 20 });
const short = new Intl.NumberFormat("en-US", { maximumFractionDigits: 2 });
const small = new Intl.NumberFormat("en-US", { maximumSignificantDigits: 3 });
const compact = new Intl.NumberFormat("en-US", { notation: "compact", maximumSignificantDigits: 4 });

/** The number as it was given, for the table and the tooltip. */
export const exactly = (value: number) => exact.format(value);

/** The number for a label in the plot. */
export function shortly(value: number): string {
  const size = Math.abs(value);
  return (size >= 100_000 ? compact : size < 1 ? small : short).format(value);
}

export function withUnit(value: string, unit: string | null): string {
  if (unit === null) return value;
  if (/^[$€£¥]$/.test(unit)) return value.startsWith("-") ? `-${unit}${value.slice(1)}` : unit + value;
  return unit === "%" ? `${value}%` : `${value} ${unit}`;
}

/** Round axis marks that enclose [low]..[high]; from zero, unless the values lie far from it. */
export function ticks(low: number, high: number): number[] {
  if (low > 0 && low < high * 0.6) low = 0;
  if (high < 0 && high > low * 0.6) high = 0;
  if (low === high) [low, high] = low === 0 ? [0, 1] : [Math.min(low * 0.9, low * 1.1), Math.max(low * 0.9, low * 1.1)];
  // Halved before the subtraction, which could overflow.
  const rough = high / 4 - low / 4;
  const power = 10 ** Math.floor(Math.log10(rough));
  const step = [1, 2, 2.5, 5, 10].map((n) => n * power).find((n) => n >= rough * 0.999)!;
  const out: number[] = [];
  for (let i = Math.floor(low / step + 1e-9); ; i++) {
    out.push(Number((i * step).toPrecision(16)));
    if (i * step >= high - step * 1e-9) return out;
  }
}

/** Which of [count] places get a label when about [fit] of them fit: the first, the last and some between. */
export function labelled(count: number, fit: number): number[] {
  const shown = Math.min(count, Math.max(2, fit));
  if (shown < 2) return [0];
  return Array.from({ length: shown }, (_, i) => Math.round((i * (count - 1)) / (shown - 1)));
}
