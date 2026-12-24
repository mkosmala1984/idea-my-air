// Which turns are in the page: those near the viewport and the pinned ones; the rest is gaps of their height.
import type { Turn } from "../protocol";

export interface Range { first: number; last: number }

/** The indexes of [heights] that touch [top]..[bottom]; at least one unless there are none. */
export function rangeAt(heights: readonly number[], top: number, bottom: number): Range {
  let first = -1;
  let last = -1;
  let y = 0;
  for (let i = 0; i < heights.length; i++) {
    const end = y + heights[i];
    if (first < 0 && (end > top || i === heights.length - 1)) first = i;
    if (first >= 0 && (y < bottom || last < 0)) last = i;
    if (y >= bottom) break;
    y = end;
  }
  return { first, last };
}

export type Part = { turn: number } | { gap: number; after: number };

/** The page from top to bottom: the turns of [ranges] and between them gaps as high as the turns left out. */
export function parts(heights: readonly number[], ranges: readonly Range[]): Part[] {
  const out: Part[] = [];
  let gap = 0;
  let after = -1;
  const close = () => {
    if (gap > 0) out.push({ gap, after });
    gap = 0;
  };
  for (let i = 0; i < heights.length; i++) {
    if (ranges.some((r) => i >= r.first && i <= r.last)) {
      close();
      out.push({ turn: i });
      after = i;
    } else gap += heights[i];
  }
  close();
  return out;
}

/** About how high [turn] will be, for a page [width] wide at [fontSize]; only the scrollbar shows the error. */
export function estimate(turn: Turn, width: number, fontSize: number): number {
  const line = fontSize * 1.6;
  const perLine = Math.max(20, Math.min(width - 44, fontSize * 58) / (fontSize * 0.5));
  const lines = (text: string) => text.split("\n").reduce((n, l) => n + (l === "" ? 0.6 : Math.ceil(l.length / perLine)), 0);
  let height = fontSize * 2.6;
  if (turn.prompt) height += fontSize * 3.5 + Math.min(14, lines(turn.prompt.text)) * line;
  if (turn.items.some((item) => item.kind === "tool")) height += line + fontSize;
  for (const item of turn.items) {
    if (item.kind === "text") height += lines(item.markdown) * line;
    else if (item.kind === "notice") height += lines(item.text) * line + fontSize;
    else if (item.state === "error") height += fontSize * 12;
    else if (item.patch) height += Math.min(20, item.patch.hunks.reduce((n, h) => n + h.lines.length + 1, 0)) * line + fontSize * 4;
  }
  return Math.round(height);
}
