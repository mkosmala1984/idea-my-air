// What the plugin and the page say to each other, and the check of what the plugin sends: an unknown type, a missing
// field or one too many throws. The names are in protocol.json, which the plugin's tests read too.
import contract from "./protocol.json";

/** The part of a prompt's text from [from] to before [to], in UTF-16 units, that was pasted. */
export interface Paste { from: number; to: number }
/** [images]: for each image the number in claude's mark of it in the text, "[Image #3]", or null when no mark is known to be its own. */
export interface Prompt { text: string; images: (number | null)[]; time: string; pastes: Paste[] }
export interface Hunk { oldStart: number; newStart: number; lines: string[] }
export interface Patch { file: string; hunks: Hunk[] }
export interface TextItem { kind: "text"; id: string; markdown: string; streaming: boolean }
export interface ToolItem {
  kind: "tool"; id: string; name: string; summary: string; state: "running" | "done" | "error" | "denied";
  /** The tool's input as Claude wrote it, a JSON object. */
  input: Record<string, unknown>;
  result: string | null; truncated: boolean; patch: Patch | null;
  /** For each image of the result where its [RESULT_IMAGE] begins in [result], or null when that was cut off. */
  images: (number | null)[];
}
/** What stands in a result for an image. */
export const RESULT_IMAGE = "[image]";
/** "wake" and "task" are what made claude work without a prompt, at the start of its turn: a message, or work of its own that ended. "compact": from here on claude knows what was said before from a summary only. [short] stands for a long [text] until opened. */
export interface NoticeItem { kind: "notice"; id: string; level: "info" | "wake" | "task" | "compact" | "error"; text: string; short: string | null }
export type Item = TextItem | ToolItem | NoticeItem;
export interface Turn {
  id: string; prompt: Prompt | null; state: "working" | "done" | "interrupted" | "failed";
  started: string; ended: string | null; items: Item[];
  /** What the turn changed, null while claude works and when no file is known to have changed. */
  changes: Changes | null;
}
/** [partial] when something ran whose changes claude does not record. */
export interface Changes { files: ChangedFile[]; partial: boolean }
/** [shown] is [path] as the user reads it. The lines are those of the whole turn, both null when they are not known. */
export interface ChangedFile { path: string; shown: string; state: "changed" | "created" | "deleted"; added: number | null; removed: number | null }

/** How the thread looks, in one theme; null is the page's own font, its theme's colour and the whole width. */
export interface Look {
  fontFamily: string | null;
  /** In CSS pixels, as [width] is: that of the column with its margins. */
  fontSize: number;
  textColor: string | null;
  /** Null is the font built into the page. The colour is that of code within the text; blocks have those of their syntax. */
  codeFamily: string | null; codeColor: string | null;
  promptStyle: "block" | "bubble" | "plain"; promptColor: string | null; promptBold: boolean; promptMarkdown: boolean;
  width: number | null;
  /** Whether text is copied by being selected. */
  copySelection: boolean;
  /** Whether tool calls and the tasks that ended show; edits and errors always do. */
  showWork: boolean;
}

/**
 * What can be done at the user's messages: going back to before one ([rewind]) and beginning a session from one. Either says
 * why not at any of them, null when it can be done. [compacted] is the last turn claude knows from a summary only.
 */
export interface Points { rewind: string | null; newSession: string | null; compacted: string | null }

export type PluginMessage =
  | { type: "reset"; turns: Turn[]; dark: boolean; look: Look }
  | { type: "turn"; turn: Turn }
  | { type: "delta"; turn: string; item: string; text: string }
  | { type: "theme"; dark: boolean; look: Look }
  | { type: "points" } & Points
  /** Escape was pressed beside the page while it shows an enlarged diagram. */
  | { type: "closeEnlarged" }
  /** 0 opens the search, 1 goes to the next match and -1 to the one before, opening it first when it is closed. */
  | { type: "find"; step: -1 | 0 | 1 }
  /** Opens the list of the user's messages, or closes it. */
  | { type: "outline" };

