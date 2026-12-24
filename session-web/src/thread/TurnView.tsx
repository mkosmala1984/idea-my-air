import { Fragment, memo, useCallback, useContext, useEffect, useLayoutEffect, useRef, useState } from "react";
import type { Item, Prompt, ToolItem, Turn } from "../protocol";
import { LookContext } from "../look";
import { Markdown } from "../markdown/Markdown";
import { DiffView } from "./DiffView";
import { useFold } from "./folds";
import { Guard } from "./Guard";
import { Step } from "./Step";
import { activity, clock, countLine, duration, isLong, tookMs, toolsOf } from "./work";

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
  const long = isLong(prompt.text);
  const [all, toggle] = useFold(`${turn}/prompt`);
  const { promptMarkdown } = useContext(LookContext);
  const [text, higher] = useHigher(long);
  return (
    <div className="prompt">
      <h2 className="sr-only">Prompt</h2>
      <div className="prompt-meta">
        {prompt.images > 0 && <span>{prompt.images} {prompt.images === 1 ? "image" : "images"}</span>}
        <time dateTime={prompt.time}>{clock(prompt.time)}</time>
      </div>
      <div ref={text} className={all || !long ? "prompt-text" : higher ? "prompt-text short cut" : "prompt-text short"}>
        {promptMarkdown ? <Guard source={prompt.text}><Markdown text={prompt.text} streaming={false} /></Guard> : prompt.text}
      </div>
      {higher && <button type="button" className="more" aria-expanded={all} onClick={toggle}>{all ? "Show less" : "Show all"}</button>}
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

/** What stands in the thread itself: of the tool work only what the reader should not miss, the rest is in [Work]. */
function ItemView({ turn, item }: { turn: string; item: Item }) {
  switch (item.kind) {
    case "text": return <Guard source={item.markdown}><Markdown text={item.markdown} streaming={item.streaming} /></Guard>;
    case "notice": return <div className={`notice ${item.level}`}>{item.level === "error" && <b>Error: </b>}{item.text}</div>;
    case "tool":
      if (item.state === "error") return <div className="failed-step"><Step turn={turn} tool={item} place="thread" byDefault /></div>;
      return item.patch && item.state !== "denied" ? <DiffView turn={turn} item={item.id} patch={item.patch} /> : null;
  }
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
      {open && <div className="steps">{tools.map((tool) => <Step key={tool.id} turn={turn.id} tool={tool} place="work" />)}</div>}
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
