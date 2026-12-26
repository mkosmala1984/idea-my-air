import { createContext, useContext } from "react";
import type { PageMessage } from "./protocol";

/** What a component of the thread can ask for. */
export interface Actions {
  post(message: PageMessage): void;
  report(error: unknown): void;
  /** Says [text] to a screen reader. */
  announce(text: string): void;
}

export const ActionsContext = createContext<Actions | null>(null);

export function useActions(): Actions {
  const actions = useContext(ActionsContext);
  if (!actions) throw new Error("no ActionsContext around this component");
  return actions;
}
