// How the thread looks, put into the page: attributes and CSS variables of the root, which session.css reads.
import { createContext } from "react";
import type { Look } from "./protocol";
import { PLAIN_LOOK } from "./store";

export const LookContext = createContext<Look>(PLAIN_LOOK);

/** Every value has passed the check of protocol.ts, so none can hold more than itself. */
export function applyLook(dark: boolean, look: Look) {
  const { dataset, style } = document.documentElement;
  dataset.theme = dark ? "dark" : "light";
  dataset.prompt = look.promptStyle;
  dataset.promptWeight = look.promptBold ? "bold" : "normal";
  dataset.promptGround = look.promptColor ? "own" : "theme";
  style.fontSize = `${look.fontSize}px`;
  const set = (name: string, value: string | null) => (value === null ? style.removeProperty(name) : style.setProperty(name, value));
  set("--family", look.fontFamily && `"${look.fontFamily}", "Segoe UI", sans-serif`);
  set("--ink", look.textColor);
  set("--mono", look.codeFamily && `"${look.codeFamily}", "JetBrains Mono", monospace`);
  set("--code-ink", look.codeColor);
  set("--prompt-ground", look.promptColor);
  set("--width", look.width === null ? "100vw" : `${look.width}px`);
}

/** Whether a turn may take another height in [b] than in [a]. */
export function resizes(a: Look, b: Look): boolean {
  return a.fontFamily !== b.fontFamily || a.codeFamily !== b.codeFamily || a.fontSize !== b.fontSize || a.width !== b.width ||
    a.promptStyle !== b.promptStyle || a.promptBold !== b.promptBold || a.promptMarkdown !== b.promptMarkdown || a.showWork !== b.showWork;
}
