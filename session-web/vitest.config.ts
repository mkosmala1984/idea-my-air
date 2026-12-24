import { defineConfig } from "vitest/config";

// Test files run one after another, as in canvas-web: in parallel, about one run in five saw some import (settle, a
// component) as undefined, whichever file it was in.
export default defineConfig({ test: { environment: "jsdom", css: false, fileParallelism: false } });
