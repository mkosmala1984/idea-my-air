// What counts as a match, for the thread's model and for the page alike: both are put into the same form first.

/** Parts two blocks, rows or cells: no query holds it, so no match runs from one into the next. */
export const BREAK = "\uFFFF";

/** [text] without its case and with every kind of white space as a space, character for character as long as before. */
export function plain(text: string): string {
  const spaced = text.replace(/\s/g, " ");
  const lower = spaced.toLowerCase();
  // A few letters are longer in lower case (İ), which would shift all that follow.
  return lower.length === spaced.length ? lower : spaced.replace(/[^]/g, (c) => (c.toLowerCase().length === 1 ? c.toLowerCase() : c));
}

/** Where [needle] stands in [text], both made [plain]; matches do not overlap. */
export function* matches(text: string, needle: string): Generator<number> {
  for (let at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length)) yield at;
}

export function countOf(text: string, needle: string): number {
  let count = 0;
  for (const _ of matches(text, needle)) count++;
  return count;
}
