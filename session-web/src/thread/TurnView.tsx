import { Fragment, memo, useCallback, useContext, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from "react";
import type { Item, Prompt, ToolItem, Turn } from "../protocol";
import { useActions } from "../actions";
import { placeOf } from "../find/segments";
import { LookContext } from "../look";
import { Markdown } from "../markdown/Markdown";
import { ChangedFiles } from "./ChangedFiles";
import { DiffView } from "./DiffView";
import { useFold } from "./folds";
import { Given, givenPlace } from "./Given";
import { Guard } from "./Guard";
import { PromptActions, promptMenu } from "./PromptActions";
import { ImageCount, ImageMarks, MarkedText } from "./PromptImages";
import { Revealed, RevealedContext } from "./Revealed";
import { Step } from "./Step";
import { beginning, isLong, partsOf } from "./prompt";
import { activity, clock, countLine, duration, shownItems, tookMs, toolsOf } from "./work";

export const TurnView = memo(function TurnView({ turn }: { turn: Turn }) {
  const { showWork } = useContext(LookContext);
  const firstTool = turn.items.find((item) => item.kind === "tool");
  const shown = new Set(shownItems(turn, showWork));
  const place = givenPlace(turn, showWork);
  const given = place && <Given turn={turn} />;
  const revealed = useContext(RevealedContext);
  const lastText = place === "text" ? turn.items.findLast((item) => item.kind === "text") : null;
  return (
    <>
      {turn.prompt && <PromptView turn={turn.id} prompt={turn.prompt} />}
      {turn.items.map((item) => (
        <Fragment key={item.id}>
          {showWork && item === firstTool && <Work turn={turn} given={place === "work" && given} />}
          {!showWork && revealed === `${turn.id}/${item.id}` && <Revealed>{item.kind === "tool" ? <Step turn={turn.id} tool={item} /> : <ItemView turn={turn.id} item={item} tail={null} />}</Revealed>}
          {shown.has(item) && <ItemView turn={turn.id} item={item} tail={item === lastText && given} />}
        </Fragment>
      ))}
      <Ending turn={turn} given={place === "ending" && given} />
      <ChangedFiles turn={turn} given={place === "files" && given} />
      {place === "after" && given}
    </>
  );
});

/** The height, in the text's size, a long prompt is cut at. */
const CUT_AT = 16;

function PromptView({ turn, prompt }: { turn: string; prompt: Prompt }) {
  const actions = useActions();
  return (
    <div className="prompt" onContextMenu={promptMenu(turn, actions)}>
      <h2 className="sr-only">Prompt</h2>
      <div className="prompt-meta">
        <PromptActions turn={turn} />
        {prompt.images.length > 0 && <ImageCount turn={turn} images={prompt.images} />}
        <time dateTime={prompt.time}>{clock(prompt.time)}</time>
      </div>
      <ImageMarks turn={turn} images={prompt.images}>
        {partsOf(prompt).map((part, i) => part.pasted
          ? <Pasted key={i} fold={`${turn}/prompt/${i}`} text={part.text} find={placeOf("prompt", String(i))} />
          : <Typed key={i} fold={`${turn}/prompt/${i}`} text={part.text} find={placeOf("prompt", String(i))} />)}
      </ImageMarks>
    </div>
  );
}

function Typed({ fold, text, find }: { fold: string; text: string; find: string }) {
  const long = isLong(text);
  const [all, toggle] = useFold(fold);
  const { promptMarkdown } = useContext(LookContext);
  const [ref, higher] = useHigher(long);
  return (
    <>
      <div ref={ref} data-find={find} className={all || !long ? "prompt-text" : higher ? "prompt-text short cut" : "prompt-text short"}>
        {promptMarkdown ? <Guard source={text}><Markdown text={text} streaming={false} /></Guard> : <MarkedText text={text} />}
      </div>
      {higher && <button type="button" className="more" aria-expanded={all} onClick={toggle}>{all ? "Show less" : "Show all"}</button>}
    </>
  );
}

/** Text the user pasted, always as it is, never as Markdown. Of a long one only the beginning is in the page until asked for. */
function Pasted({ fold, text, find }: { fold: string; text: string; find: string }) {
  const [all, toggle] = useFold(fold);
  const start = beginning(text);
  const lines = text.split("\n").length;
  return (
    <div className="pasted" role="group" aria-label="Pasted text">
      <div data-find={find} className={start !== null && !all ? "pasted-text cut" : "pasted-text"}>{all ? text : start ?? text}</div>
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
function ItemView({ turn, item, tail }: { turn: string; item: Item; tail: ReactNode }) {
  switch (item.kind) {
    case "text": return <Guard source={item.markdown} find={placeOf(`item ${item.id}`, "text")}><Markdown text={item.markdown} streaming={item.streaming} tail={tail} find={placeOf(`item ${item.id}`, "text")} /></Guard>;
    case "notice":
      if (item.level === "wake" || item.level === "task") return <Wake fold={`${turn}/${item.id}`} text={item.text} short={item.short} find={placeOf(`item ${item.id}`, "text")} />;
      return <div className={`notice ${item.level}`}>{item.level === "error" && <b>Error: </b>}<span data-find={placeOf(`item ${item.id}`, "text")}>{item.text}</span></div>;
    case "tool":
      return item.patch ? <DiffView turn={turn} item={item.id} patch={item.patch} find={placeOf(`diff ${item.id}`, "patch")} /> : null;
  }
}

/** What woke claude, on one line that opens to the whole of it. */
function Wake({ fold, text, short, find }: { fold: string; text: string; short: string | null; find: string }) {
  const [open, toggle] = useFold(fold);
  return <button type="button" className="wake" data-find={find} title={text} aria-expanded={open} onClick={toggle}>{open ? text : short ?? text}</button>;
}

/** The turn's tool work as one line, which opens to every step in its order. */
function Work({ turn, given }: { turn: Turn; given: ReactNode }) {
  const [open, toggle] = useFold(`${turn.id}/work`);
  const tools = toolsOf(turn);
  const took = tookMs(turn);
  const count = (state: ToolItem["state"]) => tools.filter((tool) => tool.state === state).length;
  return (
    <div className="work">
      <div className="line"><button type="button" className="fold" aria-expanded={open} onClick={toggle}>
        <span className="arrow" aria-hidden="true" />
        <span>
          {turn.state === "working" ? <>Working for <Elapsed since={turn.started} /></> : took === null ? "Worked" : `Worked ${duration(took)}`}
          {`: ${countLine(tools)}`}
          {count("error") > 0 && <span className="bad">{`, ${count("error")} failed`}</span>}
          {count("denied") > 0 && <span className="warn">{`, ${count("denied")} denied`}</span>}
        </span>
      </button>{given}</div>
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

function Ending({ turn, given }: { turn: Turn; given: ReactNode }) {
  const { showWork } = useContext(LookContext);
  if (turn.state === "done") return null;
  if (turn.state === "working") return <div className="now"><span className="pulse" aria-hidden="true" /><span>{!showWork && <>Working for <Elapsed since={turn.started} /> · </>}{activity(turn, showWork)}</span></div>;
  const took = tookMs(turn);
  const word = turn.state === "failed" ? "Failed" : "Interrupted";
  return <div className={`ending ${turn.state} line`}><span>{took === null ? word : `${word} after ${duration(took)}`}</span>{given}</div>;
}
