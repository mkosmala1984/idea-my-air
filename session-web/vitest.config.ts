import { defineConfig } from "vitest/config";

// jsdom runs a script element in a world of its own, so the tests get Mermaid as a module instead of as mermaid-source.ts makes it.
const mermaidModule = {
  name: "mermaid-module",
  resolveId: (id: string) => (id === "virtual:mermaid-source" ? "\0mermaid-module" : undefined),
  load: (id: string) => (id === "\0mermaid-module" ? 'import mermaid from "mermaid"; globalThis.mermaid = mermaid; export default "";' : undefined),
};

// Test files run one after another, as in canvas-web: in parallel, about one run in five saw some import (settle, a
// component) as undefined, whichever file it was in.
export default defineConfig({ plugins: [mermaidModule], test: { environment: "jsdom", css: false, fileParallelism: false } });
