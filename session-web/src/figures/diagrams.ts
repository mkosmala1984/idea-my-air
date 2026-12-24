// Diagrams, drawn by Mermaid one after another and kept: a figure that leaves the page and comes back is not laid out again.
import type { Mermaid, MermaidConfig } from "mermaid";
import source from "virtual:mermaid-source";
import { makeReadable, mix, rgbOf } from "./contrast";
import { safeSvg } from "./safeSvg";

export type Drawing = { svg: SVGSVGElement; width: number; type: string } | { error: string };

/** The size of a diagram's text; the page scales the drawing with its own font. */
export const DRAWN_AT = 14;
/** The drawings kept, each one some tens of kilobytes. */
const KEPT = 200;

declare global {
  // eslint-disable-next-line no-var
  var mermaid: Mermaid | undefined;
}

/** Mermaid itself, run the first time it is needed. */
export function mermaid(): Mermaid {
  if (!globalThis.mermaid) {
    const script = document.createElement("script");
    script.textContent = source;
    document.head.append(script);
    script.remove();
    if (!globalThis.mermaid) throw new Error("the Mermaid script did not run");
  }
  return globalThis.mermaid;
}

const SURFACE = { light: "#ffffff", dark: "#1e1f22" };
/** The colours of session.css, which Mermaid cannot read: it computes others from them. */
const SERIES = {
  light: ["#257de0", "#f47230", "#00b894", "#f2a600", "#ee7fac", "#008a17", "#6a4ce2", "#ec4647"],
  dark: ["#338ced", "#e76624", "#00a888", "#d28e05", "#e24d8b", "#0aac23", "#9887ef", "#eb6263"],
};

export function configOf(dark: boolean): MermaidConfig {
  const theme = dark ? "dark" : "light";
  const ink = dark ? "#dfe1e5" : "#1f2024";
  const surface = SURFACE[theme];
  const soft = dark ? "#25324d" : "#edf3ff";
  const side = dark ? "#2b2d30" : "#f7f8fa";
  const line = dark ? "#5a5d63" : "#b9bdc6";
  const accent = dark ? "#7aa5fb" : "#2f6ae0";
  const series = SERIES[theme];
  const tint = (hue: string, share: number) => `#${mix(rgbOf(hue), rgbOf(surface), share).map((c) => c.toString(16).padStart(2, "0")).join("")}`;
  const numbered = (name: string, count: number, value: (i: number) => string) => Object.fromEntries(Array.from({ length: count }, (_, i) => [name + i, value(i)]));
  return {
    startOnLoad: false,
    securityLevel: "strict",
    suppressErrorRendering: true,
    htmlLabels: false,
    layout: "dagre",
    look: "classic",
    flowchart: { minNodeWidth: 60 },
    state: { minNodeWidth: 0 },
    sequence: { height: 40 },
    gantt: { fontSize: 13, sectionFontSize: 13, barHeight: 24 },
    journey: { textPlacement: "tspan" },
    theme: "base",
    fontSize: DRAWN_AT,
    fontFamily: 'Inter, "Segoe UI", sans-serif',
    themeVariables: {
      darkMode: dark, background: surface, fontSize: `${DRAWN_AT}px`,
      primaryColor: soft, primaryTextColor: ink, primaryBorderColor: accent,
      secondaryColor: side, secondaryTextColor: ink, secondaryBorderColor: line,
      tertiaryColor: side, tertiaryTextColor: ink, tertiaryBorderColor: line,
      lineColor: dark ? "#a3a6ae" : "#646874", textColor: ink, titleColor: ink, edgeLabelBackground: surface,
      noteBkgColor: dark ? "#3a3426" : "#fff6dc", noteTextColor: ink, noteBorderColor: dark ? "#6b5c33" : "#d9bf73",
      taskBkgColor: soft, taskBorderColor: accent, taskTextColor: ink, taskTextOutsideColor: ink, taskTextLightColor: ink, taskTextDarkColor: ink,
      activeTaskBkgColor: tint(series[0], 0.4), activeTaskBorderColor: accent, doneTaskBkgColor: side, doneTaskBorderColor: line,
      critBkgColor: tint(series[7], 0.3), critBorderColor: series[7], todayLineColor: series[7],
      sectionBkgColor: side, sectionBkgColor2: side, altSectionBkgColor: surface, gridColor: line,
      pieTitleTextSize: "16px", pieSectionTextSize: `${DRAWN_AT}px`, pieLegendTextSize: `${DRAWN_AT}px`, pieSectionTextColor: ink, pieOpacity: "1", pieStrokeColor: surface, pieOuterStrokeColor: surface,
      ...numbered("pie", 13, (i) => series[(i + 7) % 8]),
      ...numbered("git", 8, (i) => series[i]),
      ...numbered("cScale", 12, (i) => tint(series[i % 8], dark ? 0.4 : 0.25)),
      ...numbered("cScaleLabel", 12, () => ink),
      ...numbered("fillType", 8, (i) => tint(series[i], dark ? 0.4 : 0.25)),
      xyChart: { plotColorPalette: series.join(",") },
    },
    // What a diagram's own %%{init}%% or front matter may not change.
    secure: ["secure", "securityLevel", "startOnLoad", "maxTextSize", "maxEdges", "suppressErrorRendering", "htmlLabels", "layout", "look", "theme",
      "themeVariables", "themeCSS", "darkMode", "fontFamily", "altFontFamily", "fontSize", "dompurifyConfig"],
  };
}

