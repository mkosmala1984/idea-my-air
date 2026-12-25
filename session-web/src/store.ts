// The thread the page shows, as the plugin's messages leave it. No React here, so tests drive it directly.
import type { Look, PluginMessage, Points, Turn } from "./protocol";

/** The page before the plugin says how it looks, and the plugin's defaults. */
export const PLAIN_LOOK: Look = { fontFamily: null, fontSize: 14, textColor: null, codeFamily: null, codeColor: null, promptStyle: "block", promptColor: null, promptBold: false, promptMarkdown: false, width: 812, copySelection: true, showWork: true };

/** What changes the thread. */
export type ThreadMessage = Exclude<PluginMessage, { type: "closeEnlarged" | "find" | "outline" }>;

export interface Thread {
  /** Changes with every reset: folds, heights and the reading place of one thread mean nothing in another. */
  epoch: number;
  turns: readonly Turn[];
  dark: boolean;
  look: Look;
  points: Points;
}

/** Until the plugin says otherwise. */
export const NO_POINTS: Points = { rewind: "Claude is still starting", newSession: "Claude is still starting", compacted: null };

export function reduce(thread: Thread, message: ThreadMessage): Thread {
  switch (message.type) {
    case "reset":
      return { ...thread, epoch: thread.epoch + 1, turns: message.turns, dark: message.dark, look: message.look };
    case "theme":
      return { ...thread, dark: message.dark, look: message.look };
    case "points":
      return { ...thread, points: { rewind: message.rewind, newSession: message.newSession, compacted: message.compacted } };
    case "turn": {
      const at = lastIndex(thread.turns, message.turn.id);
      return { ...thread, turns: at < 0 ? [...thread.turns, message.turn] : replaced(thread.turns, at, message.turn) };
    }
    case "delta": {
      const at = lastIndex(thread.turns, message.turn);
      if (at < 0) throw new Error(`delta for unknown turn ${message.turn}`);
      const turn = thread.turns[at];
      const itemAt = lastIndex(turn.items, message.item);
      if (itemAt < 0) throw new Error(`delta for unknown item ${message.item} of turn ${message.turn}`);
      const item = turn.items[itemAt];
      if (item.kind !== "text" || !item.streaming) throw new Error(`delta for item ${message.item}, which is not a streaming text`);
      const items = replaced(turn.items, itemAt, { ...item, markdown: item.markdown + message.text });
      return { ...thread, turns: replaced(thread.turns, at, { ...turn, items }) };
    }
  }
}

function lastIndex(list: readonly { id: string }[], id: string): number {
  return list.findLastIndex((entry) => entry.id === id);
}

function replaced<T>(list: readonly T[], at: number, value: T): T[] {
  const copy = list.slice();
  copy[at] = value;
  return copy;
}

/** Holds the thread; listeners hear of any number of changes once per frame ([schedule]). */
export class ThreadStore {
  private thread: Thread = { epoch: 0, turns: [], dark: false, look: PLAIN_LOOK, points: NO_POINTS };
  private listeners = new Set<() => void>();
  private scheduled = false;
  private shown = this.thread;

  constructor(private readonly schedule: (fn: () => void) => void = (fn) => void requestAnimationFrame(fn)) {}

  apply(message: ThreadMessage) {
    this.thread = reduce(this.thread, message);
    if (this.scheduled) return;
    this.scheduled = true;
    this.schedule(() => {
      this.scheduled = false;
      this.shown = this.thread;
      this.listeners.forEach((listener) => listener());
    });
  }

  /** The thread as of the last frame. */
  snapshot = () => this.shown;

  subscribe = (listener: () => void) => {
    this.listeners.add(listener);
    return () => void this.listeners.delete(listener);
  };
}
