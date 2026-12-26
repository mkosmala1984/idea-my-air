import { Component, type ReactNode } from "react";
import { applyLook, resizes } from "../look";
import type { Look } from "../protocol";

/** A character of the text, or an element, and how far below the top of the scroller it stands. */
interface Place { node: Node; offset: number; turn: Element | null; y: number }
/** What may stay when what is read goes: the blocks after it, then those before it from the nearest on. */
interface Snapshot { place: Place; others: Place[] }

interface Props { dark: boolean; look: Look; scroller: () => HTMLElement; children: ReactNode }

/**
 * Puts the look into the page and keeps the line being read where it is when text or column get another size, by the look or
 * by the page's own width ([note], [restore]). The browser does that for a change above the reader, but not when the margins
 * of what it holds on to change, nor when the lines above in the same paragraph break elsewhere. It needs to be inside
 * the scroller's owner: its update comes before the owner's effects measure the page.
 */
export class KeepPlace extends Component<Props> {
  /** Kept while it stays where it was put: the first letter of a line is in the middle of one at another size, and a new look for the line's first letter would go up a little with every step. */
  private place: Place | null = null;

  componentDidMount() {
    applyLook(this.props.dark, this.props.look);
  }

  getSnapshotBeforeUpdate(before: Props): Snapshot | null {
    const place = resizes(before.look, this.props.look) ? this.now() : null;
    return place && { place, others: before.look.showWork && !this.props.look.showWork ? this.around(place) : [] };
  }

  /** Remembers the line being read: once the page has another width it is too late to ask. */
  note() {
    this.place = this.now();
  }

  /** Puts the line [note] took back where it was, after the page got another width. */
  restore() {
    if (this.place) this.hold(this.place);
  }

  /**
   * Makes [change], which may take away what is being read, and keeps the reader's place: [at] when it is in sight, or what
   * holds it, else the first line in sight or what stands around that.
   */
  through(change: () => void, at: Range | null) {
    const scroller = this.props.scroller();
    const top = scroller.getBoundingClientRect().top;
    const line = this.now();
    const places = line ? [line, ...this.around(line)] : [];
    if (at) {
      const turn = at.startContainer.parentElement!.closest(".turn");
      const y = at.getBoundingClientRect().top - top;
      const held: Place[] = [{ node: at.startContainer, offset: at.startOffset, turn, y }];
      for (let up = at.startContainer.parentElement; up && up !== turn; up = up.parentElement) held.push({ node: up, offset: 0, turn, y: Math.max(0, up.getBoundingClientRect().top - top) });
      if (y >= 0 && y < scroller.clientHeight) places.unshift(...held);
    }
    change();
    const place = places.find(({ node }) => node.isConnected);
    if (!place) return;
    this.place = place;
    this.hold(place);
  }

  private now(): Place | null {
    const scroller = this.props.scroller();
    // At the very top it is the top that is being read.
    if (scroller.scrollTop <= 0) return null;
    const top = scroller.getBoundingClientRect().top;
    if (this.place && this.place.node.isConnected && Math.abs(topOf(this.place) - top - this.place.y) < 1.5) return this.place;
    return placeAt(scroller, top);
  }

  componentDidUpdate(before: Props, _state: unknown, taken: Snapshot | null) {
    if (before.dark !== this.props.dark || before.look !== this.props.look) applyLook(this.props.dark, this.props.look);
    if (!taken) return;
    this.place = taken.place.node.isConnected ? taken.place : taken.others.find((other) => other.node.isConnected) ?? taken.place;
    this.hold(this.place);
  }

  /** The blocks drawn around [place], each where it stands; one out of sight below comes to where [place] was. */
  private around(place: Place): Place[] {
    const scroller = this.props.scroller();
    const top = scroller.getBoundingClientRect().top;
    const before: Place[] = [];
    const after: Place[] = [];
    for (const node of scroller.querySelectorAll(".turn > *, .turn > .md > *")) {
      if (node.contains(place.node)) continue;
      const y = node.getBoundingClientRect().top - top;
      const follows = place.node.compareDocumentPosition(node) & Node.DOCUMENT_POSITION_FOLLOWING;
      (follows ? after : before).push({ node, offset: 0, turn: node.closest(".turn"), y: follows && y > scroller.clientHeight ? place.y : y });
    }
    return [...after, ...before.reverse()];
  }

  /** Scrolls [place] back to where it was, to a pixel's part; its `y` stays, or those parts would add up while a divider is dragged. */
  private hold(place: Place) {
    const scroller = this.props.scroller();
    scroller.scrollTop += topOf(place) - scroller.getBoundingClientRect().top - place.y;
  }

  render() {
    return this.props.children;
  }
}

/** The first line in sight. */
function placeAt(scroller: HTMLElement, top: number): Place | null {
  const thread = scroller.querySelector(".thread")!;
  const { left, width } = thread.getBoundingClientRect();
  const caret = document.caretPositionFromPoint(left + width / 4, top + 12);
  if (!caret || !thread.contains(caret.offsetNode)) return null;
  const node = caret.offsetNode;
  const place = { node, offset: caret.offset, turn: (node instanceof Element ? node : node.parentElement)!.closest(".turn"), y: 0 };
  return { ...place, y: topOf(place) - top };
}

function topOf({ node, offset, turn }: Omit<Place, "y">): number {
  // A prompt that turns into Markdown is written anew; its turn stays.
  if (!node.isConnected) return turn!.getBoundingClientRect().top;
  if (node instanceof Text) {
    const range = document.createRange();
    range.setStart(node, Math.min(offset, node.length));
    range.setEnd(node, Math.min(offset + 1, node.length));
    const line = range.getClientRects()[0];
    if (line) return line.top;
  }
  return (node instanceof Element ? node : node.parentElement!).getBoundingClientRect().top;
}
