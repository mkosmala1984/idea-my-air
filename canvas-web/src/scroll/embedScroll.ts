// Smart scroll latching adapted from Whiteboard's document-embed-scroll.ts:
// Vertical wheel gestures starting on the page glide seamlessly past embedded React Flow boards without getting
// trapped; gestures starting inside a scrollable CodePeek or Diff latch to it, and Ctrl/Meta+wheel keeps zooming boards.
import { useEffect, type RefObject } from "react";

/** Quiet time that ends a wheel gesture; trackpad momentum keeps it going. */
export const WHEEL_GESTURE_REST_MS = 150;

const EMBEDS = ".myair-board, .myair-codepeek, .myair-diff";
const SCROLLING_EMBEDS = ".myair-codepeek-body, .myair-diff";

/** Attaches smart embed wheel routing to [regionRef] (falls back to window scrolling when [region] is not scrollable itself). */
export function useCanvasEmbedScroll(regionRef: RefObject<HTMLElement | null>) {
  useEffect(() => {
    const region = regionRef.current;
    if (!region) return;
    return routeCanvasEmbedScroll(region);
  }, [regionRef]);
}

export function routeCanvasEmbedScroll(region: HTMLElement): () => void {
  let lastWheelAt = Number.NEGATIVE_INFINITY;
  let latched: Element | null = null;
  let activeBoard: Element | null = null;

  // Clicking into a board lets the user intentionally zoom/pan it with the wheel until they click elsewhere.
  const onPointerDown = (e: PointerEvent) => {
    const target = e.target instanceof Element ? e.target : null;
    activeBoard = target?.closest(".myair-board") ?? null;
  };

  const onWheel = (event: WheelEvent) => {
    const now = performance.now();
    const startsGesture = now - lastWheelAt > WHEEL_GESTURE_REST_MS;
    lastWheelAt = now;

    if (startsGesture) latched = null;

    if (
      event.ctrlKey ||
      event.metaKey ||
      event.shiftKey ||
      event.deltaY === 0 ||
      Math.abs(event.deltaX) > Math.abs(event.deltaY) ||
      !(event.target instanceof Element)
    ) {
      return;
    }

    const target = event.target;
    const embed = target.closest(EMBEDS);
    if (!embed || !region.contains(embed)) return;

    const scrolling = target.closest(SCROLLING_EMBEDS);
    if (startsGesture && scrolling && embed.contains(scrolling) && canScrollVertically(scrolling)) {
      latched = scrolling;
    }

    if (latched?.isConnected && latched.contains(target)) {
      return;
    }

    // Only intercept React Flow boards when the user did not click into the board to focus it.
    if (!embed.matches(".myair-board") || embed === activeBoard) return;

    event.preventDefault();
    event.stopPropagation();
    const delta = wheelPixels(event, region);
    if (isNativeOverflow(region)) {
      region.scrollBy({ top: delta, behavior: "instant" as ScrollBehavior });
    } else {
      window.scrollBy({ top: delta, behavior: "instant" as ScrollBehavior });
    }
  };

  document.addEventListener("pointerdown", onPointerDown, true);
  region.addEventListener("wheel", onWheel, { capture: true, passive: false });
  return () => {
    document.removeEventListener("pointerdown", onPointerDown, true);
    region.removeEventListener("wheel", onWheel, { capture: true });
  };
}

function wheelPixels(event: WheelEvent, region: HTMLElement): number {
  if (event.deltaMode === WheelEvent.DOM_DELTA_LINE) {
    const lineHeight = parseFloat(getComputedStyle(region).lineHeight) || 20;
    return event.deltaY * lineHeight;
  }
  if (event.deltaMode === WheelEvent.DOM_DELTA_PAGE) {
    return event.deltaY * (region.clientHeight || window.innerHeight);
  }
  return event.deltaY;
}

function canScrollVertically(el: Element): boolean {
  for (let cur: Element | null = el; cur; cur = cur.parentElement) {
    if (isNativeOverflow(cur)) return true;
    if (cur.matches(EMBEDS)) break;
  }
  return false;
}

function isNativeOverflow(el: Element): boolean {
  const { overflowY } = getComputedStyle(el);
  return (overflowY === "auto" || overflowY === "scroll") && el.scrollHeight > el.clientHeight + 1;
}
