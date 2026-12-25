import { useCallback, useEffect, useLayoutEffect, useRef, useState } from "react";
import { flushSync } from "react-dom";
import { useActions } from "../actions";
import { isEnlarged } from "../figures";
import { closeFind } from "../find/ask";
import type { FindView } from "../find/Find";
import type { Thread } from "../store";
import { bring } from "../thread/bring";
import { onOutline } from "./ask";
import { entriesOf, unlessSame, type Entry } from "./entries";
import { MessageList } from "./MessageList";
import "./outline.css";

/** What the list needs of the thread that shows it. */
export type OutlineView = Pick<FindView, "scroller" | "draw" | "settle" | "pause" | "leave">;

/** How the list closes: the keyboard goes "back" to where it was, the search takes its place ("replaced"), or the user went "elsewhere". */
type Closing = "back" | "replaced" | "elsewhere";

const NONE: readonly Entry[] = [];
/** The room above a message gone to, in the text's size: its time stands there. */
const ROOM_ABOVE = 1.8;
/** How far below the top the line being read is, in px, in a page high enough. */
const READING = 120;
const MARK_MS = 1600;
/** In the IDE's browser the page loses the keyboard and gets it back at once whenever the plugin gives it to the page, in ms. */
const BACK_AGAIN = 250;

