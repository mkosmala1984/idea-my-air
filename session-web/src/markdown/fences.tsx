// How a fenced block is drawn. A renderer registered here for a language replaces the plain code block.
import { memo, useMemo, type ComponentType, type ReactNode } from "react";
import type { Element, Text } from "hast";
import { common, createLowlight } from "lowlight";
import dockerfile from "highlight.js/lib/languages/dockerfile";
import groovy from "highlight.js/lib/languages/groovy";
import powershell from "highlight.js/lib/languages/powershell";
import properties from "highlight.js/lib/languages/properties";
import { CopyButton } from "../thread/CopyButton";

export interface Fence {
  /** The word after the opening fence, lower case; empty when there is none. */
  lang: string;
  code: string;
  /** Whether the closing fence is there: false while the block is written, and for good when the answer was cut off. */
  closed: boolean;
  /** Where the block starts in the whole text: what shows [code], or the words of it, has it as `data-at` for the search. */
  at: number;
}

/** Renderers by language, such as `mermaid` and `chart`; every other block is a [CodeBlock]. */
export const fenceRenderers: Record<string, ComponentType<Fence>> = {};

export function FenceView(fence: Fence) {
  const Renderer = Object.hasOwn(fenceRenderers, fence.lang) ? fenceRenderers[fence.lang] : CodeBlock;
  return <Renderer {...fence} />;
}

const lowlight = createLowlight({ ...common, dockerfile, groovy, powershell, properties });
/** Longer code stays plain: colouring it would hold up the page. */
const HIGHLIGHT_LIMIT = 40_000;

export const CodeBlock = memo(function CodeBlock({ lang, code, at }: Fence) {
  const content = useMemo(
    () => (lowlight.registered(lang) && code.length <= HIGHLIGHT_LIMIT ? tokens(lowlight.highlight(lang, code).children as (Element | Text)[]) : code),
    [lang, code],
  );
  return (
    <figure className="fig" aria-label={lang ? `Code, ${lang}` : "Code"}>
      <figcaption className="fig-head"><span>{lang || "text"}</span><span className="gap" /><CopyButton text={code} /></figcaption>
      <pre className="code" data-at={at}><code>{content}</code></pre>
    </figure>
  );
});

function tokens(nodes: (Element | Text)[]): ReactNode[] {
  return nodes.map((node, i) =>
    node.type === "text" ? node.value : <span key={i} className={(node.properties.className as string[]).join(" ")}>{tokens(node.children as (Element | Text)[])}</span>);
}
