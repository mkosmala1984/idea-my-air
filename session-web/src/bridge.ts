// The page's side of the bridge: window.mySession for the plugin, and the queue of what the page posts.
import { checkMessage, type PageMessage, type PluginMessage } from "./protocol";

declare global {
  interface Window {
    /** Called by the plugin (executeJavaScript). */
    mySession: { apply(json: string): void };
    /** Set by the plugin (JBCefJSQuery), which it can only do once the page has loaded; absent in a plain browser. */
    mySessionPost?: (json: string) => void;
  }
}

export interface Bridge {
  post(message: PageMessage): void;
  /** Reports [error] once, however many handlers it passes. */
  report(error: unknown): void;
  /** Says that [error] left the page without the thread. */
  end(error: unknown): void;
}

/**
 * Installs `mySession` on [win]. What is posted before the plugin sets `mySessionPost` waits, and goes out in order the
 * moment it is set, so `ready` never depends on which of the two was first.
 */
export function installBridge(win: Window, onMessage: (message: PluginMessage) => void): Bridge {
  let send = win.mySessionPost;
  const waiting: PageMessage[] = [];
  const reported = new WeakSet<object>();
  const post = (message: PageMessage) => {
    if (send) send(JSON.stringify(message));
    else waiting.push(message);
  };
  const once = (type: "scriptError" | "ended", error: unknown) => {
    if (typeof error === "object" && error !== null) {
      if (reported.has(error)) return;
      reported.add(error);
    }
    post({ type, message: textOf(error) });
  };
  const report = (error: unknown) => once("scriptError", error);
  const end = (error: unknown) => once("ended", error);
  Object.defineProperty(win, "mySessionPost", {
    configurable: true,
    get: () => send,
    set: (fn: (json: string) => void) => {
      send = fn;
      waiting.splice(0).forEach(post);
    },
  });
  win.mySession = {
    apply(json) {
      let type: unknown;
      try {
        const value = JSON.parse(json);
        type = value?.type;
        onMessage(checkMessage(value));
      } catch (error) {
        // Without the thread it was to show, the page would stay empty or show another one.
        if (type === "reset") end(error);
        else report(error);
        throw error;
      }
    },
  };
  win.addEventListener("error", (event) => {
    // The browser's notice, not an error: what a ResizeObserver changed itself it hears of in the next frame.
    if (!event.error && event.message.startsWith("ResizeObserver loop")) return;
    report(event.error ?? event.message);
  });
  win.addEventListener("unhandledrejection", (event) => report(event.reason));
  return { post, report, end };
}

function textOf(error: unknown): string {
  return error instanceof Error ? (error.stack ?? error.message) : String(error);
}
