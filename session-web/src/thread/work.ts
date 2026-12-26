// What a turn's tool work comes to in words: the folded line, the line of what runs now, times.
import type { Item, ToolItem, Turn } from "../protocol";

/** [alone] is [doing] without the tool's name and what it works on. */
interface Kind { one: string; many: string; doing: string; alone: string }

const READ: Kind = { one: "read", many: "reads", doing: "Reading", alone: "Reading a file" };
const SEARCH: Kind = { one: "search", many: "searches", doing: "Searching", alone: "Searching" };
const COMMAND: Kind = { one: "command", many: "commands", doing: "Running", alone: "Running a command" };
const EDIT: Kind = { one: "edit", many: "edits", doing: "Editing", alone: "Editing a file" };
const WEB: Kind = { one: "web lookup", many: "web lookups", doing: "Looking up", alone: "Looking something up on the web" };
const AGENT: Kind = { one: "agent", many: "agents", doing: "Waiting for agent", alone: "Waiting for an agent" };
const OTHER: Kind = { one: "other tool call", many: "other tool calls", doing: "Using", alone: "Using a tool" };

/** The tools with a word of their own; any other, an MCP server's above all, is a tool call. */
const KINDS: Record<string, Kind> = {
  Read: READ, Grep: SEARCH, Glob: SEARCH, Bash: COMMAND, PowerShell: COMMAND, Edit: EDIT, MultiEdit: EDIT, Write: EDIT,
  NotebookEdit: EDIT, WebFetch: WEB, WebSearch: WEB, Task: AGENT, Agent: AGENT,
};
const ORDER = [READ, SEARCH, EDIT, COMMAND, WEB, AGENT, OTHER];

function kindOf(tool: ToolItem): Kind {
  return Object.hasOwn(KINDS, tool.name) ? KINDS[tool.name] : OTHER;
}

export function toolsOf(turn: Turn): ToolItem[] {
  return turn.items.filter((item) => item.kind === "tool");
}

/** "6 reads, 2 commands"; what failed or was denied is counted here too and marked apart. */
export function countLine(tools: ToolItem[]): string {
  const kinds = tools.map(kindOf);
  return ORDER.map((kind) => [kind, kinds.filter((k) => k === kind).length] as const)
    .filter(([, n]) => n > 0)
    .map(([kind, n]) => `${n} ${n === 1 ? kind.one : kind.many}`)
    .join(", ");
}

/** Whether [item] stands in the thread itself and not only in the turn's tool work. */
export function showsInThread(item: Item): boolean {
  return item.kind !== "tool" || item.patch !== null && item.state === "done";
}

/** The items of [turn] that stand in the thread; without [showWork] neither the line of its tool work does nor a task that ended. */
export function shownItems(turn: Turn, showWork: boolean): Item[] {
  return turn.items.filter((item) => showsInThread(item) && (showWork || item.kind !== "notice" || item.level !== "task"));
}

/** Whether anything of [turn] shows. One that only worked with tools does not while claude's work is hidden. */
export function showsTurn(turn: Turn, showWork: boolean): boolean {
  return showWork || turn.prompt !== null || turn.state !== "done" || turn.changes !== null || shownItems(turn, false).some((item) => item.kind !== "text" || item.markdown.trim() !== "");
}

/** What the turn does at this moment; without [showWork] only the kind of it. */
export function activity(turn: Turn, showWork: boolean): string {
  const running = toolsOf(turn).filter((tool) => tool.state === "running");
  const tool = running.at(-1);
  if (tool) {
    const kind = kindOf(tool);
    if (!showWork) return kind.alone;
    const what = `${kind.doing} ${kind === OTHER ? `${tool.name} ` : ""}${tool.summary}`.trim();
    return running.length > 1 ? `${what} and ${running.length - 1} more` : what;
  }
  const last = turn.items.at(-1);
  return last?.kind === "text" && last.streaming ? "Writing" : "Thinking";
}

/** How long a turn that has ended took, or null when its end is not known. */
export function tookMs(turn: Turn): number | null {
  return turn.ended === null ? null : Date.parse(turn.ended) - Date.parse(turn.started);
}

/** "48 s", "3 min 5 s", "1 h 12 min". */
export function duration(ms: number): string {
  const seconds = Math.max(0, Math.round(ms / 1000));
  if (seconds < 60) return `${seconds} s`;
  const minutes = Math.floor(seconds / 60);
  if (minutes < 60) return seconds % 60 ? `${minutes} min ${seconds % 60} s` : `${minutes} min`;
  return minutes % 60 ? `${Math.floor(minutes / 60)} h ${minutes % 60} min` : `${minutes / 60} h`;
}

/** "24 December 2026, 16:05:09". */
export function moment(iso: string): string {
  const at = new Date(iso);
  return `${at.toLocaleDateString("en-GB", { day: "numeric", month: "long", year: "numeric" })}, ${at.toLocaleTimeString("en-GB")}`;
}

/** The time of day, with the date when [iso] is not of [now]'s day. */
export function clock(iso: string, now = new Date()): string {
  const at = new Date(iso);
  const time = at.toLocaleTimeString("en-GB", { hour: "2-digit", minute: "2-digit" });
  if (at.toDateString() === now.toDateString()) return time;
  const year = at.getFullYear() === now.getFullYear() ? undefined : ("numeric" as const);
  return `${at.toLocaleDateString("en-GB", { day: "numeric", month: "short", year })}, ${time}`;
}
