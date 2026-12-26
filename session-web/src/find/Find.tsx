import { useEffect, useLayoutEffect, useRef, useState, useSyncExternalStore, type KeyboardEvent as ReactKeyboardEvent } from "react";
import { flushSync } from "react-dom";
import { useActions } from "../actions";
import { isEnlarged } from "../figures";
import { closeOutline } from "../outline/ask";
import type { Thread } from "../store";
import { bring } from "../thread/bring";
import type { Folds } from "../thread/folds";
import { onFind, type FindStep } from "./ask";
import { keyOf } from "./segments";
import { elementOf, rangesIn, SEARCHED, showInBoxes } from "./page";
import { Search, type From, type Match } from "./search";

/** A turn drawn wherever the reader is, and the item of claude's hidden work that shows in it. */
export type Drawn = Pick<Match, "turn" | "hidden">;

/** What the search needs of the thread that shows it. */
export interface FindView {
  scroller(): HTMLElement;
  folds: Folds;
  /** Draws the turn of [match] wherever the reader is, and its hidden item; null lets go of both. */
  draw(match: Drawn | null): void;
  /** Measures the thread after a change or a scroll of the search's, and draws what came into sight. */
  settle(): void;
  /** While a search is open the page does not follow the end by itself. */
  pause(on: boolean): void;
  /** The reader is somewhere else now, so the end is not followed when the search closes. */
  leave(): void;
  /** Makes [change] and keeps what is being read where it is: [at] when it stays, or else what is around it. */
  hold(change: () => void, at: Range | null): void;
}

/** How long the counting waits for more of an answer being written, in ms. */
const PATIENCE = 200;
/** What the bar covers at the top of the page, in px, with some room. */
const UNDER_BAR = 60;
const MATCHES = "find";
const CURRENT = "find-current";

