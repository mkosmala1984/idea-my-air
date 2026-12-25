import { createContext, useContext, useEffect, useLayoutEffect, useReducer, useRef, useState, type CSSProperties } from "react";
import { useActions } from "../actions";
import { CodeBlock, type Fence } from "../markdown/fences";
import { CopyButton } from "../thread/CopyButton";
import { useFold } from "../thread/folds";
import { diagrams, DRAWN_AT, type Drawing } from "./diagrams";
import { Undrawable } from "./Undrawable";

/** Whether the page is dark: a diagram is drawn again for it, as Mermaid writes its colours into the drawing. */
export const DarkContext = createContext(false);

export function DiagramView(fence: Fence) {
  const { code, closed, at } = fence;
  const dark = useContext(DarkContext);
  const [, arrived] = useReducer((n: number) => n + 1, 0);
  const drawing = closed ? diagrams.drawn(code, dark) : undefined;
  // Until the new theme's drawing is there the old one stays.
  const shown = useRef<{ code: string; drawing: Drawing } | null>(null);
  if (drawing) shown.current = { code, drawing };
  const missing = closed && !drawing;
  useEffect(() => (missing ? diagrams.want(code, dark, arrived) : undefined), [code, dark, missing]);

  const latest = drawing ?? (closed && shown.current?.code === code ? shown.current.drawing : null);
  if (!latest) return <CodeBlock {...fence} />;
  if ("error" in latest) return <Undrawable kind="diagram" code={code} at={at} error={latest.error} />;
  return <Diagram code={code} at={at} drawing={latest} />;
}

type Drawn = Extract<Drawing, { svg: unknown }>;

/** The fold that shows the source of the diagram [code] in place of its drawing. */
export const sourceFold = (code: string) => `source of ${code}`;

function Diagram({ code, at, drawing }: { code: string; at: number; drawing: Drawn }) {
  const [source, toggle] = useFold(sourceFold(code));
  const [enlarged, setEnlarged] = useState(false);
  return (
    <figure className="fig" aria-label="Diagram">
      <figcaption className="fig-head">
        <span>diagram</span>
        <span className="gap" />
        <button type="button" aria-pressed={source} onClick={toggle}>{source ? "Diagram" : "Source"}</button>
        <CopyButton text={code} />
        <button type="button" aria-haspopup="dialog" onClick={() => setEnlarged(true)}>Enlarge</button>
      </figcaption>
      {source ? <pre className="code" data-at={at}><code>{code}</code></pre> : <Picture drawing={drawing} />}
      {enlarged && <Enlarged drawing={drawing} onClose={() => setEnlarged(false)} />}
    </figure>
  );
}

/** The drawing in a shadow tree, so neither its styles nor the page's reach the other. */
function Picture({ drawing }: { drawing: Drawn }) {
  const ref = useRef<HTMLDivElement>(null);
  // Before the thread measures its turns, so the figure has its height at once.
  useLayoutEffect(() => {
    const root = ref.current!.shadowRoot ?? ref.current!.attachShadow({ mode: "open" });
    const svg = drawing.svg.cloneNode(true) as SVGSVGElement;
    svg.style.cssText = "display: block; width: 100%; height: auto";
    root.replaceChildren(svg);
  }, [drawing]);
  const { width, height } = drawing.svg.viewBox.baseVal;
  return (
    <div className="diagram" role="img" aria-label={`Diagram, ${drawing.type}`} style={{ "--w": width / DRAWN_AT, "--ratio": width / height } as CSSProperties}>
      <div ref={ref} className="picture" />
    </div>
  );
}

const enlarged = () => document.querySelector<HTMLDialogElement>("dialog.enlarged[open]");

/** Whether a diagram covers the page. */
export const isEnlarged = () => enlarged() !== null;

export const closeEnlarged = () => enlarged()?.close();

/** The diagram over the whole page. The browser's own dialog keeps the keyboard in it and gives the focus back. */
function Enlarged({ drawing, onClose }: { drawing: Drawn; onClose: () => void }) {
  const ref = useRef<HTMLDialogElement>(null);
  const { post } = useActions();
  useLayoutEffect(() => {
    const dialog = ref.current!;
    dialog.showModal();
    post({ type: "enlarged", open: true });
    return () => {
      dialog.close();
      post({ type: "enlarged", open: false });
    };
  }, [post]);
  return (
    <dialog ref={ref} className="enlarged" aria-label="Enlarged diagram" onClose={onClose}>
      <div className="fig-head"><span>diagram</span><span className="gap" /><button type="button" onClick={() => ref.current!.close()}>Close</button></div>
      <Picture drawing={drawing} />
    </dialog>
  );
}
