import { createRoot } from "react-dom/client";
import "./session.css";
import { App } from "./App";
import { installBridge } from "./bridge";
import { receive } from "./receive";
import { ThreadStore } from "./store";
import { showSample } from "./sample";

const store = new ThreadStore();
const bridge = installBridge(window, (message) => receive(store, message));
// What no Guard caught comes here after React has taken the thread down; the plugin says so and offers a new page.
createRoot(document.getElementById("root")!, { onUncaughtError: (error) => bridge.end(error) }).render(<App store={store} bridge={bridge} />);

// A plain browser opens the built file or the dev server. JCEF serves loadHTML from file:///jbcefbrowser/ or the address
// the plugin gives.
const plainBrowser = location.hostname === "localhost" || (location.protocol === "file:" && !location.pathname.startsWith("/jbcefbrowser/"));
if (plainBrowser) showSample(window);
