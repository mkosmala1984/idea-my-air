// The page's side of the bridge: window.mySession for the plugin, and the queue of what the page posts.
import { parseMessage, type PageMessage, type PluginMessage } from "./protocol";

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
  const report = (error: unknown) => {
    if (typeof error === "object" && error !== null) {
      if (reported.has(error)) return;
      reported.add(error);
    }
    post({ type: "scriptError", message: error instanceof Error ? (error.stack ?? error.message) : String(error) });
  };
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
      try {
        onMessage(parseMessage(json));
      } catch (error) {
        report(error);
        throw error;
      }
    },
  };
  win.addEventListener("error", (event) => report(event.error ?? event.message));
  win.addEventListener("unhandledrejection", (event) => report(event.reason));
  return { post, report };
}
