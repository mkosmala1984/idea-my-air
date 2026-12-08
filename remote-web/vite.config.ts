import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import os from "node:os";
import path from "node:path";

export default defineConfig(({ mode }) => ({
  plugins: [react()],
  build: {
    outDir:
      mode === "live"
        ? path.join(os.homedir(), ".my-air", "remote-web")
        : path.resolve(__dirname, "../src/main/resources/remote-web"),
    emptyOutDir: true,
    sourcemap: false,
  },
  server: {
    port: 5174,
    proxy: {
      "/api/remote": {
        target: "http://127.0.0.1:7890",
        changeOrigin: true,
      },
    },
  },
}));
