// A prompt's text in parts: what the user typed and what they pasted, and how much of each shows at first.
import type { Prompt } from "../protocol";

export interface PromptPart { pasted: boolean; text: string }

/** The parts in their order. The empty lines between them are left out, as each stands on its own; a prompt of images alone is one empty part. */
export function partsOf(prompt: Prompt): PromptPart[] {
  if (prompt.pastes.length === 0) return [{ pasted: false, text: prompt.text }];
  const parts: PromptPart[] = [];
  let at = 0;
  for (const { from, to } of prompt.pastes) {
    parts.push({ pasted: false, text: prompt.text.slice(at, from).trim() }, { pasted: true, text: prompt.text.slice(from, to) });
    at = to;
  }
  parts.push({ pasted: false, text: prompt.text.slice(at).trim() });
  return parts.filter((part) => part.text !== "");
}

/** Whether typed text is long enough to show only its beginning until asked for the rest, where that hides anything. */
export function isLong(text: string): boolean {
  return text.length > 1400 || text.split("\n").length > 14;
}

/** What shows of a long paste. */
const PASTE_LINES = 6;
const PASTE_CHARS = 600;

/** The beginning of a [pasted] text too long to show whole at first, or null. */
export function beginning(pasted: string): string | null {
  const lines = pasted.split("\n");
  // A button that hides a line or two would take their place.
  if (lines.length <= PASTE_LINES + 2 && pasted.length <= PASTE_CHARS * 1.5) return null;
  // Not in the middle of a character of two units.
  return lines.slice(0, PASTE_LINES).join("\n").slice(0, PASTE_CHARS).replace(/[\uD800-\uDBFF]$/, "");
}
