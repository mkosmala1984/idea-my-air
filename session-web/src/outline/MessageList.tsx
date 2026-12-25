import { memo, useLayoutEffect, useMemo, useRef, useState, type FocusEvent, type KeyboardEvent, type Ref } from "react";
import { moment } from "../thread/work";
import { dayName, hourOf, rowsOf, type Entry, type Message, type Row } from "./entries";

const PAGE = 8;

/**
 * The open list: a field that narrows it and keeps the keyboard, and below it the messages. [reading] is the one at the
 * place being read. An answer being written changes none of what it is given, so it is not drawn for that.
 */
export const MessageList = memo(function MessageList({ ref, entries, reading, choose, left }: {
  ref: Ref<HTMLDivElement>; entries: readonly Entry[]; reading: string | null; choose: (turn: string) => void;
  /** Something else in the page, [to], took the focus. */
  left: (to: Element) => void;
}) {
  const [query, setQuery] = useState("");
  /** The message the arrows went to; null for the one that offers itself. */
  const [picked, setPicked] = useState<string | null>(null);
  const input = useRef<HTMLInputElement>(null);
  const rows = useMemo(() => rowsOf(entries, query), [entries, query]);
  const messages = useMemo(() => rows.flatMap((row) => (row.kind === "message" ? [row.message.turn] : [])), [rows]);
  const offered = query.trim() === "" ? reading : null;
  const active = [picked, offered].find((turn) => turn !== null && messages.includes(turn)) ?? messages[0] ?? null;

  useLayoutEffect(() => input.current!.focus(), []);

  // Only for another message to choose, never because the thread grew: the list stays where the user has it.
  const fresh = useRef(true);
  useLayoutEffect(() => {
    const row = active === null ? null : document.getElementById(idOf(active));
    if (row) intoSight(row, fresh.current);
    fresh.current = false;
  }, [active, query]);

  const onKeyDown = (event: KeyboardEvent) => {
    if (event.nativeEvent.isComposing) return;
    const step = { ArrowDown: 1, ArrowUp: -1, PageDown: PAGE, PageUp: -PAGE }[event.key];
    // Tab stays here too: there is nothing else to go to.
    if (step === undefined && event.key !== "Enter" && event.key !== "Tab") return;
    event.preventDefault();
    if (active === null) return;
    if (step !== undefined) setPicked(messages[Math.max(0, Math.min(messages.length - 1, messages.indexOf(active) + step))]);
    else if (event.key === "Enter") choose(active);
  };

  const onBlur = ({ relatedTarget: to, currentTarget: panel }: FocusEvent) => {
    if (to !== null && !panel.contains(to)) left(to as Element);
  };

  return (
    <div ref={ref} className="outline" role="dialog" aria-label="Your messages" onBlur={onBlur} onMouseDown={(event) => event.target !== input.current && event.preventDefault()}>
      <input
        ref={input} type="text" role="combobox" value={query} placeholder="Find in your messages" aria-label="Find in your messages" aria-expanded="true" aria-controls="outline-list"
        aria-activedescendant={active === null ? undefined : idOf(active)} spellCheck={false} autoComplete="off" onKeyDown={onKeyDown}
        onChange={(event) => {
          setQuery(event.target.value);
          setPicked(null);
        }}
      />
      {messages.length === 0 && <div className="outline-none" role="status">{query.trim() === "" ? "No messages yet" : "No matches"}</div>}
      <Rows rows={rows} active={active} reading={reading} choose={choose} />
    </div>
  );
});

const idOf = (turn: string) => `outline-${turn}`;

/** Scrolls the list alone, until [row] is in sight, or in the middle when it has just [opened]. */
function intoSight(row: HTMLElement, opened: boolean) {
  const list = row.parentElement!;
  const top = row.offsetTop;
  const bottom = top + row.offsetHeight;
  if (opened) list.scrollTop = (top + bottom - list.clientHeight) / 2;
  else if (top < list.scrollTop) list.scrollTop = top;
  else if (bottom > list.scrollTop + list.clientHeight) list.scrollTop = bottom - list.clientHeight;
}

const Rows = memo(function Rows({ rows, active, reading, choose }: { rows: Row[]; active: string | null; reading: string | null; choose: (turn: string) => void }) {
  return (
    <div id="outline-list" className="outline-list" role="listbox" aria-label="Your messages">
      {rows.map((row) => {
        if (row.kind === "day") return <div key={row.key} className="outline-day" role="presentation">{dayName(row.day)}</div>;
        if (row.kind === "compaction") return <div key={row.key} className="outline-compaction" role="presentation" title="Claude knows what was said before from a summary only">Compacted</div>;
        const { turn } = row.message;
        return <MessageRow key={row.key} message={row.message} line={row.line} active={turn === active} reading={turn === reading} choose={choose} />;
      })}
    </div>
  );
});

const MessageRow = memo(function MessageRow({ message: { turn, time, images, pasted }, line, active, reading, choose }: { message: Message; line: string; active: boolean; reading: boolean; choose: (turn: string) => void }) {
  const pictures = images === 1 ? "1 image" : `${images} images`;
  return (
    <div id={idOf(turn)} className="outline-row" role="option" aria-selected={active} aria-current={reading ? "location" : undefined} onClick={() => choose(turn)}>
      <time dateTime={time} title={moment(time)}>{hourOf(time)}</time>
      <span className={line === "" ? "outline-line wordless" : "outline-line"}>{line === "" ? pictures : line}</span>
      {pasted && <span className="outline-mark" title="Pasted text"><span className="sr-only">Pasted text</span><svg viewBox="0 0 16 16" aria-hidden="true"><path d="M5.5 3H4v10.5h8V3h-1.5M5.5 2h5v2.5h-5zM6 7.5h4M6 10h4" /></svg></span>}
      {images > 0 && <span className="outline-mark" title={pictures}><span className="sr-only">{pictures}</span><svg viewBox="0 0 16 16" aria-hidden="true"><path d="M2.5 3.5h11v9h-11zM2.5 11l3-3 2.5 2.5 2-2 3.5 3.5M10.5 6h.01" /></svg>{images > 1 && <span aria-hidden="true">{images}</span>}</span>}
    </div>
  );
});
