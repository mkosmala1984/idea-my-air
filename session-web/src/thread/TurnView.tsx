import { Fragment, memo, useCallback, useContext, useEffect, useLayoutEffect, useRef, useState } from "react";
import type { Item, Prompt, ToolItem, Turn } from "../protocol";
import { LookContext } from "../look";
import { Markdown } from "../markdown/Markdown";
import { DiffView } from "./DiffView";
import { useFold } from "./folds";
import { Guard } from "./Guard";
import { Step } from "./Step";
import { beginning, isLong, partsOf } from "./prompt";
import { activity, clock, countLine, duration, tookMs, toolsOf } from "./work";

export const TurnView = memo(function TurnView({ turn }: { turn: Turn }) {
  const firstTool = turn.items.findIndex((item) => item.kind === "tool");
  return (
    <>
      {turn.prompt && <PromptView turn={turn.id} prompt={turn.prompt} />}
      {turn.items.map((item, i) => (
        <Fragment key={item.id}>
          {i === firstTool && <Work turn={turn} />}
          <ItemView turn={turn.id} item={item} />
        </Fragment>
      ))}
      <Ending turn={turn} />
    </>
  );
});

/** The height, in the text's size, a long prompt is cut at. */
const CUT_AT = 16;

function PromptView({ turn, prompt }: { turn: string; prompt: Prompt }) {
  return (
    <div className="prompt">
      <h2 className="sr-only">Prompt</h2>
      <div className="prompt-meta">
        {prompt.images > 0 && <span>{prompt.images} {prompt.images === 1 ? "image" : "images"}</span>}
        <time dateTime={prompt.time}>{clock(prompt.time)}</time>
      </div>
      {partsOf(prompt).map((part, i) => part.pasted
        ? <Pasted key={i} fold={`${turn}/prompt/${i}`} text={part.text} />
        : <Typed key={i} fold={`${turn}/prompt/${i}`} text={part.text} />)}
    </div>
  );
}

function Typed({ fold, text }: { fold: string; text: string }) {
  const long = isLong(text);
  const [all, toggle] = useFold(fold);
  const { promptMarkdown } = useContext(LookContext);
  const [ref, higher] = useHigher(long);
  return (
    <>
      <div ref={ref} className={all || !long ? "prompt-text" : higher ? "prompt-text short cut" : "prompt-text short"}>
        {promptMarkdown ? <Guard source={text}><Markdown text={text} streaming={false} /></Guard> : text}
      </div>
      {higher && <button type="button" className="more" aria-expanded={all} onClick={toggle}>{all ? "Show less" : "Show all"}</button>}
    </>
  );
}

/** Text the user pasted, always as it is, never as Markdown. Of a long one only the beginning is in the page until asked for. */
function Pasted({ fold, text }: { fold: string; text: string }) {
  const [all, toggle] = useFold(fold);
  const start = beginning(text);
  const lines = text.split("\n").length;
  return (
    <div className="pasted" role="group" aria-label="Pasted text">
      <div className={start !== null && !all ? "pasted-text cut" : "pasted-text"}>{all ? text : start ?? text}</div>
      {start !== null && <button type="button" className="more" aria-expanded={all} onClick={toggle}>{all ? "Show less" : lines === 1 ? "Show the whole line" : `Show all ${lines} lines`}</button>}
    </div>
  );
}

/** Whether a [long] text is higher than [CUT_AT] in the column as wide as it is now; in a wide one it may fit. */
function useHigher(long: boolean) {
  const ref = useRef<HTMLDivElement>(null);
  const [higher, setHigher] = useState(false);
  const measure = useCallback(() => {
    if (long) setHigher(ref.current!.scrollHeight > CUT_AT * parseFloat(getComputedStyle(document.documentElement).fontSize) + 1);
  }, [long]);
  // Before the thread measures its turns.
  useLayoutEffect(measure);
  useEffect(() => {
    if (!long) return;
    const resizes = new ResizeObserver(measure);
    resizes.observe(ref.current!);
    return () => resizes.disconnect();
  }, [long, measure]);
  return [ref, long && higher] as const;
}

/** What stands in the thread itself: of the tool work only the edits made, the rest is in [Work]. */
function ItemView({ turn, item }: { turn: string; item: Item }) {
  switch (item.kind) {
    case "text": return <Guard source={item.markdown}><Markdown text={item.markdown} streaming={item.streaming} /></Guard>;
    case "notice":
      if (item.level === "wake") return <Wake fold={`${turn}/${item.id}`} text={item.text} />;
      return <div className={`notice ${item.level}`}>{item.level === "error" && <b>Error: </b>}{item.text}</div>;
    case "tool":
      return item.patch && item.state === "done" ? <DiffView turn={turn} item={item.id} patch={item.patch} /> : null;
  }
}

/** What woke claude, on one line that opens where it does not fit. */
function Wake({ fold, text }: { fold: string; text: string }) {
  const [open, toggle] = useFold(fold);
  return <button type="button" className="wake" title={text} aria-expanded={open} onClick={toggle}>{text}</button>;
}

/** The turn's tool work as one line, which opens to every step in its order. */
function Work({ turn }: { turn: Turn }) {
  const [open, toggle] = useFold(`${turn.id}/work`);
  const tools = toolsOf(turn);
  const took = tookMs(turn);
  const count = (state: ToolItem["state"]) => tools.filter((tool) => tool.state === state).length;
  return (
    <div className="work">
      <button type="button" className="fold" aria-expanded={open} onClick={toggle}>
        <span className="arrow" aria-hidden="true" />
        <span>
          {turn.state === "working" ? <>Working for <Elapsed since={turn.started} /></> : took === null ? "Worked" : `Worked ${duration(took)}`}
          {`: ${countLine(tools)}`}
          {count("error") > 0 && <span className="bad">{`, ${count("error")} failed`}</span>}
          {count("denied") > 0 && <span className="warn">{`, ${count("denied")} denied`}</span>}
        </span>
      </button>
      {open && <div className="steps">{tools.map((tool) => <Step key={tool.id} turn={turn.id} tool={tool} />)}</div>}
    </div>
  );
}

function Elapsed({ since }: { since: string }) {
  const [now, setNow] = useState(Date.now);
  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(timer);
  }, []);
  return <span className="elapsed">{duration(now - Date.parse(since))}</span>;
}

function Ending({ turn }: { turn: Turn }) {
  if (turn.state === "done") return null;
  if (turn.state === "working") return <div className="now"><span className="pulse" aria-hidden="true" /><span>{activity(turn)}</span></div>;
  const took = tookMs(turn);
  const word = turn.state === "failed" ? "Failed" : "Interrupted";
  return <div className={`ending ${turn.state}`}>{took === null ? word : `${word} after ${duration(took)}`}</div>;
}
