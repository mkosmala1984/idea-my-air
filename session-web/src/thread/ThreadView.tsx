import { useCallback, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from "react";
import { flushSync } from "react-dom";
import type { Thread } from "../store";
import type { Turn } from "../protocol";
import { LookContext, resizes as resizesTurns } from "../look";
import { Folds, FoldsContext } from "./folds";
import { KeepPlace } from "./KeepPlace";
import { Find, type Drawn, type FindView } from "../find/Find";
import { Outline } from "../outline/Outline";
import { RevealedContext } from "./Revealed";
import { watchScrollbars } from "./scrollbars";
import { TurnView } from "./TurnView";
import { showsTurn } from "./work";
import { estimate, parts, rangeAt, widened, type Range } from "./window";

/** How far beyond the viewport turns are drawn, so a scroll finds them ready. */
const OVERSCAN = 1000;
/** How near the end counts as being there, on the way down. */
const NEAR_END = 24;

/**
 * The thread in its scroller. The browser's scroll anchoring keeps the reader's place when something above it changes
 * height (a turn measured for the first time, a step that joins an open fold); this component only follows the end, and
 * only while the reader is there.
 */
export function ThreadView({ thread }: { thread: Thread }) {
  const { turns, look } = thread;
  const scroller = useRef<HTMLDivElement>(null);
  const heights = useRef(new Map<string, number>());
  /** The look [heights] were measured in. */
  const measured = useRef(look);
  const elements = useRef(new Map<string, HTMLElement>());
  /** Whether the reader is at the end, so the page follows it. */
  const atEnd = useRef(true);
  /** Whether a button is held down over the text: nothing may move under a selection being made. */
  const held = useRef(false);
  const lastTop = useRef(0);
  const keep = useRef<KeepPlace>(null);
  /** The size of the page and the height of the thread when [settle] last saw them. */
  const lastSize = useRef({ width: 0, height: 0, thread: 0 });
  const [range, setRange] = useState<Range>({ first: Math.max(0, turns.length - 3), last: turns.length - 1 });
  const [pins, setPins] = useState<{ selection: [string, string] | null; focus: string | null }>({ selection: null, focus: null });
  const [away, setAway] = useState(false);
  /** The match the search went to, or the message gone to from the list. */
  const [found, setFound] = useState<Drawn | null>(null);
  /** The search or the list of messages is open: only the reader goes to the end, and [resume] says whether it is followed again afterwards. */
  const paused = useRef(false);
  const resume = useRef(false);
  /** How many of the two pause it: one opens before the other has closed. */
  const pauses = useRef(0);
  /** What is drawn now, and whether that is what [settle] asked for last: then it goes on measuring instead of starting anew. */
  const shown = useRef({ range, away });
  shown.current = { range, away };
  const measuring = useRef(false);
  const [folds] = useState(() => new Folds(() => (atEnd.current = false)));

  if (resizesTurns(measured.current, look)) heights.current = new Map();
  measured.current = look;
  const width = scroller.current?.clientWidth ?? innerWidth;
  /** Those not shown stay in their place in the list, without height or element. */
  const shows = turns.map((turn) => showsTurn(turn, look.showWork) || turn.id === found?.turn);
  const heightOf = (turn: Turn, i: number) => !shows[i] ? 0 : heights.current.get(turn.id) ?? estimate(turn, Math.min(width, look.width ?? width), look.fontSize, look.showWork);
  const all = turns.map(heightOf);
  /** The heights as measured now, not as they were when last drawn: a smaller text would leave a gap in sight. */
  const latest = useRef(() => all);
  latest.current = () => turns.map(heightOf);

  const distance = () => {
    const el = scroller.current!;
    return el.scrollHeight - el.scrollTop - el.clientHeight;
  };

  // Who sends a prompt wants to see its answer, wherever they were reading.
  const last = turns.at(-1);
  const lastPrompt = useRef(last?.id);
  if (last?.prompt && last.id !== lastPrompt.current) {
    lastPrompt.current = last.id;
    if (!paused.current) atEnd.current = true;
  }

  /**
   * Takes the drawn turns' heights, follows the end and draws the turns the viewport came to. Turns drawn for the first time
   * have other heights than estimated, so it runs again after its own change, and then only adds turns ([widened]).
   */
  const settle = useCallback(() => {
    const el = scroller.current!;
    if (el.clientWidth !== lastSize.current.width && !atEnd.current) keep.current!.restore();
    lastSize.current = { width: el.clientWidth, height: el.clientHeight, thread: el.scrollHeight };
    for (const [id, element] of elements.current) heights.current.set(id, element.getBoundingClientRect().height);
    if (atEnd.current && !held.current) el.scrollTop = el.scrollHeight;
    else if (distance() <= 2 && !paused.current) atEnd.current = true;
    lastTop.current = el.scrollTop;
    const next = rangeAt(latest.current(), el.scrollTop - OVERSCAN, el.scrollTop + el.clientHeight + OVERSCAN);
    const was = shown.current;
    const range = measuring.current ? widened(was.range, next, latest.current().length) : next;
    const away = !atEnd.current && distance() > NEAR_END;
    measuring.current = range.first !== was.range.first || range.last !== was.range.last || away !== was.away;
    if (measuring.current) {
      setRange(range);
      setAway(away);
    }
    keep.current!.note();
  }, []);

  useLayoutEffect(settle);

  const [resizes] = useState(() => new ResizeObserver(() => flushSync(settle)));
  useEffect(() => {
    resizes.observe(scroller.current!);
    return () => resizes.disconnect();
  }, [resizes]);

  useEffect(() => watchScrollbars(scroller.current!), []);

  /** Notes where a scroll came to: up and away from the end leaves it, reaching it again follows it. */
  const scrolled = () => {
    const { scrollTop, clientWidth, clientHeight, scrollHeight } = scroller.current!;
    // Not the reader but another size moved it, as of a font that has just loaded; [settle] follows the end again.
    if (clientWidth !== lastSize.current.width || clientHeight !== lastSize.current.height || scrollHeight !== lastSize.current.thread) return;
    // The search went there, and [settle] has seen it.
    if (paused.current && scrollTop === lastTop.current) return;
    resume.current = false;
    const left = distance();
    if (scrollTop < lastTop.current && left > 2) atEnd.current = false;
    else if (left <= (scrollTop > lastTop.current ? NEAR_END : 2)) atEnd.current = true;
    lastTop.current = scrollTop;
  };

  const onScroll = () => {
    scrolled();
    // At once, or the frame of this scroll would show the gap instead of the turns.
    flushSync(settle);
  };

  useEffect(() => {
    const release = () => {
      if (!held.current) return;
      held.current = false;
      if (!getSelection()!.isCollapsed && distance() > 2) atEnd.current = false;
      settle();
    };
    // The button may be let go where the page does not hear of it.
    const onMove = (event: PointerEvent) => { if (event.buttons === 0) release(); };
    const onSelection = () => {
      const selection = getSelection()!;
      const ends = selection.isCollapsed ? [] : [selection.anchorNode, selection.focusNode].map(turnAt).filter((id) => id !== null);
      const next: [string, string] | null = ends.length === 0 ? null : [ends[0], ends.at(-1)!];
      setPins((was) => (was.selection?.join() === next?.join() ? was : { ...was, selection: next }));
    };
    addEventListener("pointerup", release);
    addEventListener("pointercancel", release);
    addEventListener("pointermove", onMove);
    document.addEventListener("selectionchange", onSelection);
    return () => {
      removeEventListener("pointerup", release);
      removeEventListener("pointercancel", release);
      removeEventListener("pointermove", onMove);
      document.removeEventListener("selectionchange", onSelection);
    };
  }, [settle]);

  const currentScroller = useCallback(() => scroller.current!, []);

  const jump = () => {
    atEnd.current = true;
    settle();
    scroller.current!.focus({ preventScroll: true });
  };

  const [findView] = useState((): FindView => ({
    folds,
    scroller: currentScroller,
    draw: setFound,
    settle: () => flushSync(settle),
    pause: (on) => {
      if (on && pauses.current === 0) resume.current = atEnd.current;
      pauses.current += on ? 1 : -1;
      paused.current = pauses.current > 0;
      atEnd.current = !paused.current && resume.current;
      if (!paused.current) flushSync(settle);
    },
    leave: () => {
      atEnd.current = false;
      resume.current = false;
    },
    hold: (change, at) => keep.current!.through(change, at),
  }));

  const attach = useCallback((id: string, element: HTMLElement) => {
    elements.current.set(id, element);
    resizes.observe(element);
    return () => {
      elements.current.delete(id);
      resizes.unobserve(element);
    };
  }, [resizes]);

  let position = 0;
  const positions = shows.map((shown) => (shown ? ++position : position));
  const working = turns.at(-1)?.state === "working";
  return (
    <FoldsContext.Provider value={folds}>
      <LookContext.Provider value={look}>
      <RevealedContext.Provider value={found?.hidden ? `${found.turn}/${found.hidden}` : null}>
      <KeepPlace ref={keep} dark={thread.dark} look={look} scroller={currentScroller}>
      <div
        ref={scroller}
        className="scroller"
        role="region"
        aria-label="Session thread"
        tabIndex={0}
        onScroll={onScroll}
        onPointerDown={(event) => (held.current = event.button === 0 && event.target !== scroller.current)}
        onFocus={(event) => {
          if (event.target !== scroller.current && event.target.matches(":focus-visible")) {
            // The browser would scroll there only after this event, when following the end has already undone it.
            event.target.scrollIntoView({ block: "nearest" });
            scrolled();
          }
          const id = turnAt(event.target);
          setPins((was) => (was.focus === id ? was : { ...was, focus: id }));
        }}
      >
        <div className="thread" role="feed" aria-busy={working}>
          {parts(all, drawn(turns, shows.lastIndexOf(true), range, pins, found?.turn ?? null)).map((part) => {
            if ("gap" in part) return <div key={`gap after ${part.after}`} role="presentation" data-gap style={{ height: part.gap }} />;
            const turn = turns[part.turn];
            if (!shows[part.turn]) return null;
            return (
              <Slot key={turn.id} id={turn.id} position={positions[part.turn]} count={positions.at(-1)!} label={labelOf(turn)} prompted={turn.prompt !== null} attach={attach}>
                <TurnView turn={turn} />
              </Slot>
            );
          })}
        </div>
      </div>
      </KeepPlace>
      </RevealedContext.Provider>
      </LookContext.Provider>
      {away && <button type="button" className="jump" onClick={jump}>Jump to latest <span aria-hidden="true">↓</span></button>}
      <Find thread={thread} view={findView} />
      <Outline thread={thread} view={findView} />
    </FoldsContext.Provider>
  );
}

function Slot({ id, position, count, label, prompted, attach, children }: {
  id: string; position: number; count: number; label: string; prompted: boolean; attach: (id: string, element: HTMLElement) => () => void; children: ReactNode;
}) {
  const ref = useRef<HTMLElement>(null);
  useLayoutEffect(() => attach(id, ref.current!), [id, attach]);
  return <article ref={ref} className={prompted ? "turn prompted" : "turn"} data-turn={id} aria-posinset={position} aria-setsize={count} aria-label={label}>{children}</article>;
}

/** [end], the last turn that shows, is always drawn, and so is what the reader selected or has the keyboard in, and what the search [found]. */
function drawn(turns: readonly Turn[], end: number, range: Range, pins: { selection: [string, string] | null; focus: string | null }, found: string | null): Range[] {
  const ranges = [range, { first: end, last: end }];
  const at = (id: string) => turns.findIndex((turn) => turn.id === id);
  if (pins.selection) {
    const [a, b] = pins.selection.map(at);
    ranges.push({ first: Math.min(a, b), last: Math.max(a, b) });
  }
  if (pins.focus !== null) ranges.push({ first: at(pins.focus), last: at(pins.focus) });
  if (found !== null) ranges.push({ first: at(found), last: at(found) });
  return ranges;
}

function turnAt(node: Node | null): string | null {
  const element = node instanceof Element ? node : node?.parentElement;
  return element?.closest<HTMLElement>("[data-turn]")?.dataset.turn ?? null;
}

function labelOf(turn: Turn): string {
  return turn.prompt ? `Prompt: ${turn.prompt.text.slice(0, 80)}` : "Continued without a prompt";
}