export type PageMessage =
  | { type: "ready" }
  | { type: "openUrl"; url: string }
  | { type: "openFile"; path: string; line: number | null }
  | { type: "openDiff"; turn: string; item: string }
  /** What the turn changed in the file at [path] of its list, or in all of them. */
  | { type: "openTurnDiff"; turn: string; path: string | null }
  /** Image [index], from 0, of the result of tool [item], or, when that is null, of the prompt of [turn]. */
  | { type: "openImage"; turn: string; item: string | null; index: number }
  | { type: "copy"; text: string }
  /** An enlarged diagram covers the page, or no longer does: Escape is its key meanwhile. */
  | { type: "enlarged"; open: boolean }
  /** The search opened, and takes the keyboard, or closed. */
  | { type: "finding"; open: boolean }
  /** The list of the user's messages opened, and takes the keyboard, or closed: with [back] the keyboard goes back to where it was. */
  | { type: "outlining"; open: boolean; back: boolean }
  | { type: "jumped" }
  /** Escape was pressed in the page and nothing there took it. */
  | { type: "interrupt" }
  | { type: "rewind"; turn: string }
  /** Asked at the place x, y of the page, in CSS pixels, as is the menu. */
  | { type: "newSession"; turn: string; x: number; y: number }
  | { type: "promptMenu"; turn: string; x: number; y: number }
  | { type: "scriptError"; message: string }
  /** An error left the page without the thread; only a new page shows it again. */
  | { type: "ended"; message: string };

type Fields = Record<string, unknown>;

function fail(where: string, what: string): never {
  throw new Error(`session protocol: ${where} ${what}`);
}

/** [value] as an object with exactly the fields [names]. */
function record(value: unknown, where: string, names: readonly string[]): Fields {
  if (typeof value !== "object" || value === null || Array.isArray(value)) fail(where, "is not an object");
  for (const name of names) if (!(name in value)) fail(where, `has no field ${name}`);
  for (const name of Object.keys(value)) if (!names.includes(name)) fail(where, `has an unknown field ${name}`);
  return value as Fields;
}

/** The names listed under the [tag] ("type" or "kind") of [value], which must be one of [table]. */
function tagged(value: unknown, where: string, tag: string, table: Record<string, readonly string[]>): Fields {
  const name = (value as Fields | null)?.[tag];
  if (typeof name !== "string" || !Object.hasOwn(table, name)) fail(where, `has an unknown ${tag} ${JSON.stringify(name)}`);
  return record(value, where, [tag, ...table[name]]);
}

function is(type: "string" | "number" | "boolean", value: unknown, where: string) {
  if (typeof value !== type) fail(where, `is not a ${type}`);
}

function oneOf(names: readonly string[], value: unknown, where: string) {
  if (!names.includes(value as string)) fail(where, `is unknown: ${JSON.stringify(value)}`);
}

function time(value: unknown, where: string) {
  if (typeof value !== "string" || Number.isNaN(Date.parse(value))) fail(where, "is not an ISO-8601 time");
}

function list(value: unknown, where: string): unknown[] {
  if (!Array.isArray(value)) fail(where, "is not a list");
  return value;
}

function checkPatch(value: unknown, where: string) {
  const patch = record(value, where, contract.patch);
  is("string", patch.file, `${where}.file`);
  list(patch.hunks, `${where}.hunks`).forEach((h, i) => {
    const at = `${where}.hunks[${i}]`;
    const hunk = record(h, at, contract.hunk);
    is("number", hunk.oldStart, `${at}.oldStart`);
    is("number", hunk.newStart, `${at}.newStart`);
    for (const line of list(hunk.lines, `${at}.lines`)) {
      if (typeof line !== "string" || !" +-".includes(line[0] ?? "x")) fail(`${at}.lines`, `has a line without its sign: ${JSON.stringify(line)}`);
    }
  });
}

function checkResultImages(value: unknown, result: unknown, where: string) {
  let end = 0;
  list(value, where).forEach((at, i) => {
    if (at === null) return;
    if (typeof at !== "number" || at < end || typeof result !== "string" || !result.startsWith(RESULT_IMAGE, at)) fail(`${where}[${i}]`, "is not the place of an image in the result");
    end = at + RESULT_IMAGE.length;
  });
}

function checkItem(value: unknown, where: string): string {
  const item = tagged(value, where, "kind", contract.items);
  is("string", item.id, `${where}.id`);
  if (item.kind === "text") {
    is("string", item.markdown, `${where}.markdown`);
    is("boolean", item.streaming, `${where}.streaming`);
  } else if (item.kind === "tool") {
    is("string", item.name, `${where}.name`);
    is("string", item.summary, `${where}.summary`);
    oneOf(contract.toolStates, item.state, `${where}.state`);
    if (typeof item.input !== "object" || item.input === null || Array.isArray(item.input)) fail(`${where}.input`, "is not an object");
    if (item.result !== null) is("string", item.result, `${where}.result`);
    is("boolean", item.truncated, `${where}.truncated`);
    if (item.patch !== null) checkPatch(item.patch, `${where}.patch`);
    checkResultImages(item.images, item.result, `${where}.images`);
  } else {
    oneOf(contract.noticeLevels, item.level, `${where}.level`);
    is("string", item.text, `${where}.text`);
    if (item.short !== null) is("string", item.short, `${where}.short`);
  }
  return item.id as string;
}

