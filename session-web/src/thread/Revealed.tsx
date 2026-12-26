// Claude's hidden work of which a search shows the one piece its match is in.
import { createContext, type ReactNode } from "react";

/** The turn's and the item's id, joined by a slash, of what shows although claude's work is hidden. */
export const RevealedContext = createContext<string | null>(null);

export function Revealed({ children }: { children: ReactNode }) {
  return (
    <div className="revealed" role="group" aria-label="Claude's hidden work, shown for the search">
      <div className="label">From Claude's hidden work, shown while you search</div>
      {children}
    </div>
  );
}
