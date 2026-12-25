// What can be done at the user's messages, for whichever of them is drawn.
import { createContext, useMemo } from "react";
import type { Points } from "../protocol";
import type { Thread } from "../store";
import { NO_POINTS } from "../store";

/** Why neither can be done at the message of a turn, null when it can. */
export interface PointReasons {
  rewind(turn: string): string | null;
  newSession(turn: string): string | null;
}

/** The plugin says the same in its menu (Points.kt). */
export const COMPACTED = "The conversation was compacted after this message, and Claude keeps only a summary of it";

export function reasonsOf(points: Points, turns: readonly { id: string }[]): PointReasons {
  const covered = new Set(points.compacted === null ? [] : turns.slice(0, turns.findIndex((turn) => turn.id === points.compacted) + 1).map((turn) => turn.id));
  return { rewind: (turn) => points.rewind ?? (covered.has(turn) ? COMPACTED : null), newSession: () => points.newSession };
}

/** Another value only when a turn comes or the points change, or every word of an answer would draw the whole thread anew. */
export function usePoints({ points, turns, epoch }: Thread): PointReasons {
  // eslint-disable-next-line react-hooks/exhaustive-deps
  return useMemo(() => reasonsOf(points, turns), [points, epoch, turns.length]);
}

export const PointsContext = createContext<PointReasons>(reasonsOf(NO_POINTS, []));
