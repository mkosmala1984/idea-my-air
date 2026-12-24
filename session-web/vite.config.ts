import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import { viteSingleFile } from "vite-plugin-singlefile";
import { mermaidSource } from "./mermaid-source";

// One self-contained HTML file: the plugin loads it with JBCefBrowser.loadHTML, so nothing may be fetched.
export default defineConfig({
  plugins: [react(), mermaidSource(), viteSingleFile()],
  build: {
    outDir: "../src/main/resources/session",
    emptyOutDir: false,
    assetsInlineLimit: Number.MAX_SAFE_INTEGER,
  },
});
