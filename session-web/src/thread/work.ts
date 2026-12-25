// What a turn's tool work comes to in words: the folded line, the line of what runs now, times.
import type { Item, ToolItem, Turn } from "../protocol";

interface Kind { one: string; many: string; doing: string }

const READ: Kind = { one: "read", many: "reads", doing: "Reading" };
const SEARCH: Kind = { one: "search", many: "searches", doing: "Searching" };
const COMMAND: Kind = { one: "command", many: "commands", doing: "Running" };
const EDIT: Kind = { one: "edit", many: "edits", doing: "Editing" };
const WEB: Kind = { one: "web lookup", many: "web lookups", doing: "Looking up" };
const AGENT: Kind = { one: "agent", many: "agents", doing: "Waiting for agent" };
const OTHER: Kind = { one: "other tool call", many: "other tool calls", doing: "Using" };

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

/** What the turn does at this moment. */
export function activity(turn: Turn): string {
  const running = toolsOf(turn).filter((tool) => tool.state === "running");
  const tool = running.at(-1);
  if (tool) {
    const kind = kindOf(tool);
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
