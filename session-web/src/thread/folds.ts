// What the reader opened or closed. Kept outside the turns, which come and go with the viewport and with every update.
import { createContext, useCallback, useContext, useSyncExternalStore } from "react";

export class Folds {
  private open = new Set<string>();
  /** What the search opened, until it goes on or closes. */
  private lent = new Set<string>();
  private listeners = new Set<() => void>();

  /** [onToggle] hears of a toggle before the page changes for it. */
  constructor(private readonly onToggle: () => void = () => {}) {}

  isOpen(key: string): boolean {
    return this.open.has(key);
  }

  set(key: string, open: boolean) {
    this.onToggle();
    this.lent.delete(key);
    if (open) this.open.add(key);
    else this.open.delete(key);
    this.listeners.forEach((listener) => listener());
  }

  /** Opens [keys] for the search and closes what it had opened before; what the reader opened or closed since stays theirs. */
  lend(keys: readonly string[]) {
    for (const key of this.lent) if (!keys.includes(key)) {
      this.lent.delete(key);
      this.open.delete(key);
    }
    for (const key of keys) if (!this.open.has(key)) {
      this.lent.add(key);
      this.open.add(key);
    }
    this.listeners.forEach((listener) => listener());
  }

  subscribe = (listener: () => void) => {
    this.listeners.add(listener);
    return () => void this.listeners.delete(listener);
  };
}

export const FoldsContext = createContext<Folds | null>(null);

export function useFold(key: string): [boolean, () => void] {
  const folds = useContext(FoldsContext);
  if (!folds) throw new Error("no FoldsContext around this component");
  const open = useSyncExternalStore(folds.subscribe, () => folds.isOpen(key));
  const toggle = useCallback(() => folds.set(key, !folds.isOpen(key)), [folds, key]);
  return [open, toggle];
}