/** The button at the thread's edge and the list of the user's messages it opens, with the way to each of them. */
export function Outline({ thread: { turns }, view }: { thread: Thread; view: OutlineView }) {
  const { post } = useActions();
  const [open, setOpen] = useState(false);
  /** The message at or above the line being read, while the list is open. */
  const [reading, setReading] = useState<string | null>(null);
  const button = useRef<HTMLButtonElement>(null);
  const list = useRef<HTMLDivElement>(null);
  /** What had the focus in the page before the list. */
  const before = useRef<Element | null>(null);
  /** The message last gone to and where the page stood then: near the end one cannot come up to the top. */
  const chosen = useRef<{ turn: string; top: number } | null>(null);
  const latest = useRef(turns);
  latest.current = turns;
  const entries = useRef(NONE);
  entries.current = open ? unlessSame(entries.current, entriesOf(turns)) : NONE;

  const readingNow = (): string | null => {
    const scroller = view.scroller();
    if (chosen.current?.top === scroller.scrollTop) return chosen.current.turn;
    const { current: turns } = latest;
    const before = (index: number) => turns.slice(0, index + 1).findLast((turn) => turn.prompt !== null)?.id ?? null;
    // Several short turns may stand above the end; who is there reads the last one.
    if (scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight <= 2) return before(turns.length - 1);
    const line = scroller.getBoundingClientRect().top + Math.min(READING, scroller.clientHeight / 4);
    const here = [...scroller.querySelectorAll<HTMLElement>("[data-turn]")].find((turn) => turn.getBoundingClientRect().bottom > line);
    return before(here ? turns.findIndex((turn) => turn.id === here.dataset.turn) : turns.length - 1);
  };

  const show = () => {
    // Before what it takes the place of closes, so the plugin leaves the keyboard here.
    post({ type: "outlining", open: true, back: false });
    closeFind();
    before.current = view.scroller().contains(document.activeElement) ? document.activeElement : null;
    const here = readingNow();
    view.pause(true);
    flushSync(() => {
      setReading(here);
      setOpen(true);
    });
  };

  const close = (how: Closing) => {
    flushSync(() => setOpen(false));
    view.pause(false);
    if (how !== "elsewhere") {
      // The browser would go to what is out of sight.
      const scroller = view.scroller();
      const box = before.current?.isConnected && before.current !== scroller ? before.current.getBoundingClientRect() : null;
      const seen = box && box.bottom > 0 && box.top < scroller.clientHeight;
      ((seen ? before.current : scroller) as HTMLElement).focus({ preventScroll: true });
    }
    post({ type: "outlining", open: false, back: how === "back" });
  };

  const goTo = (turn: string) => {
    const scroller = view.scroller();
    view.leave();
    flushSync(() => view.draw({ turn, hidden: null }));
    const prompt = scroller.querySelector<HTMLElement>(`[data-turn="${CSS.escape(turn)}"] .prompt`)!;
    const room = ROOM_ABOVE * parseFloat(getComputedStyle(document.documentElement).fontSize);
    bring(scroller, () => prompt.getBoundingClientRect().top - scroller.getBoundingClientRect().top, room, view.settle);
    // It is in sight now and stays drawn for that.
    flushSync(() => view.draw(null));
    // The IDE's browser may leave the place before on the screen.
    post({ type: "jumped" });
    before.current = null;
    close("back");
    chosen.current = { turn, top: scroller.scrollTop };
    const marked = { outline: "2px solid var(--acc)", outlineOffset: "3px" };
    prompt.animate([marked, { ...marked, offset: 0.5 }, { ...marked, outlineColor: "transparent" }], MARK_MS);
  };

  const toggle = () => {
    if (open) close("back");
    else if (!isEnlarged()) show();
  };

  /** Closes the list if it is open still: one step may bring several reasons to. */
  const leave = (how: Closing) => {
    if (open) close(how);
  };

  const calls = useRef({ toggle, leave, goTo, readingNow, open });
  calls.current = { toggle, leave, goTo, readingNow, open };
  const choose = useCallback((turn: string) => calls.current.goTo(turn), []);

  useEffect(() => onOutline(() => calls.current.toggle(), () => calls.current.leave("replaced")), []);

  useEffect(() => {
    if (!open) return;
    // Before anything else in the page takes it, as a press that ends Claude's turn.
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key !== "Escape" || event.isComposing) return;
      event.preventDefault();
      event.stopPropagation();
      calls.current.leave("back");
    };
    const onPointerDown = (event: PointerEvent) => {
      if ([list, button].some(({ current }) => current?.contains(event.target as Node))) return;
      // What is being clicked must not move away under the pointer.
      view.leave();
      calls.current.leave("elsewhere");
    };
    let away: ReturnType<typeof setTimeout> | undefined;
    const onBlur = () => {
      clearTimeout(away);
      away = setTimeout(() => {
        if (!document.hasFocus()) calls.current.leave("elsewhere");
      }, BACK_AGAIN);
    };
    let frame = 0;
    const onScroll = () => {
      cancelAnimationFrame(frame);
      frame = requestAnimationFrame(() => setReading(calls.current.readingNow()));
    };
    const scroller = view.scroller();
    addEventListener("keydown", onKeyDown, true);
    addEventListener("pointerdown", onPointerDown, true);
    addEventListener("blur", onBlur);
    scroller.addEventListener("scroll", onScroll);
    return () => {
      removeEventListener("keydown", onKeyDown, true);
      removeEventListener("pointerdown", onPointerDown, true);
      removeEventListener("blur", onBlur);
      scroller.removeEventListener("scroll", onScroll);
      clearTimeout(away);
      cancelAnimationFrame(frame);
    };
  }, [open, view]);

  // A new thread takes the place of this one with the list open.
  useLayoutEffect(() => () => {
    if (calls.current.open) post({ type: "outlining", open: false, back: false });
  }, [post]);

  if (!open && !turns.some((turn) => turn.prompt)) return null;
  return (
    <>
      <button ref={button} type="button" className="outline-button" aria-label="Your messages" title="Your messages in this session" aria-haspopup="dialog" aria-expanded={open} onClick={toggle}>
        <svg viewBox="0 0 16 16" aria-hidden="true"><path d="M2.5 4h.01M2.5 8h.01M2.5 12h.01M5.5 4h8M5.5 8h8M5.5 12h5" /></svg>
      </button>
      {open && <MessageList ref={list} entries={entries.current} reading={reading} choose={choose} />}
    </>
  );
}
