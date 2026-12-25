/** What the plugin or a key asks of the search: 0 opens it, 1 and -1 go to the next match and the one before. */
export type FindStep = -1 | 0 | 1;

let search: ((step: FindStep) => void) | null = null;
let closing: (() => void) | null = null;

/** The thread shown takes the calls of [askFind] and [closeFind]; the result ends that. */
export function onFind(run: (step: FindStep) => void, close: () => void): () => void {
  search = run;
  closing = close;
  return () => {
    if (search === run) search = closing = null;
  };
}

export const askFind = (step: FindStep) => search?.(step);

/** Closes the search if it is open, for what comes in its place. */
export const closeFind = () => closing?.();
