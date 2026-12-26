// The same text read from the page, to mark matches and to find the one gone to.
import { BREAK, matches, plain } from "./match";

/** What stands within a searched element and is not the thread's: the page's own words, and what is searched on its own. */
const LEFT_OUT = "[data-find], [data-at], button, svg, .given, .hunk, .fig-head > :not(b), .fig-error, .legend, .plot, .sr-only";
const BLOCKS = "address, blockquote, br, dd, div, dl, dt, figcaption, figure, h1, h2, h3, h4, h5, h6, hr, li, ol, p, pre, table, tbody, td, th, thead, tr, ul";

interface Reading { text: string; nodes: { node: Text; from: number }[] }

/** The text in [element], as segments.ts has it. */
export function read(element: Element): Reading {
  let text = "";
  const nodes: Reading["nodes"] = [];
  const visit = (parent: Node) => {
    for (const child of parent.childNodes) {
      if (child instanceof Text) {
        nodes.push({ node: child, from: text.length });
        text += child.data;
      } else if (child instanceof Element && !child.matches(LEFT_OUT)) {
        const block = child.matches(BLOCKS);
        if (block) text += BREAK;
        visit(child);
        if (block) text += BREAK;
      }
      // Left out, but what stands before and after it does not touch.
      else if (child instanceof Element && child.matches("[data-at], .fig-head > *")) text += BREAK;
    }
  };
  visit(element);
  return { text: plain(text), nodes };
}

export const SEARCHED = "[data-find], [data-at]";

/** Every match of [needle] in [element], in its order. */
export function rangesIn(element: Element, needle: string): Range[] {
  const { text, nodes } = read(element);
  const ranges: Range[] = [];
  let i = 0;
  for (const from of matches(text, needle)) {
    const to = from + needle.length;
    while (i + 1 < nodes.length && nodes[i + 1].from <= from) i++;
    let j = i;
    while (j + 1 < nodes.length && nodes[j + 1].from < to) j++;
    const range = document.createRange();
    range.setStart(nodes[i].node, from - nodes[i].from);
    range.setEnd(nodes[j].node, to - nodes[j].from);
    ranges.push(range);
  }
  return ranges;
}

/** The element a segment of [turn] stands in, null while it is not drawn. */
export function elementOf(thread: Element, turn: string, place: string, at: number | null): Element | null {
  const element = thread.querySelector(`[data-turn="${CSS.escape(turn)}"] [data-find="${CSS.escape(place)}"]`);
  return at === null ? element : element?.querySelector(`[data-at="${at}"]`) ?? null;
}

/** Scrolls the boxes between [range] and [scroller], such as a long result, until it is in sight in each. */
export function showInBoxes(range: Range, scroller: Element) {
  for (let box = range.startContainer.parentElement; box && box !== scroller; box = box.parentElement) {
    if (box.scrollHeight <= box.clientHeight && box.scrollWidth <= box.clientWidth || !/auto|scroll/.test(getComputedStyle(box).overflow)) continue;
    const [at, frame] = [range.getBoundingClientRect(), box.getBoundingClientRect()];
    if (at.top < frame.top || at.bottom > frame.bottom) box.scrollTop += at.top - frame.top - box.clientHeight / 3;
    if (at.left < frame.left || at.right > frame.right) box.scrollLeft += at.left - frame.left - box.clientWidth / 3;
  }
}