/** The search over the whole thread: its bar, the marks in the page and the way to a match. */
export function Find({ thread, view }: { thread: Thread; view: FindView }) {
  const { post } = useActions();
  const [search] = useState(() => new Search());
  const found = useSyncExternalStore(search.subscribe, search.snapshot);
  const [open, setOpen] = useState(false);
  const [query, setQuery] = useState("");
  const input = useRef<HTMLInputElement>(null);
  /** What had the focus in the page before the search. */
  const before = useRef<Element | null>(null);

  const { turns, look: { showWork } } = thread;
  const latest = useRef({ turns, showWork });
  latest.current = { turns, showWork };
  const fed = useRef<typeof latest.current | null>(null);
  /** Gives the search the thread as it is drawn now. */
  const feed = () => {
    const { turns, showWork } = latest.current;
    if (fed.current?.turns === turns && fed.current.showWork === showWork) return;
    fed.current = latest.current;
    search.show(turns, showWork);
  };

  const place = (match: Match | null): Range | null => {
    const element = match && elementOf(view.scroller(), match.turn, match.place, match.at);
    return element ? rangesIn(element, search.snapshot().needle!)[match.nth] ?? null : null;
  };

  const mark = () => {
    const { needle, current } = search.snapshot();
    const ranges = needle === null ? [] : [...view.scroller().querySelectorAll(SEARCHED)].flatMap((element) => rangesIn(element, needle));
    const now = place(current);
    const [all, one] = [new Highlight(), new Highlight()];
    for (const range of ranges) all.add(range);
    if (now) one.add(now);
    one.priority = 1;
    CSS.highlights.set(MATCHES, all);
    CSS.highlights.set(CURRENT, one);
  };

  /** Where a search without a match to go on from begins: at the first line in sight. */
  const inSight = (): From => {
    const scroller = view.scroller();
    const top = scroller.getBoundingClientRect().top;
    const first = [...scroller.querySelectorAll<HTMLElement>("[data-find]")].find((element) => element.getBoundingClientRect().bottom > top);
    if (!first) return { turn: latest.current.turns[0]?.id ?? "", key: "", above: () => 0 };
    const turn = first.closest<HTMLElement>("[data-turn]")!.dataset.turn!;
    const above = (place: string, at: number | null) => {
      const element = elementOf(scroller, turn, place, at);
      return element ? rangesIn(element, search.snapshot().needle!).filter((range) => range.getBoundingClientRect().bottom <= top).length : 0;
    };
    return { turn, key: keyOf(first.dataset.find!), above };
  };

  const goTo = (match: Match | null) => {
    bringUp(match);
    // The IDE's browser may leave the place before on the screen.
    post({ type: "jumped" });
  };

  const bringUp = (match: Match | null) => {
    if (!match) {
      view.hold(() => flushSync(() => { view.folds.lend([]); view.draw(null); }), null);
      return mark();
    }
    const scroller = view.scroller();
    view.leave();
    flushSync(() => { view.folds.lend(match.folds); view.draw(match); });
    let range = place(match);
    // A long message is cut by its height alone, so only the page knows on which side of the cut the match is.
    const cut = range?.startContainer.parentElement!.closest<HTMLElement>(".prompt-text.cut");
    if (cut && range!.getBoundingClientRect().bottom > cut.getBoundingClientRect().bottom - cut.clientHeight / 4) {
      flushSync(() => view.folds.lend([...match.folds, `${match.turn}/${match.place.replace("#", "/")}`]));
      range = place(match);
    }
    if (range) showInBoxes(range, scroller);
    // One block that could not be drawn stands there as its source, which reads otherwise than the text it was to be.
    const target = range ?? scroller.querySelector(`[data-turn="${CSS.escape(match.turn)}"]`)!;
    const y = () => target.getBoundingClientRect().top - scroller.getBoundingClientRect().top;
    const height = scroller.clientHeight;
    const wanted = y() >= UNDER_BAR && y() <= height - UNDER_BAR ? y() : height / 3;
    bring(scroller, y, wanted, view.settle);
    mark();
  };

  const go = (back: boolean, from: From | null = null) => {
    feed();
    const { current } = search.snapshot();
    search.seek(from ?? (current ? { match: current, itself: false } : inSight()), back, goTo);
  };

  const type = (text: string) => {
    setQuery(text);
    feed();
    const { current } = search.snapshot();
    search.ask(text);
    if (search.snapshot().needle === null) return goTo(null);
    search.seek(current ? { match: current, itself: true } : inSight(), false, goTo);
  };

  const show = () => {
    // Before what it takes the place of closes, so the plugin leaves the keyboard here.
    post({ type: "finding", open: true });
    closeOutline();
    const selection = getSelection()!;
    const selected = selection.isCollapsed || !view.scroller().contains(selection.anchorNode) ? "" : selection.toString();
    const text = selected.trim() !== "" && !selected.includes("\n") && selected.length <= 200 ? selected : query;
    before.current = view.scroller().contains(document.activeElement) ? document.activeElement : null;
    view.pause(true);
    flushSync(() => {
      setOpen(true);
      setQuery(text);
    });
    feed();
    search.ask(text);
    mark();
  };

  const close = () => {
    const at = place(search.snapshot().current);
    search.close();
    fed.current = null;
    view.hold(() => flushSync(() => {
      view.folds.lend([]);
      view.draw(null);
      setOpen(false);
    }), at);
    view.pause(false);
    post({ type: "jumped" });
    // The browser would go to what is out of sight.
    const [back, scroller] = [before.current, view.scroller()];
    const box = back?.isConnected && back !== scroller ? back.getBoundingClientRect() : null;
    const seen = box && box.bottom > 0 && box.top < scroller.clientHeight;
    ((seen ? back : scroller) as HTMLElement).focus({ preventScroll: true });
    post({ type: "finding", open: false });
  };

  const run = (step: FindStep) => {
    if (isEnlarged()) return;
    if (!open) show();
    if (step === 0) {
      input.current!.focus();
      input.current!.select();
    } else go(step < 0);
  };
  const leave = () => {
    if (open) close();
  };
  const calls = useRef({ run, close, leave, mark, feed });
  calls.current = { run, close, leave, mark, feed };

  useEffect(() => onFind((step) => calls.current.run(step), () => calls.current.leave()), []);

  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent) => {
      const find = (event.ctrlKey || event.metaKey) && !event.altKey && !event.shiftKey && event.key.toLowerCase() === "f";
      if (find) calls.current.run(0);
      else if (event.key === "F3") calls.current.run(event.shiftKey ? -1 : 1);
      else return;
      event.preventDefault();
    };
    addEventListener("keydown", onKeyDown);
    return () => removeEventListener("keydown", onKeyDown);
  }, []);

  useEffect(() => {
    if (!open) return;
    // Before anything else in the page takes it, as a press that ends Claude's turn.
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key !== "Escape" || event.isComposing || isEnlarged()) return;
      event.preventDefault();
      event.stopPropagation();
      calls.current.close();
    };
    addEventListener("keydown", onKeyDown, true);
    // What React writes anew, and turns that come and go, lose their marks.
    let frame = 0;
    const changes = new MutationObserver(() => {
      cancelAnimationFrame(frame);
      frame = requestAnimationFrame(() => calls.current.mark());
    });
    changes.observe(view.scroller(), { childList: true, characterData: true, subtree: true });
    return () => {
      removeEventListener("keydown", onKeyDown, true);
      changes.disconnect();
      cancelAnimationFrame(frame);
      CSS.highlights.delete(MATCHES);
      CSS.highlights.delete(CURRENT);
    };
  }, [open, view]);

  // A new thread takes the place of this one with the search open.
  const opened = useRef(false);
  opened.current = open;
  useLayoutEffect(() => () => {
    search.close();
    if (opened.current) post({ type: "finding", open: false });
  }, [search, post]);

  // An answer being written changes many times a second.
  const waiting = useRef<ReturnType<typeof setTimeout>>(undefined);
  useEffect(() => {
    if (!open || waiting.current !== undefined) return;
    waiting.current = setTimeout(() => {
      waiting.current = undefined;
      if (opened.current) calls.current.feed();
    }, PATIENCE);
  }, [open, turns, showWork]);
  useEffect(() => () => clearTimeout(waiting.current), []);

  if (!open) return null;
  const onKeyDown = (event: ReactKeyboardEvent) => {
    if (event.key !== "Enter" || event.nativeEvent.isComposing) return;
    event.preventDefault();
    go(event.shiftKey);
  };
  const { needle, position, total } = found;
  const none = needle !== null && total === 0;
  const count = needle === null ? "" : total === null ? "…" : none ? "No matches" : position === null ? `${total} ${total === 1 ? "match" : "matches"}` : `${position} of ${total}`;
  return (
    <div className="find" role="search" aria-label="Find in the conversation">
      <input ref={input} type="text" value={query} placeholder="Find in the conversation" aria-label="Find in the conversation" aria-invalid={none} spellCheck={false} autoComplete="off" onChange={(event) => type(event.target.value)} onKeyDown={onKeyDown} />
      <span className={none ? "find-count none" : "find-count"} role="status">{count}</span>
      <Button name="Previous match" keys="Shift+Enter" off={!total} run={() => go(true)}><path d="M4 10l4-4 4 4" /></Button>
      <Button name="Next match" keys="Enter" off={!total} run={() => go(false)}><path d="M4 6l4 4 4-4" /></Button>
      <Button name="Close" keys="Escape" run={close}><path d="M4.5 4.5l7 7M11.5 4.5l-7 7" /></Button>
    </div>
  );
}

function Button({ name, keys, off = false, run, children }: { name: string; keys: string; off?: boolean; run: () => void; children: React.ReactNode }) {
  return <button type="button" aria-label={name} title={`${name} (${keys})`} disabled={off} onClick={run}><svg viewBox="0 0 16 16" aria-hidden="true">{children}</svg></button>;
}
