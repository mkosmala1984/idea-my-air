import type { Item, Turn } from "../protocol";
import { clock, moment, duration, shownItems, tookMs, toolsOf } from "./work";

/**
 * Where the time of an answer stands: in the line the turn ends with, beside its last text, on the work line of one
 * without any or on that of the files it changed; "after" is below all else. Null while claude works.
 */
export type GivenPlace = "text" | "work" | "ending" | "files" | "after" | null;

export function givenPlace(turn: Turn, showWork: boolean): GivenPlace {
  if (turn.state === "working" || turn.ended === null) return null;
  if (turn.state !== "done") return "ending";
  if (turn.changes) return "files";
  const isText = (item: Item) => item.kind === "text" && item.markdown.trim() !== "";
  const text = turn.items.findLastIndex(isText);
  if (text < 0) return showWork && toolsOf(turn).length > 0 ? "work" : "after";
  const shown = shownItems(turn, showWork);
  if (shown.length > shown.findLastIndex(isText) + 1) return "after";
  return showWork && turn.items.findIndex((item) => item.kind === "tool") > text ? "work" : "text";
}

/**
 * When the turn ended. A float at the end of a line stands on it at the right where there is room, and else hangs in the
 * room every turn leaves after itself, so it covers nothing and takes no height.
 */
export function Given({ turn }: { turn: Turn }) {
  const ended = turn.ended!;
  const word = turn.state === "done" ? "Answered" : "Ended";
  return <time className="given" dateTime={ended} title={`${word} ${moment(ended)}, after ${duration(tookMs(turn)!)}`}><span className="sr-only">{word} </span>{clock(ended)}</time>;
}
