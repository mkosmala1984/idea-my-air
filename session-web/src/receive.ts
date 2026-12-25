import { closeEnlarged } from "./figures";
import { askFind } from "./find/ask";
import type { PluginMessage } from "./protocol";
import type { ThreadStore } from "./store";

/** Takes a message of the plugin: to the thread, to the diagram over it, or to the search. */
export function receive(store: ThreadStore, message: PluginMessage) {
  if (message.type === "closeEnlarged") closeEnlarged();
  else if (message.type === "find") askFind(message.step);
  else store.apply(message);
}
