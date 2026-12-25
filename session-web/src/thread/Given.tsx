import type { Turn } from "../protocol";
import { clock, moment, duration, showsInThread, tookMs, toolsOf } from "./work";

/**
 * Where the time of an answer stands: in the line the turn ends with, beside its last text or on the work line of one
 * without any; "after" is below all else. Null while claude works.
 */
export type GivenPlace = "text" | "work" | "ending" | "after" | null;

export function givenPlace(turn: Turn): GivenPlace {
  if (turn.state === "working" || turn.ended === null) return null;
  if (turn.state !== "done") return "ending";
  const text = turn.items.findLastIndex((item) => item.kind === "text" && item.markdown.trim() !== "");
  if (text < 0) return toolsOf(turn).length > 0 ? "work" : "after";
  if (turn.items.slice(text + 1).some(showsInThread)) return "after";
  return turn.items.findIndex((item) => item.kind === "tool") > text ? "work" : "text";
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
