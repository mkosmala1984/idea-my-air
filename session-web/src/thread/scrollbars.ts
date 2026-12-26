// When the scrollbars show, which session.css draws: `data-scrolls` on the box whose bar is in use.

/** How long a scrollbar stays after its last use, in ms. */
const STAY = 1000;
/** How long after a turn of the wheel or a key a scroll is still theirs; the browser moves smoothly to where they lead. */
const FROM_INPUT = 400;
const SCROLL_KEYS = new Set(["ArrowUp", "ArrowDown", "ArrowLeft", "ArrowRight", "PageUp", "PageDown", "Home", "End", " ", "Tab"]);

/**
 * Shows the scrollbar of [scroller] while the user scrolls it, drags the bar or has the pointer over its strip, and not
 * for a scroll of the page's own, such as following an answer. A box inside shows its own by CSS, and here while it scrolls.
 */
export function watchScrollbars(scroller: HTMLElement): () => void {
  const timers = new Map<HTMLElement, ReturnType<typeof setTimeout>>();
  let input = -Infinity;
  let over = false;
  let dragged = false;
  /** A button went down in the page, so a scroll is that of a selection being drawn. */
  let pressed = false;

  const show = (box: HTMLElement) => {
    box.dataset.scrolls = "";
    clearTimeout(timers.get(box));
    timers.set(box, setTimeout(() => {
      // Its next move or release starts the time anew.
      if (box === scroller && (over || dragged)) return;
      delete box.dataset.scrolls;
      timers.delete(box);
    }, STAY));
  };
  const inStrip = (event: PointerEvent) => event.target === scroller && event.clientX >= scroller.getBoundingClientRect().left + scroller.clientWidth;

  const onInput = (event: Event) => {
    if (!(event instanceof KeyboardEvent) || SCROLL_KEYS.has(event.key)) input = performance.now();
  };
  const onScroll = ({ target }: Event) => {
    if (target !== scroller) {
      if (target instanceof HTMLElement) show(target);
    } else if (dragged || pressed || performance.now() - input < FROM_INPUT) {
      input = Math.max(input, performance.now() - FROM_INPUT / 2);
      show(scroller);
    }
  };
  const onDown = (event: PointerEvent) => {
    pressed = true;
    if (!inStrip(event)) return;
    dragged = true;
    show(scroller);
  };
  const release = () => {
    if (dragged) show(scroller);
    dragged = pressed = false;
  };
  const onMove = (event: PointerEvent) => {
    // The browser does not tell of the button let go over a scrollbar.
    if (event.buttons === 0) release();
    const was = over;
    over = inStrip(event);
    if (over || was) show(scroller);
  };
  const onLeave = () => {
    if (over) show(scroller);
    over = false;
  };

  const passive = { capture: true, passive: true };
  const listeners: [EventTarget, string, (event: never) => void][] = [
    [scroller, "wheel", onInput], [window, "keydown", onInput], [scroller, "scroll", onScroll], [scroller, "pointerdown", onDown],
    [window, "pointerup", release], [window, "pointercancel", release], [window, "pointermove", onMove], [document.documentElement, "pointerleave", onLeave],
  ];
  for (const [target, type, listener] of listeners) target.addEventListener(type, listener as EventListener, passive);
  return () => {
    for (const [target, type, listener] of listeners) target.removeEventListener(type, listener as EventListener, passive);
    for (const timer of timers.values()) clearTimeout(timer);
  };
}
