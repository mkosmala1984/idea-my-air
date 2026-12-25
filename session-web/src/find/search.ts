// The search over the thread's model: how many matches there are and which one is next. It knows nothing of the page and
// never holds it up: work goes on in slices, and what was read of the thread is kept for the next query.
import type { Turn } from "../protocol";
import { countOf, matches, plain } from "./match";
import { entriesOf, segmentsOf, type Entry, type Segment } from "./segments";

/** A match: the [nth] in the element of [place] and [at], and the [n]th of its entry. */
export interface Match {
  turn: string; key: string; n: number;
  place: string; at: number | null; nth: number;
  /** Where it begins: the segment of the entry and the character in it. */
  segment: number; offset: number;
  /** The folds that have to be open for it. */
  folds: string[];
  /** The item of claude's hidden work it is in. */
  hidden: string | null;
}

/** Where a search goes on from: a match, or the first entry in sight and how many matches in each of its elements are above. */
export type From = { match: Match; itself: boolean } | { turn: string; key: string; above: (place: string, at: number | null) => number };

export interface Found {
  /** The query, null without one. */
  needle: string | null;
  current: Match | null;
  /** The number of [current], from 1, once all are counted. */
  position: number | null;
  /** Null while they are being counted. */
  total: number | null;
}

/** How long a slice may hold the page, in ms. */
const SLICE = 8;

export class Search {
  private entries: Entry[] = [];
  private readonly kept = new WeakMap<object, Map<string, Segment[]>>();
  private counts = new WeakMap<Segment[], number>();
  private found: Found = { needle: null, current: null, position: null, total: null };
  private listeners = new Set<() => void>();
  private stopCount = () => {};
  private stopSeek = () => {};

  /** The thread as the page has it; the match gone to stays the same one wherever others come. */
  show(turns: readonly Turn[], showWork: boolean) {
    this.entries = turns.flatMap((turn) => entriesOf(turn, showWork));
    this.count();
  }

  /** Looks for [query]; no match is gone to yet. */
  ask(query: string) {
    this.stopSeek();
    const needle = plain(query);
    this.counts = new WeakMap();
    this.tell({ needle: needle.trim() === "" ? null : needle, current: null, position: null, total: null });
    this.count();
  }

  /** Goes to the next match from [from], or with [back] to the one before, around the end; tells [then] which, null for none. */
  seek(from: From, back: boolean, then: (match: Match | null) => void) {
    this.stopSeek();
    if (this.found.needle === null || this.entries.length === 0) return;
    this.stopCount();
    const { turn, key } = "match" in from ? from.match : from;
    const start = Math.max(0, this.entries.findIndex((entry) => entry.turn === turn && entry.key === key));
    const { entries } = this;
    const size = entries.length;
    let step = 0;
    this.stopSeek = sliced(() => {
      const entry = entries[(start + (back ? -step : step) + 2 * size) % size];
      const all = this.countIn(entry);
      // The entry begun in comes twice: first what lies ahead in it, last the rest.
      const n = step === 0 ? this.ahead(entry, from, back) : back ? all - 1 : 0;
      const hit = all > 0 && n >= 0 && n < all;
      if (!hit && step++ < size) return true;
      const match = hit ? this.matchAt(entry, n) : null;
      this.tell({ ...this.found, current: match });
      this.count();
      then(match);
      return false;
    });
  }

  snapshot = () => this.found;

  subscribe = (listener: () => void) => {
    this.listeners.add(listener);
    return () => void this.listeners.delete(listener);
  };

  close() {
    this.stopSeek();
    this.stopCount();
  }

  /** Which match of [entry] is the first ahead of [from]. */
  private ahead(entry: Entry, from: From, back: boolean): number {
    if ("match" in from) {
      const { segment, offset } = from.match;
      if (back) return this.before(entry, (s, o) => s < segment || s === segment && o < offset) - 1;
      return this.before(entry, (s, o) => s < segment || s === segment && (from.itself ? o < offset : o <= offset));
    }
    const above = [...this.matchesIn(entry)].filter((match) => match.nth < from.above(match.place, match.at)).length;
    return back ? above - 1 : above;
  }

  private before(entry: Entry, is: (segment: number, offset: number) => boolean): number {
    let n = 0;
    for (const match of this.matchesIn(entry)) {
      if (!is(match.segment, match.offset)) break;
      n++;
    }
    return n;
  }

  private count() {
    this.stopCount();
    const { needle } = this.found;
    if (needle === null) return this.tell({ ...this.found, position: null, total: 0 });
    let i = 0;
    let total = 0;
    const { current } = this.found;
    let position: number | null = null;
    let kept: Match | null = null;
    this.stopCount = sliced(() => {
      if (i === this.entries.length) {
        this.tell({ needle, current: kept, position, total });
        return false;
      }
      const entry = this.entries[i++];
      const here = this.countIn(entry);
      if (current && entry.turn === current.turn && entry.key === current.key && here > 0) {
        // Text written anew may have lost it; then the last one there takes over.
        const n = Math.min(current.n, here - 1);
        position = total + n + 1;
        kept = this.matchAt(entry, n);
      }
      total += here;
      return true;
    });
  }

  private tell(found: Found) {
    const was = this.found;
    this.found = found;
    if (was.needle !== found.needle || was.current !== found.current || was.position !== found.position || was.total !== found.total) this.listeners.forEach((listener) => listener());
  }

  private segments(entry: Entry): Segment[] {
    let kept = this.kept.get(entry.source);
    if (!kept) this.kept.set(entry.source, (kept = new Map()));
    let segments = kept.get(entry.key);
    if (!segments) kept.set(entry.key, (segments = segmentsOf(entry)));
    return segments;
  }

  private countIn(entry: Entry): number {
    const segments = this.segments(entry);
    let count = this.counts.get(segments);
    if (count === undefined) this.counts.set(segments, (count = segments.reduce((sum, segment) => sum + countOf(segment.text, this.found.needle!), 0)));
    return count;
  }

  private matchAt(entry: Entry, n: number): Match {
    for (const match of this.matchesIn(entry)) if (match.n === n) return match;
    throw new Error(`no match ${n} in ${entry.key}`);
  }

  private *matchesIn(entry: Entry): Generator<Match> {
    const needle = this.found.needle!;
    const inPlace = new Map<string, number>();
    let n = 0;
    for (const [segment, { place, at, text, folds, more }] of this.segments(entry).entries()) {
      const element = `${at} ${place}`;
      for (const offset of matches(text, needle)) {
        const nth = inPlace.get(element) ?? 0;
        inPlace.set(element, nth + 1);
        yield {
          turn: entry.turn, key: entry.key, n: n++, place, at, nth, segment, offset, hidden: entry.hidden,
          folds: [...entry.folds, ...folds, ...(more && offset + needle.length > more.from ? [more.fold] : [])],
        };
      }
    }
  }
}

/** Runs [step] until it returns false, a slice at once and the others apart. The result stops it. */
function sliced(step: () => boolean): () => void {
  let timer: ReturnType<typeof setTimeout> | undefined;
  let stopped = false;
  const slice = () => {
    const until = performance.now() + SLICE;
    while (!stopped) {
      if (!step()) return;
      if (performance.now() >= until) return void (timer = setTimeout(slice));
    }
  };
  slice();
  return () => {
    stopped = true;
    clearTimeout(timer);
  };
}
