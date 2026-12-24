import { build } from "esbuild";
import type { Plugin } from "vite";

const ID = "virtual:mermaid-source";

/** Left out of the page: 1.7 MB for a second layout engine (the page sets the smaller one, dagre) and for formulas in labels. */
const LEFT_OUT: Record<string, string> = {
  "elkjs/lib/elk.bundled.js": "the elk layout is not available",
  katex: "formulas in labels are not available",
};

/**
 * Mermaid as one script in a string. The page runs it when the first diagram is drawn, so a thread without diagrams pays
 * for its bytes only: bundled as a module, all of it would run as the page opens.
 */
export function mermaidSource(): Plugin {
  let root = "";
  return {
    name: "mermaid-source",
    configResolved: (config) => void (root = config.root),
    resolveId: (id) => (id === ID ? `\0${ID}` : undefined),
    async load(id) {
      if (id !== `\0${ID}`) return;
      const { outputFiles } = await build({
        stdin: { contents: 'import mermaid from "mermaid"; globalThis.mermaid = mermaid;', resolveDir: root },
        bundle: true, minify: true, format: "iife", target: "es2022", charset: "utf8", legalComments: "none", write: false,
        plugins: [{
          name: "left-out",
          setup(b) {
            b.onResolve({ filter: /^(katex|elkjs\/lib\/elk\.bundled\.js)$/ }, ({ path }) => ({ path, namespace: "left-out" }));
            b.onLoad({ filter: /.*/, namespace: "left-out" }, ({ path }) => ({
              contents: `const no = () => { throw new Error(${JSON.stringify(LEFT_OUT[path])}); }; export default class { constructor() { no(); } static renderToString = no; }`,
            }));
          },
        }],
      });
      return `export default ${JSON.stringify(outputFiles[0].text)};`;
    },
  };
}
