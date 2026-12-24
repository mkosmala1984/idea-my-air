// What the reader opened or closed. Kept outside the turns, which come and go with the viewport and with every update.
import { createContext, useCallback, useContext, useSyncExternalStore } from "react";

export class Folds {
  private open = new Map<string, boolean>();
  private listeners = new Set<() => void>();

  /** [onToggle] hears of a toggle before the page changes for it. */
  constructor(private readonly onToggle: () => void = () => {}) {}

  isOpen(key: string, byDefault: boolean): boolean {
    return this.open.get(key) ?? byDefault;
  }

  set(key: string, open: boolean) {
    this.onToggle();
    this.open.set(key, open);
    this.listeners.forEach((listener) => listener());
  }

  subscribe = (listener: () => void) => {
    this.listeners.add(listener);
    return () => void this.listeners.delete(listener);
  };
}

export const FoldsContext = createContext<Folds | null>(null);

export function useFold(key: string, byDefault = false): [boolean, () => void] {
  const folds = useContext(FoldsContext);
  if (!folds) throw new Error("no FoldsContext around this component");
  const open = useSyncExternalStore(folds.subscribe, () => folds.isOpen(key, byDefault));
  const toggle = useCallback(() => folds.set(key, !folds.isOpen(key, byDefault)), [folds, key, byDefault]);
  return [open, toggle];
}
