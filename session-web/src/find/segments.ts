// The text of the thread as the page would show it with every fold open, without drawing it. Each piece says where in the page
// it stands (`data-find`, `data-at`) and which folds hide it. What a piece says must be what page.ts reads there: find.test.tsx
// compares the two.
import type { Nodes } from "mdast";
import type { Item, Prompt, ToolItem, Turn } from "../protocol";
import { chartWords } from "../figures/ChartView";
import { sourceFold } from "../figures/DiagramView";
import { BlockParser, fenceOf, type Block } from "../markdown/blocks";
import { rowsOf, SHORT_LINES, isLongDiff } from "../thread/DiffView";
import { beginning, partsOf } from "../thread/prompt";
import { shownItems, showsInThread } from "../thread/work";
import { BREAK, plain } from "./match";

/** One part of the thread that is searched as a whole, in the order the page shows them. */
export interface Entry {
  turn: string;
  /** Unique in its turn: "prompt", or "item", "diff" or "step" and the item's id. */
  key: string;
  source: Prompt | Item;
  /** The item whose work is hidden by the look, and shows only when a match in it is gone to. */
  hidden: string | null;
  /** The folds around the whole of it. */
  folds: string[];
}

export interface Segment {
  /** The `data-find` of its element. */
  place: string;
  /** The `data-at` of the block of code or chart within that element, which is counted on its own. */
  at: number | null;
  text: string;
  folds: string[];
  /** The fold that hides the text from [from] on. */
  more: { from: number; fold: string } | null;
}

/** The value of `data-find` for [part] of the entry [key]. */
export const placeOf = (key: string, part: string) => `${key}#${part}`;
/** The entry a `data-find` belongs to. No id has a #; the name of a tool's input after it may. */
export const keyOf = (place: string) => place.slice(0, place.indexOf("#"));

export function entriesOf(turn: Turn, showWork: boolean): Entry[] {
  const entries: Entry[] = [];
  const add = (key: string, source: Prompt | Item, hidden: string | null = null, folds: string[] = []) => entries.push({ turn: turn.id, key, source, hidden, folds });
  if (turn.prompt) add("prompt", turn.prompt);
  const shown = new Set(shownItems(turn, showWork));
  const step = (tool: ToolItem) => add(`step ${tool.id}`, tool, showWork ? null : tool.id, showWork ? [`${turn.id}/work`] : []);
  let worked = false;
  for (const item of turn.items) {
    if (item.kind !== "tool") add(`item ${item.id}`, item, shown.has(item) ? null : item.id);
    else {
      if (!showWork) step(item);
      // The page has all steps together where the first one stands.
      else if (!worked) for (const other of turn.items) if (other.kind === "tool") step(other);
      worked = true;
      if (shown.has(item)) add(`diff ${item.id}`, item);
    }
  }
  return entries;
}

export function segmentsOf(entry: Entry): Segment[] {
  const { turn, key, source } = entry;
  const segment = (part: string, text: string, folds: string[] = [], more: Segment["more"] = null): Segment => ({ place: placeOf(key, part), at: null, text: plain(text), folds, more });
  if (!("kind" in source)) {
    return partsOf(source).map((part, i) => {
      const fold = `${turn}/prompt/${i}`;
      const start = part.pasted ? beginning(part.text) : null;
      return segment(String(i), part.text, [], start === null ? null : { from: start.length, fold });
    });
  }
  switch (source.kind) {
    case "text":
      try {
        return markdownSegments(source.markdown, source.streaming, placeOf(key, "text"));
      } catch {
        // Too deep to read; the page cannot draw it either, shows it as it is written and reports the error (Guard.tsx).
        return [segment("text", source.markdown)];
      }
    case "notice": return [segment("text", source.text, source.level === "wake" || source.level === "task" ? [`${turn}/${source.id}`] : [])];
    case "tool": {
      const patch = () => segment("patch", ...diffText(source, `${turn}/${source.id}/diff`));
      if (key.startsWith("diff")) return [patch()];
      const open = [`${turn}/${source.id}`];
      return [
        ...(findsSummary(source) ? [segment("summary", source.summary)] : []),
        ...Object.entries(source.input).filter(([name]) => findsInput(source, name)).map(([name, value]) => segment(inputPart(name), inputText(value), open)),
        ...(source.patch && !showsInThread(source) ? [{ ...patch(), folds: open }] : []),
        ...(source.result ? [segment("result", source.result, open)] : []),
      ];
    }
  }
}

