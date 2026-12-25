let list: (() => void) | null = null;

/** The thread shown takes the calls of [askOutline]; the result ends that. */
export function onOutline(run: () => void): () => void {
  list = run;
  return () => {
    if (list === run) list = null;
  };
}

/** Opens the list of the user's messages, or closes it. */
export const askOutline = () => list?.();
