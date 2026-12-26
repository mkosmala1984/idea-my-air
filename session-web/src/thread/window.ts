// Which turns are in the page: those near the viewport and the pinned ones; the rest is gaps of their height.
import type { Turn } from "../protocol";
import { shownItems } from "./work";
import { beginning, isLong, partsOf } from "./prompt";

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

/**
 * The turns to draw after [was] when measuring them has shown that [next] are the ones in sight. Turns only join, and at
 * least as many as were drawn, up to all [count]: so whatever heights come out, measuring ends after a few rounds.
 */
export function widened(was: Range, next: Range, count: number): Range {
  if (next.first >= was.first && next.last <= was.last) return was;
  const drawn = was.last - was.first + 1;
  return {
    first: next.first < was.first ? Math.max(0, Math.min(next.first, was.first - drawn)) : was.first,
    last: next.last > was.last ? Math.min(count - 1, Math.max(next.last, was.last + drawn)) : was.last,
  };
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

/** In the text's size; as in session.css. */
const ROOM_BEFORE_PROMPT = 2.25;

/** About how high [turn] will be, in a column [width] wide at [fontSize]; only the scrollbar shows the error. */
export function estimate(turn: Turn, width: number, fontSize: number, showWork: boolean): number {
  const line = fontSize * 1.6;
  const perLine = Math.max(20, (width - fontSize * 3) / (fontSize * 0.5));
  const lines = (text: string) => text.split("\n").reduce((n, l) => n + (l === "" ? 0.6 : Math.ceil(l.length / perLine)), 0);
  let height = fontSize;
  if (turn.prompt) {
    height += fontSize * (ROOM_BEFORE_PROMPT + 2.3);
    for (const part of partsOf(turn.prompt)) {
      if (part.pasted) {
        const start = beginning(part.text);
        height += lines(start ?? part.text) * line + fontSize * (start === null ? 1.8 : 3.8);
      } else {
        const text = Math.max(1, lines(part.text)) * line;
        height += isLong(part.text) && text > fontSize * 16 ? fontSize * 17.9 : text;
      }
    }
  }
  if (showWork && turn.items.some((item) => item.kind === "tool")) height += line + fontSize;
  if (turn.changes) height += line + fontSize * 0.8;
  for (const item of shownItems(turn, showWork)) {
    if (item.kind === "text") height += lines(item.markdown) * line;
    else if (item.kind === "notice" && (item.level === "wake" || item.level === "task")) height += line;
    else if (item.kind === "notice") height += lines(item.text) * line + fontSize;
    else if (item.patch) height += Math.min(20, item.patch.hunks.reduce((n, h) => n + h.lines.length + 1, 0)) * line + fontSize * 4;
  }
  return Math.round(height);
}