/** Most summaries repeat a part of the input, which would count twice. */
export function findsSummary(tool: ToolItem): boolean {
  const summary = tool.summary.replace(/(…|\.\.\.)$/, "");
  return summary !== "" && !Object.values(tool.input).some((value) => typeof value === "string" && value.replace(/\s+/g, " ").includes(summary.replace(/\s+/g, " ")));
}

const EDITED = new Set(["old_string", "new_string", "edits"]);

/** Whether the step's input [name] is searched: an edit's text is found in the diff that stands in the thread. */
export const findsInput = (tool: ToolItem, name: string) => !(tool.patch && EDITED.has(name));
export const inputPart = (name: string) => `input ${name}`;
export const inputText = (value: unknown): string => (typeof value === "string" ? value : JSON.stringify(value, null, 2));

function diffText(tool: ToolItem, fold: string): [string, string[], Segment["more"]] {
  const rows = rowsOf(tool.patch!).map((row) => (row ? row.sign + row.text : ""));
  const text = rows.join(BREAK);
  return [text, [], isLongDiff(rows.length) ? { from: rows.slice(0, SHORT_LINES).join(BREAK).length, fold } : null];
}

/** Markdown as the text Markdown.tsx makes of it; what stands in a block of code is a segment of its own. */
export function markdownSegments(markdown: string, streaming: boolean, place: string): Segment[] {
  const segments: Segment[] = [];
  let text = "";
  const close = () => {
    if (text.replaceAll(BREAK, "").trim() !== "") segments.push({ place, at: null, text: plain(text), folds: [], more: null });
    text = "";
  };
  const block = (inside: () => void) => {
    text += BREAK;
    inside();
    text += BREAK;
  };
  const visit = (node: Nodes, within: Block): void => {
    const children = (nodes: readonly Nodes[]) => nodes.forEach((child) => visit(child, within));
    switch (node.type) {
      case "text": case "inlineCode": text += node.value; return;
      case "html": text += /^<br\s*\/?>$/i.test(node.value) ? BREAK : node.value; return;
      case "break": case "thematicBreak": text += BREAK; return;
      case "image": case "imageReference": {
        const url = node.type === "image" ? node.url : within.definitions.get(node.identifier)!.url;
        text += `Image: ${node.alt || url}`;
        return;
      }
      case "footnoteReference": text += `[${node.label ?? node.identifier}]`; return;
      case "footnoteDefinition": return block(() => { text += `[${node.label ?? node.identifier}]`; block(() => children(node.children)); });
      case "definition": return;
      case "strong": case "emphasis": case "delete": case "link": case "linkReference": return children(node.children);
      case "table": {
        const width = node.children[0].children.length;
        for (const row of node.children) for (const cell of row.children.slice(0, width)) block(() => children(cell.children));
        return;
      }
      case "code": {
        close();
        segments.push(codeSegment(fenceOf(node, within), place));
        return;
      }
      case "paragraph": case "heading": case "blockquote": case "list": case "listItem": return block(() => children(node.children));
      default: throw new Error(`Markdown node ${node.type} has no text`);
    }
  };
  for (const each of new BlockParser().parse(markdown, streaming)) block(() => visit(each.node, each));
  close();
  return segments;
}

function codeSegment({ lang, code, closed, at }: ReturnType<typeof fenceOf>, place: string): Segment {
  const whole = (text: string, folds: string[] = [], more: Segment["more"] = null): Segment => ({ place, at, text: plain(text), folds, more });
  if (closed && lang === "mermaid") return whole(code, [sourceFold(code)]);
  const words = closed && lang === "chart" ? chartWords(code) : null;
  if (!words) return whole(code);
  return whole([words.title, ...words.cells].join(BREAK), [], words.fold === null ? null : { from: words.title.length, fold: words.fold });
}
