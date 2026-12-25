// Text selected in the page is copied by itself, as a terminal does it, once the user has finished selecting.

/** How long after the last key a selection made with the keyboard counts as finished, in ms. */
const SETTLED = 400;
const SELECTING_KEYS = new Set(["ArrowUp", "ArrowDown", "ArrowLeft", "ArrowRight", "PageUp", "PageDown", "Home", "End"]);

export interface SelectionTarget {
  /** Whether selections are copied now. */
  on(): boolean;
  copy(text: string): void;
  /** The selection runs over turns that are not in the page, so its text has a hole. */
  refuse(): void;
}

/** The selection as it is; in a drawing's shadow tree only its text tells one from another. */
interface Selected { nodes: (Node | null)[]; offsets: number[]; text: string }

function selected(): Selected {
  const selection = getSelection()!;
  // What Ctrl+C takes: without what cannot be selected (user-select in session.css), with the breaks between blocks.
  return { nodes: [selection.anchorNode, selection.focusNode], offsets: [selection.anchorOffset, selection.focusOffset], text: selection.toString() };
}

const same = (a: Selected, b: Selected) => a.text === b.text && a.nodes.every((node, i) => node === b.nodes[i]) && a.offsets.every((offset, i) => offset === b.offsets[i]);

/** The fields of the search and of the list of messages: what is selected there is to be typed over. */
const inSearch = (event: Event) => event.target instanceof Element && event.target.closest(".find, .outline") !== null;

/** Whether a gap that stands for turns left out of the page lies in the selection. */
function hasHole(): boolean {
  const selection = getSelection()!;
  if (selection.rangeCount === 0) return false;
  const range = selection.getRangeAt(0);
  return [...document.querySelectorAll("[data-gap]")].some((gap) => range.intersectsNode(gap));
}

/**
 * Copies a selection when the mouse's button is let go or the keys have rested, if they changed it. A change no gesture
 * made, such as text put back under a selection while an answer is written, copies nothing.
 */
export function watchSelection(target: SelectionTarget): () => void {
  /** The selection before the gesture that goes on; null when none does. */
  let before: Selected | null = null;
  let held = false;
  let timer: ReturnType<typeof setTimeout> | undefined;
  let frame = 0;

  const wait = () => {
    clearTimeout(timer);
    cancelAnimationFrame(frame);
  };
  const begin = () => {
    wait();
    before ??= selected();
  };
  const finish = (after: number) => {
    wait();
    // A click clears a selection only after its release, and the turns between two far ends are drawn after a frame.
    timer = setTimeout(() => (frame = requestAnimationFrame(() => (timer = setTimeout(() => {
      const [was, now] = [before!, selected()];
      before = null;
      if (!target.on() || now.text.trim() === "" || same(was, now)) return;
      if (hasHole()) target.refuse();
      else target.copy(now.text);
    })))), after);
  };

  const onDown = (event: PointerEvent) => {
    if (event.button !== 0 || inSearch(event)) return;
    // The click before this one may have selected a word that is not copied yet: this one goes on from there.
    begin();
    held = true;
  };
  const release = () => {
    if (!held) return;
    held = false;
    finish(0);
  };
  // The button may be let go where the page does not hear of it.
  const onMove = (event: PointerEvent) => { if ((event.buttons & 1) === 0) release(); };
  const onKey = (event: KeyboardEvent) => {
    const all = (event.ctrlKey || event.metaKey) && event.key.toLowerCase() === "a";
    if (held || inSearch(event) || !all && !(event.shiftKey && SELECTING_KEYS.has(event.key))) return;
    begin();
    finish(SETTLED);
  };

  const listeners: [string, (event: never) => void][] = [["pointerdown", onDown], ["pointerup", release], ["pointercancel", release], ["pointermove", onMove], ["keydown", onKey]];
  for (const [type, listener] of listeners) addEventListener(type, listener as EventListener, true);
  return () => {
    wait();
    for (const [type, listener] of listeners) removeEventListener(type, listener as EventListener, true);
  };
}
