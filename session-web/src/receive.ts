import { closeEnlarged } from "./figures";
import { askFind } from "./find/ask";
import { askOutline } from "./outline/ask";
import type { PluginMessage } from "./protocol";
import type { ThreadStore } from "./store";

/** Takes a message of the plugin: to the thread, to the diagram over it, to the search, or to the list of messages. */
export function receive(store: ThreadStore, message: PluginMessage) {
  if (message.type === "closeEnlarged") closeEnlarged();
  else if (message.type === "find") askFind(message.step);
  else if (message.type === "outline") askOutline();
  else store.apply(message);
}
