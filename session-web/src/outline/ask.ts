let list: (() => void) | null = null;
let closing: (() => void) | null = null;

/** The thread shown takes the calls of [askOutline] and [closeOutline]; the result ends that. */
export function onOutline(run: () => void, close: () => void): () => void {
  list = run;
  closing = close;
  return () => {
    if (list === run) list = closing = null;
  };
}

/** Opens the list of the user's messages, or closes it. */
export const askOutline = () => list?.();

/** Closes the list if it is open, for what comes in its place. */
export const closeOutline = () => closing?.();
