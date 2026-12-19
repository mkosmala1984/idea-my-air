// Pure selection extraction and agent-ready Markdown formatting for the canvas SelectionToolbar.

export interface CanvasTextSelection {
  kind: "code" | "diff" | "text";
  text: string;
  path?: string;
  startLine?: number;
  endLine?: number;
  side?: string;
  rect: { top: number; left: number; width: number; height: number };
}

const IGNORED_ANCESTORS = "input, textarea, select, [contenteditable='true'], .myair-board, .myair-selection-bar";

/**
 * Extracts a meaningful user text selection inside [root], ignoring inputs, board elements (which have their own
 * SelectionBar), and the selection toolbar itself. Enriches selections inside CodePeek or Diff with file/line metadata.
 */
export function extractTextSelection(sel: Selection | null, root: HTMLElement | null): CanvasTextSelection | null {
  if (!sel || !root || sel.isCollapsed || sel.rangeCount === 0) return null;
  const text = sel.toString().trim();
  if (text.length === 0) return null;

  const range = sel.getRangeAt(0);
  const startEl = elementOf(range.startContainer);
  const endEl = elementOf(range.endContainer);
  if (!startEl || !endEl) return null;
  if (!root.contains(startEl) || !root.contains(endEl)) return null;
  if (startEl.closest(IGNORED_ANCESTORS) || endEl.closest(IGNORED_ANCESTORS)) return null;

  const rect = range.getBoundingClientRect();
  if (rect.width === 0 && rect.height === 0) return null;

  const peek = startEl.closest<HTMLElement>(".myair-codepeek");
  if (peek && peek.contains(endEl)) {
    const path = peek.dataset.codepeekPath;
    const side = peek.dataset.codepeekSide;
    const lines = selectedLineRange(startEl, endEl, "data-codepeek-line");
    return {
      kind: "code",
      text,
      path,
      startLine: lines?.start,
      endLine: lines?.end,
      side,
      rect: { top: rect.top, left: rect.left, width: rect.width, height: rect.height },
    };
  }

  const diffFile = startEl.closest<HTMLElement>(".myair-diff-file");
  if (diffFile && diffFile.contains(endEl)) {
    const path = diffFile.querySelector(".myair-fileref")?.textContent?.trim();
    return {
      kind: "diff",
      text,
      path,
      rect: { top: rect.top, left: rect.left, width: rect.width, height: rect.height },
    };
  }

  return {
    kind: "text",
    text,
    rect: { top: rect.top, left: rect.left, width: rect.width, height: rect.height },
  };
}

/** Formats [sel] into agent-ready Markdown for Copy Ref (`@CopyToClipboard`). */
export function formatSelectionMarkdown(sel: CanvasTextSelection): string {
  if (sel.kind === "code" && sel.path) {
    const loc = sel.startLine != null
      ? (sel.endLine != null && sel.endLine > sel.startLine ? `${sel.path}:${sel.startLine}-${sel.endLine}` : `${sel.path}:${sel.startLine}`)
      : sel.path;
    const sideNote = sel.side && sel.side !== "head" ? ` (${sel.side})` : "";
    return `Selected code (\`${loc}\`${sideNote}):\n\`\`\`\n${sel.text}\n\`\`\``;
  }
  if (sel.kind === "diff" && sel.path) {
    return `Selected diff (\`${sel.path}\`):\n\`\`\`diff\n${sel.text}\n\`\`\``;
  }
  const quoted = sel.text.split(/\r?\n/).map((line) => `> ${line}`).join("\n");
  return `Selected text:\n${quoted}`;
}

/** Builds the `@ToAssistant` message and context payload for a canvas selection. */
export function selectionAskPayload(sel: CanvasTextSelection, question: string) {
  const trimmed = question.trim();
  const where = sel.path
    ? (sel.startLine != null
      ? (sel.endLine != null && sel.endLine > sel.startLine ? `${sel.path}:${sel.startLine}-${sel.endLine}` : `${sel.path}:${sel.startLine}`)
      : sel.path)
    : undefined;
  const message = trimmed
    ? (where ? `${where} ${trimmed}` : trimmed)
    : (where ? `Explain selection in ${where}` : "Explain this selection");
  const selection: Record<string, unknown> = { kind: sel.kind, text: sel.text };
  if (sel.path) selection.path = sel.path;
  if (sel.startLine != null) selection.startLine = sel.startLine;
  if (sel.endLine != null) selection.endLine = sel.endLine;
  if (sel.side && sel.side !== "head") selection.side = sel.side;
  return { message, context: { selection } };
}

function elementOf(node: Node): Element | null {
  return node instanceof Element ? node : node.parentElement;
}

function selectedLineRange(startEl: Element, endEl: Element, attr: string): { start: number; end: number } | undefined {
  const a = Number(startEl.closest(`[${attr}]`)?.getAttribute(attr));
  const b = Number(endEl.closest(`[${attr}]`)?.getAttribute(attr));
  if (!Number.isFinite(a) || a <= 0) return undefined;
  const end = Number.isFinite(b) && b > 0 ? Math.max(a, b) : a;
  return { start: Math.min(a, end), end: Math.max(a, end) };
}
