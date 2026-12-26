// Markdown text to its top-level blocks. While a text is being written only its end is parsed again, and once it is
// whole all of it is, so an answer watched as it was written ends up as the one read from the transcript.
import type { Code, Definition, Nodes, RootContent } from "mdast";
import { fromMarkdown } from "mdast-util-from-markdown";
import { gfmFromMarkdown } from "mdast-util-gfm";
import { gfm } from "micromark-extension-gfm";
import { settle } from "./settle";

export interface Block {
  /** Where the block starts in the whole text: its identity while the text grows. */
  start: number;
  source: string;
  node: RootContent;
  /** The block's offset in the text its node's positions count from. */
  origin: number;
  definitions: ReadonlyMap<string, Definition>;
  /** What [definitions] say, so a block is drawn again once a link it names becomes known. */
  definitionsKey: string;
}

/** A single tilde stays a tilde: "~5 minutes, ~6 at most" is not struck through. */
const EXTENSIONS = { extensions: [gfm({ singleTilde: false })], mdastExtensions: [gfmFromMarkdown()] };

function parse(text: string, at: number, whole: boolean): Block[] {
  const nodes = fromMarkdown(text, EXTENSIONS).children;
  const definitions = new Map<string, Definition>();
  nodes.forEach((node) => collect(node, definitions));
  const definitionsKey = whole ? [...definitions.values()].map((d) => `${d.identifier} ${d.url}`).join("\n") : "";
  return nodes.filter((n) => n.type !== "definition").map((node) => {
    const origin = node.position!.start.offset!;
    return { start: at + origin, source: text.slice(origin, node.position!.end.offset!), node, origin, definitions, definitionsKey };
  });
}

/** Adds the link definitions in [node] to [found]; the first of a name counts, as in Markdown. */
function collect(node: Nodes, found: Map<string, Definition>) {
  if (node.type === "definition" && !found.has(node.identifier)) found.set(node.identifier, node);
  if ("children" in node) node.children.forEach((child) => collect(child, found));
}

/** The block of code [node] within [block]. [at] is where it starts in the whole text. */
export function fenceOf(node: Code, block: Block) {
  const [from, to] = [node.position!.start.offset! - block.origin, node.position!.end.offset! - block.origin];
  const source = block.source.slice(from, to);
  const fenced = /^(`{3,}|~{3,})/.exec(source);
  const closed = !fenced || new RegExp(`\\n[ \\t>]*${fenced[1]}[\`~]*[ \\t]*$`).test(source);
  return { lang: (node.lang ?? "").toLowerCase(), code: node.value, closed, at: block.start + from };
}

/** The blocks of one text as it grows. */
export class BlockParser {
  private settled = "";
  private blocks: Block[] = [];

  parse(text: string, streaming: boolean): Block[] {
    if (!streaming) return parse(text, 0, true);
    if (!text.startsWith(this.settled)) {
      this.settled = "";
      this.blocks = [];
    }
    const from = this.settled.length;
    const tail = parse(settle(text.slice(from)), from, false);
    const shown = [...this.blocks, ...tail];
    // The last two blocks can still change (a heading's underline, a list going on after a blank line); the rest cannot.
    if (tail.length > 2) {
      this.settled = text.slice(0, text.lastIndexOf("\n", tail.at(-2)!.start) + 1);
      this.blocks = shown.slice(0, -2);
    }
    return shown;
  }
}

