// Half-written Markdown, made fit to show: what a few more characters would turn into something else is held back or
// closed, so a paragraph does not blink through asterisks, a heading or half a link on its way to its final shape.

const FENCE = /^[\s>]*(?:(?:[-*+]|\d+[.)])\s+)?(`{3,}|~{3,})(.*)$/;
/** A line that is only the beginning of some block: a list marker, a rule, a heading's hashes, a table's pipe. */
const BARE_MARKER = /^[\s>]*(?:[-*+_=#|`~]+|\d+[.)]?|[-*+]\s+\[(?:[ xX]\]?)?)?\s*$/;
const BLOCK_START = /^\s*(?:[-*+]\s|\d+[.)]\s|#{1,6}\s|>|\|)/;
const SPACE = /\s/;
const PUNCTUATION = /[\p{P}\p{S}]/u;

/** The fence the lines of [text] leave open, as its run of backticks or tildes, or null. */
export function openFence(text: string): string | null {
  let open: string | null = null;
  for (const line of text.split("\n")) {
    const match = FENCE.exec(line);
    if (!match) continue;
    const [, run, rest] = match;
    if (open === null) {
      if (run[0] === "~" || !rest.includes("`")) open = run;
    } else if (run[0] === open[0] && run.length >= open.length && rest.trim() === "") open = null;
  }
  return open;
}

/** [text], the Markdown written so far, as it is to be shown now. */
export function settle(text: string): string {
  const lastStart = text.lastIndexOf("\n") + 1;
  const last = text.slice(lastStart);
  const before = text.slice(0, lastStart);
  const fence = openFence(before);
  if (fence !== null) {
    const partialClose = /^[\s>]*(`+|~+)\s*$/.exec(last);
    return partialClose && partialClose[1][0] === fence[0] && partialClose[1].length < fence.length ? before : text;
  }
  // A table is one only once its second line is whole; until then its header would show as a line of pipes.
  if (last === "" || BARE_MARKER.test(last)) return isTableHeader(before) ? withoutLastLine(before) : last.trim() === "" ? text : before;
  if (FENCE.test(last)) return before;
  const paragraph = before.split("\n").slice(0, -1);
  let from = paragraph.length;
  while (from > 0 && paragraph[from - 1].trim() !== "") from--;
  const written = [...paragraph.slice(from), last];
  if (last.trimStart().startsWith("|")) {
    if (written.length === 1) return before;
    if (written.length === 2 && isTableHeader(before) && /^[\s|:-]*$/.test(last)) return withoutLastLine(before);
  }
  let start = lastStart;
  for (let i = written.length - 1; i > 0 && !BLOCK_START.test(written[i]); i--) start -= written[i - 1].length + 1;
  return text.slice(0, start) + closeInline(text.slice(start));
}

/** Whether [text] ends in a line of pipes with nothing of a table before it. */
function isTableHeader(text: string): boolean {
  const lines = text.split("\n").slice(0, -1);
  return (lines.at(-1) ?? "").trimStart().startsWith("|") && (lines.at(-2) ?? "").trim() === "";
}

/** [text], which ends in a line break, without its last line. */
function withoutLastLine(text: string): string {
  return text.slice(0, text.lastIndexOf("\n", text.length - 2) + 1);
}

/** [text], the last paragraph so far, with its open emphasis, code and links closed. */
function closeInline(text: string): string {
  const shown = text.trimEnd().replace(/[*_~`]+$/, "").replace(/(^|[^\\])\\$/, "$1").trimEnd();
  const closers: string[] = [];
  const brackets: number[] = [];
  for (let i = 0; i < shown.length;) {
    const c = shown[i];
    if (c === "\\") { i += 2; continue; }
    if (c === "`" || c === "*" || c === "_" || c === "~") {
      let end = i;
      while (shown[end] === c) end++;
      const run = shown.slice(i, end);
      if (c === "`") {
        const close = closingRun(shown, end, run);
        if (close < 0) return shown + run + closers.reverse().join("");
        i = close + run.length;
        continue;
      }
      emphasis(run, shown[i - 1], shown[end], closers);
      i = end;
      continue;
    }
    if (c === "[") brackets.push(i);
    if (c === "]" && brackets.length > 0) {
      const open = brackets.pop()!;
      const next = shown[i + 1];
      if (next === undefined || next === "(") {
        const close = next === "(" ? closingParen(shown, i + 1) : -1;
        if (close < 0) return closeInline(withoutBracket(shown, open, i));
        i = close;
      }
    }
    i++;
  }
  const open = brackets.find((at) => at === 0 || !/\w/.test(shown[at - 1]));
  if (open !== undefined) return closeInline(withoutBracket(shown, open, shown.length));
  return shown + closers.reverse().join("");
}

/** [text] with the link opened at [open] reduced to its label, which ends at [end]; an image leaves nothing. */
function withoutBracket(text: string, open: number, end: number): string {
  return text[open - 1] === "!" ? text.slice(0, open - 1) : text.slice(0, open) + text.slice(open + 1, end);
}

function closingRun(text: string, from: number, run: string): number {
  for (let i = text.indexOf("`", from); i >= 0; i = text.indexOf("`", i)) {
    let end = i;
    while (text[end] === "`") end++;
    if (end - i === run.length) return i;
    i = end;
  }
  return -1;
}

function closingParen(text: string, open: number): number {
  let depth = 0;
  for (let i = open; i < text.length; i++) {
    if (text[i] === "(") depth++;
    if (text[i] === ")" && --depth === 0) return i;
  }
  return -1;
}

/** Closes what [run] of asterisks, underscores or tildes closes in [open], and opens what it opens. */
function emphasis(run: string, before: string | undefined, after: string | undefined, open: string[]) {
  let left = run.length;
  if (before !== undefined && !SPACE.test(before)) {
    while (left > 0 && open.length > 0 && open.at(-1)![0] === run[0] && open.at(-1)!.length <= left) left -= open.pop()!.length;
  }
  const opens = after !== undefined && !SPACE.test(after) && (before === undefined || SPACE.test(before) || PUNCTUATION.test(before));
  while (opens && left > 0) {
    const length = left >= 2 ? 2 : 1;
    if (run[0] !== "~" || length === 2) open.push(run[0].repeat(length));
    left -= length;
  }
}
