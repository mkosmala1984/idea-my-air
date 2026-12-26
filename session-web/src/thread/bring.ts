/**
 * Scrolls until [y], how far below the top of [scroller] something stands, is [wanted]. The turns that come into sight
 * around it have other heights than estimated; each round measures some more ([settle]).
 */
export function bring(scroller: Element, y: () => number, wanted: number, settle: () => void) {
  for (let i = 0; i < 10; i++) {
    const was = scroller.scrollTop;
    scroller.scrollTop += y() - wanted;
    settle();
    if (Math.abs(y() - wanted) < 1 || scroller.scrollTop === was) break;
  }
}
