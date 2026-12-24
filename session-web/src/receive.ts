import { closeEnlarged } from "./figures";
import type { PluginMessage } from "./protocol";
import type { ThreadStore } from "./store";

/** Takes a message of the plugin: to the thread, or to the diagram over it. */
export function receive(store: ThreadStore, message: PluginMessage) {
  if (message.type === "closeEnlarged") closeEnlarged();
  else store.apply(message);
}
