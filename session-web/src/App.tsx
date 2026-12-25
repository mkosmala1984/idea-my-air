import { useCallback, useEffect, useMemo, useRef, useState, useSyncExternalStore } from "react";
import { ActionsContext } from "./actions";
import { DarkContext, isEnlarged } from "./figures";
import type { Bridge } from "./bridge";
import { PointsContext, usePoints } from "./thread/points";
import type { Turn } from "./protocol";
import type { ThreadStore } from "./store";
import { SelectionCopy } from "./thread/SelectionCopy";
import { ThreadView } from "./thread/ThreadView";

const STATE_NEWS: Record<Turn["state"], string> = {
  working: "Claude is working", done: "Claude has finished", interrupted: "The turn was interrupted", failed: "The turn failed",
};

export function App({ store, bridge }: { store: ThreadStore; bridge: Bridge }) {
  const thread = useSyncExternalStore(store.subscribe, store.snapshot);
  const [news, setNews] = useState("");
  const announce = useCallback((text: string) => setNews(text), []);
  const actions = useMemo(() => ({ ...bridge, announce }), [bridge, announce]);

  // A screen reader hears when a turn starts and ends, not every word of it.
  const last = thread.turns.at(-1);
  const heard = useRef<{ epoch: number; key: string } | null>(null);
  useEffect(() => {
    if (!last) return;
    const key = `${last.id} ${last.state}`;
    if (heard.current?.epoch === thread.epoch && heard.current.key !== key) setNews(STATE_NEWS[last.state]);
    heard.current = { epoch: thread.epoch, key };
  }, [thread.epoch, last]);

  useEffect(() => bridge.post({ type: "ready" }), [bridge]);

  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent) => {
      // An enlarged diagram closes by itself, and a chart lets go of its point.
      if (event.key === "Escape" && !event.defaultPrevented && !isEnlarged()) bridge.post({ type: "interrupt" });
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [bridge]);

  const points = usePoints(thread);
  return (
    <ActionsContext.Provider value={actions}>
      <div className="sr-only" role="status">{news}</div>
      <DarkContext.Provider value={thread.dark}>
        <PointsContext.Provider value={points}>
          <ThreadView key={thread.epoch} thread={thread} />
        </PointsContext.Provider>
      </DarkContext.Provider>
      <SelectionCopy on={thread.look.copySelection} />
    </ActionsContext.Provider>
  );
}
