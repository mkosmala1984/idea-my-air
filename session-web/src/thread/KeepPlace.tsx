import { Component, type ReactNode } from "react";
import { applyLook, resizes } from "../look";
import type { Look } from "../protocol";

/** A character of the text, or an element, and how far below the top of the scroller it stands. */
interface Place { node: Node; offset: number; turn: Element | null; y: number }

interface Props { dark: boolean; look: Look; scroller: () => HTMLElement; children: ReactNode }

/**
 * Puts the look into the page and keeps the line being read where it is when text or column get another size. The browser
 * does that for a change above the reader, but not when the margins of what it holds on to change. It needs to be inside
 * the scroller's owner: its update comes before the owner's effects measure the page.
 */
export class KeepPlace extends Component<Props> {
  /** Kept while it stays where it was put: the first letter of a line is in the middle of one at another size, and a new look for the line's first letter would go up a little with every step. */
  private place: Place | null = null;

  componentDidMount() {
    applyLook(this.props.dark, this.props.look);
  }

  getSnapshotBeforeUpdate(before: Props): Place | null {
    if (!resizes(before.look, this.props.look)) return null;
    const scroller = this.props.scroller();
    // At the very top it is the top that is being read.
    if (scroller.scrollTop <= 0) return null;
    const top = scroller.getBoundingClientRect().top;
    if (this.place && this.place.node.isConnected && Math.abs(topOf(this.place) - top - this.place.y) < 1.5) return this.place;
    return placeAt(scroller, top);
  }

  componentDidUpdate(before: Props, _state: unknown, place: Place | null) {
    if (before.dark !== this.props.dark || before.look !== this.props.look) applyLook(this.props.dark, this.props.look);
    this.place = place ?? this.place;
    if (place) this.hold(place);
  }

  /** Scrolls [place] back to where it was. */
  private hold(place: Place) {
    const scroller = this.props.scroller();
    scroller.scrollTop += topOf(place) - scroller.getBoundingClientRect().top - place.y;
    place.y = topOf(place) - scroller.getBoundingClientRect().top;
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