const keyOf = (code: string, dark: boolean) => `${dark ? "dark" : "light"} ${code}`;

class Diagrams {
  /** From the least to the most recently shown. */
  private readonly kept = new Map<string, Drawing>();
  private readonly wanted = new Map<string, { code: string; dark: boolean; listeners: Set<() => void> }>();
  private working = false;
  private count = 0;

  drawn(code: string, dark: boolean): Drawing | undefined {
    const key = keyOf(code, dark);
    const drawing = this.kept.get(key);
    if (drawing) {
      this.kept.delete(key);
      this.kept.set(key, drawing);
    }
    return drawing;
  }

  /** Draws [code] unless the caller stops waiting before its turn comes, and calls [listener] once [drawn] has it. */
  want(code: string, dark: boolean, listener: () => void): () => void {
    const key = keyOf(code, dark);
    let entry = this.wanted.get(key);
    if (!entry) this.wanted.set(key, (entry = { code, dark, listeners: new Set() }));
    entry.listeners.add(listener);
    const { listeners } = entry;
    void this.work();
    return () => {
      listeners.delete(listener);
      if (listeners.size === 0 && this.wanted.get(key)?.listeners === listeners) this.wanted.delete(key);
    };
  }

  private async work() {
    if (this.working) return;
    this.working = true;
    try {
      while (this.wanted.size > 0) {
        // A frame between two drawings, so the page keeps scrolling; whoever left meanwhile is no longer waited for.
        await new Promise((done) => setTimeout(done));
        const next = [...this.wanted].at(-1);
        if (!next) break;
        const [key, { code, dark, listeners }] = next;
        const drawing = await this.draw(code, dark);
        this.wanted.delete(key);
        this.kept.set(key, drawing);
        if (this.kept.size > KEPT) this.kept.delete(this.kept.keys().next().value!);
        listeners.forEach((listener) => listener());
      }
    } finally {
      this.working = false;
    }
  }

  private async draw(code: string, dark: boolean): Promise<Drawing> {
    const library = mermaid();
    library.initialize(configOf(dark));
    // In the document itself: Mermaid looks its elements up there, not in a shadow tree.
    const stage = document.body.appendChild(document.createElement("div"));
    stage.className = "diagram-stage";
    const id = `diagram-${++this.count}`;
    try {
      const { svg, diagramType } = await library.render(id, code, stage);
      const drawing = safeSvg(svg, id);
      stage.replaceChildren();
      stage.attachShadow({ mode: "open" }).append(drawing.svg);
      makeReadable(drawing.svg, rgbOf(SURFACE[dark ? "dark" : "light"]));
      return { ...drawing, type: diagramType };
    } catch (error) {
      return { error: briefly(error, code) };
    } finally {
      stage.remove();
    }
  }
}

export const diagrams = new Diagrams();

/** A Mermaid error without the grammar's token lists. */
export function briefly(error: unknown, code: string): string {
  const message = error instanceof Error ? error.message : String(error);
  if (/^No diagram type detected|^Diagram .* not found/i.test(message)) return `Mermaid knows no diagram type "${code.trim().split(/\s/, 1)[0].slice(0, 40)}"`;
  // The grammar's message is: Parse error on line N:, the text before the place, a caret under it, the tokens it expected.
  const [first, near, caret] = message.split("\n");
  const brief = near && /^-*\^$/.test(caret ?? "") ? `${first.replace(/[:.]\s*$/, "")}, near "${near.slice(0, caret.length).trim()}"` : first.split(/\.\s/, 1)[0];
  return brief.length > 200 ? `${brief.slice(0, 199)}…` : brief;
}
