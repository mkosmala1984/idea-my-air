// What the component tests share: a page with the real store and bridge, and what it posts.
import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { App } from "./App";
import { installBridge } from "./bridge";
import type { Item, PageMessage, PluginMessage, ToolItem, Turn } from "./protocol";
import { receive } from "./receive";
import { PLAIN_LOOK, ThreadStore } from "./store";

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;
// jsdom lays nothing out, so there is nothing to observe either.
globalThis.ResizeObserver ??= class { observe() {} unobserve() {} disconnect() {} };

// Nor is there anything at a point.
document.caretPositionFromPoint ??= () => null;

// Nor highlights, which the tests read here.
globalThis.CSS ??= {} as typeof CSS;
CSS.escape ??= (value) => value.replace(/["\\]/g, "\\$&");
Object.assign(CSS, { highlights: new Map() });
globalThis.Highlight ??= class extends Set { priority = 0; } as unknown as typeof Highlight;
Range.prototype.getBoundingClientRect ??= () => new DOMRect();

// Nor animations.
HTMLElement.prototype.animate ??= () => ({}) as Animation;

// Nor has it popovers.
HTMLElement.prototype.showPopover ??= () => {};

export interface Page {
  root: HTMLElement;
  posted: PageMessage[];
  apply(message: PluginMessage): void;
  reset(...turns: Turn[]): void;
  click(name: string | RegExp): void;
  button(name: string | RegExp): HTMLElement;
  close(): void;
}

export function openPage(): Page {
  const element = document.body.appendChild(document.createElement("div"));
  const store = new ThreadStore((fn) => fn());
  const bridge = installBridge(window, (message) => receive(store, message));
  const posted: PageMessage[] = [];
  window.mySessionPost = (json) => posted.push(JSON.parse(json));
  let root!: Root;
  act(() => {
    root = createRoot(element);
    root.render(<App store={store} bridge={bridge} />);
  });
  const apply = (message: PluginMessage) => act(() => window.mySession.apply(JSON.stringify(message)));
  const button = (name: string | RegExp) => {
    const found = [...element.querySelectorAll<HTMLElement>("button, [role=link]")].filter((b) => (typeof name === "string" ? b.textContent!.trim() === name : name.test(b.textContent!)));
    if (found.length !== 1) throw new Error(`${found.length} buttons named ${name}`);
    return found[0];
  };
  return {
    root: element, posted, apply, button,
    reset: (...turns) => apply({ type: "reset", turns, dark: false, look: PLAIN_LOOK }),
    click: (name) => act(() => button(name).click()),
    close: () => {
      act(() => root.unmount());
      element.remove();
    },
  };
}

export const TIME = "2026-12-24T14:00:00.000Z";

export function turn(items: Item[], rest: Partial<Turn> = {}): Turn {
  return { id: "t", prompt: { text: "Do it", images: [], time: TIME, pastes: [] }, state: "done", started: TIME, ended: "2026-12-24T14:00:48.000Z", items, changes: null, ...rest };
}

export function tool(id: string, name: string, rest: Partial<ToolItem> = {}): ToolItem {
  return { kind: "tool", id, name, summary: `${name} ${id}`, state: "done", input: { command: "x" }, result: `result of ${id}`, truncated: false, patch: null, images: [], ...rest };
}

export function text(id: string, markdown: string, streaming = false): Item {
  return { kind: "text", id, markdown, streaming };
}
