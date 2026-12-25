// What the list of the user's messages shows, from the thread's model alone: the page need not have drawn any of it.
import { plain } from "../find/match";
import type { Prompt, Turn } from "../protocol";
import { partsOf } from "../thread/prompt";

/** A message of the user's. [line] is the first one with words, those typed before those pasted; empty for images alone. */
export interface Message { turn: string; time: string; text: string; line: string; images: number; pasted: boolean }
/** From here on claude knows what was said before from a summary only; [compacted] names the notice that says so. */
export interface Compaction { compacted: string }
export type Entry = Message | Compaction;

/** What stands in the list from top to bottom. */
export type Row = { kind: "day"; key: string; day: string } | { kind: "compaction"; key: string } | { kind: "message"; key: string; message: Message; line: string };

/** Of a line longer than any list is wide. */
const MAX_LINE = 300;
/** How much stands before a match far into its line. */
const BEFORE_MATCH = 30;

const kept = new WeakMap<Prompt, Message>();

function messageOf(turn: string, prompt: Prompt): Message {
  const known = kept.get(prompt);
  if (known) return known;
  const parts = partsOf(prompt);
  const lines = [...parts.filter((part) => !part.pasted), ...parts.filter((part) => part.pasted)].map((part) => firstLine(part.text));
  const message = { turn, time: prompt.time, text: prompt.text, line: lines.find((line) => line !== "") ?? "", images: prompt.images.length, pasted: prompt.pastes.length > 0 };
  kept.set(prompt, message);
  return message;
}

function firstLine(text: string): string {
  return cut(/\S.*/.exec(text)?.[0] ?? "");
}

/** Not in the middle of a character of two units. */
function cut(line: string): string {
  return line.slice(0, MAX_LINE).replace(/[\uD800-\uDBFF]$/, "").trimEnd();
}

/** Every message of the user's in [turns] and every compaction, in the thread's order. A turn without a prompt was begun by something else. */
export function entriesOf(turns: readonly Turn[]): Entry[] {
  const entries: Entry[] = [];
  for (const turn of turns) {
    if (turn.prompt) entries.push(messageOf(turn.id, turn.prompt));
    for (const item of turn.items) if (item.kind === "notice" && item.level === "compact") entries.push({ compacted: item.id });
  }
  return entries;
}

/** [now], or [was] when both say the same: an answer being written changes the thread many times a second, and the list not at all. */
export function unlessSame(was: readonly Entry[], now: readonly Entry[]): readonly Entry[] {
  return was.length === now.length && now.every((entry, i) => same(was[i], entry)) ? was : now;
}

function same(a: Entry, b: Entry): boolean {
  if (a === b) return true;
  if ("compacted" in a || "compacted" in b) return "compacted" in a && "compacted" in b && a.compacted === b.compacted;
  return a.turn === b.turn && a.time === b.time && a.images === b.images && a.pasted === b.pasted && a.text === b.text;
}

/** The rows for [query]: its messages, each day named when the conversation has several, and without a query the compactions. */
export function rowsOf(entries: readonly Entry[], query: string): Row[] {
  const needle = plain(query.trim());
  const days = new Set(entries.flatMap((entry) => ("turn" in entry ? [dayOf(entry.time)] : [])));
  const rows: Row[] = [];
  let day = "";
  for (const entry of entries) {
    if ("compacted" in entry) {
      if (needle === "" && rows.at(-1)?.kind !== "compaction") rows.push({ kind: "compaction", key: `compaction ${entry.compacted}` });
      continue;
    }
    const line = needle === "" ? entry.line : lineWith(entry, needle);
    if (line === null) continue;
    if (days.size > 1 && dayOf(entry.time) !== day) rows.push({ kind: "day", key: `day ${entry.turn}`, day: entry.time });
    day = dayOf(entry.time);
    rows.push({ kind: "message", key: entry.turn, message: entry, line });
  }
  return rows;
}

/** The first line of [message] when [needle] is in it, or else the one that has it, from shortly before a match far into it; null when none does. */
function lineWith(message: Message, needle: string): string | null {
  const first = plain(message.line).indexOf(needle);
  if (first >= 0) return from(message.line, first);
  const at = plain(message.text).indexOf(needle);
  if (at < 0) return null;
  const start = message.text.lastIndexOf("\n", at - 1) + 1;
  const end = message.text.indexOf("\n", at);
  return from(message.text.slice(start, end < 0 ? undefined : end), at - start);
}

function from(line: string, match: number): string {
  return match <= BEFORE_MATCH * 2 ? cut(line.trimStart()) : `…${cut(line.slice(match - BEFORE_MATCH).replace(/^[\uDC00-\uDFFF]/, ""))}`;
}

const dayOf = (time: string) => new Date(time).toDateString();

const HOUR = new Intl.DateTimeFormat("en-GB", { hour: "2-digit", minute: "2-digit" });

export const hourOf = (time: string) => HOUR.format(new Date(time));

/** "Thursday 24 December", with the year when it is not [now]'s. */
export function dayName(time: string, now = new Date()): string {
  const at = new Date(time);
  return at.toLocaleDateString("en-GB", { weekday: "long", day: "numeric", month: "long", year: at.getFullYear() === now.getFullYear() ? undefined : "numeric" });
}