function checkChanges(value: unknown, where: string) {
  const changes = record(value, where, contract.changes);
  is("boolean", changes.partial, `${where}.partial`);
  const files = list(changes.files, `${where}.files`);
  if (files.length === 0) fail(`${where}.files`, "is empty");
  unique(files.map((f, i) => {
    const at = `${where}.files[${i}]`;
    const file = record(f, at, contract.changedFile);
    is("string", file.path, `${at}.path`);
    is("string", file.shown, `${at}.shown`);
    oneOf(contract.fileStates, file.state, `${at}.state`);
    if ((file.added === null) !== (file.removed === null)) fail(at, "has only one count of lines");
    if (file.added !== null) for (const side of ["added", "removed"]) is("number", file[side], `${at}.${side}`);
    return file.path as string;
  }), `${where}.files`);
}

function unique(ids: string[], where: string) {
  if (new Set(ids).size !== ids.length) fail(where, "has an id twice");
}

function checkTurn(value: unknown, where: string): string {
  const turn = record(value, where, contract.turn);
  is("string", turn.id, `${where}.id`);
  oneOf(contract.turnStates, turn.state, `${where}.state`);
  time(turn.started, `${where}.started`);
  if (turn.ended !== null) time(turn.ended, `${where}.ended`);
  if (turn.prompt !== null) {
    const prompt = record(turn.prompt, `${where}.prompt`, contract.prompt);
    is("string", prompt.text, `${where}.prompt.text`);
    list(prompt.images, `${where}.prompt.images`).forEach((number, i) => number === null || is("number", number, `${where}.prompt.images[${i}]`));
    time(prompt.time, `${where}.prompt.time`);
    let end = 0;
    list(prompt.pastes, `${where}.prompt.pastes`).forEach((p, i) => {
      const at = `${where}.prompt.pastes[${i}]`;
      const paste = record(p, at, contract.paste);
      within(end, (prompt.text as string).length, paste.from, `${at}.from`);
      within(paste.from as number, (prompt.text as string).length, paste.to, `${at}.to`);
      end = paste.to as number;
    });
  }
  unique(list(turn.items, `${where}.items`).map((item, i) => checkItem(item, `${where}.items[${i}]`)), `${where}.items`);
  if (turn.changes !== null) checkChanges(turn.changes, `${where}.changes`);
  return turn.id as string;
}

/** Nothing that could end a quoted name in a style; the plugin checks the same (Appearance.kt). */
const FAMILY = /^[\p{L}\p{N} ._&'()+,-]{1,100}$/u;
const COLOR = /^#[0-9a-f]{6}$/;

function within(low: number, high: number, value: unknown, where: string) {
  if (typeof value !== "number" || !(value >= low && value <= high)) fail(where, `is not a number from ${low} to ${high}`);
}

function matching(pattern: RegExp, value: unknown, where: string) {
  if (typeof value !== "string" || !pattern.test(value)) fail(where, `is not allowed: ${JSON.stringify(value)}`);
}

function checkLook(value: unknown) {
  const look = record(value, "look", contract.look);
  for (const name of ["fontFamily", "codeFamily"]) if (look[name] !== null) matching(FAMILY, look[name], `look.${name}`);
  within(1, 200, look.fontSize, "look.fontSize");
  for (const name of ["textColor", "codeColor", "promptColor"]) if (look[name] !== null) matching(COLOR, look[name], `look.${name}`);
  oneOf(contract.promptStyles, look.promptStyle, "look.promptStyle");
  for (const name of ["promptBold", "promptMarkdown", "copySelection", "showWork"]) is("boolean", look[name], `look.${name}`);
  if (look.width !== null) within(1, 20000, look.width, "look.width");
}

/** [value] as a message; throws on anything the contract does not name. */
export function checkMessage(value: unknown): PluginMessage {
  const message = tagged(value, "message", "type", contract.toPage);
  if (message.type === "reset") unique(list(message.turns, "reset.turns").map((t, i) => checkTurn(t, `reset.turns[${i}]`)), "reset.turns");
  if (message.type === "turn") checkTurn(message.turn, "turn.turn");
  if (message.type === "delta") for (const name of contract.toPage.delta) is("string", message[name], `delta.${name}`);
  if (message.type === "points") for (const name of contract.toPage.points) if (message[name] !== null) is("string", message[name], `points.${name}`);
  if (message.type === "find" && ![-1, 0, 1].includes(message.step as number)) fail("find.step", `is unknown: ${JSON.stringify(message.step)}`);
  if ("dark" in message) {
    is("boolean", message.dark, "dark");
    checkLook(message.look);
  }
  return value as PluginMessage;
}
