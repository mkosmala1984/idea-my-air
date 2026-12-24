// A model likes to paint its boxes pale (style A fill:#e1f5fe), and the text on them has the theme's colour: light on
// pale in a dark IDE. Text that cannot be read on what it stands on is made dark or light, whichever reads better.

type Rgb = [number, number, number];

/** Below this the text counts as unreadable (WCAG asks 3:1 of large text). */
const ENOUGH = 3;
const DARK: Rgb = [31, 32, 36];
const LIGHT: Rgb = [255, 255, 255];

/** Recolours the unreadable text of [svg], which must be laid out in the page. */
export function makeReadable(svg: SVGSVGElement, surface: Rgb) {
  const shapes = [...svg.querySelectorAll<SVGElement>("rect, circle, ellipse, polygon, path")]
    .filter((shape) => !shape.closest("defs, marker"))
    .map((element) => ({ element, fill: fillOf(element, surface) }))
    .filter((shape) => shape.fill !== null)
    .map((shape) => ({ ...shape, box: shape.element.getBoundingClientRect() }));
  // All is read before anything is written, so the page is laid out once.
  const repainted = [...svg.querySelectorAll<SVGElement>("text")].flatMap((text) => {
    const ink = fillOf(text.querySelector("tspan") ?? text, surface);
    if (!ink) return [];
    const { left, top, width, height } = text.getBoundingClientRect();
    const [x, y] = [left + width / 2, top + height / 2];
    const under = shapes.findLast(({ element, box }) => x > box.left && x < box.right && y > box.top && y < box.bottom &&
      element.compareDocumentPosition(text) & Node.DOCUMENT_POSITION_FOLLOWING);
    const ground = under?.fill ?? surface;
    if (contrast(ink, ground) >= ENOUGH) return [];
    return [{ text, color: contrast(DARK, ground) > contrast(LIGHT, ground) ? DARK : LIGHT }];
  });
  for (const { text, color } of repainted) {
    for (const element of [text, ...text.querySelectorAll<SVGElement>("tspan")]) element.style.setProperty("fill", `rgb(${color.join(" ")})`, "important");
  }
}

/** The colour an element is filled with, over [surface]; null for none. */
function fillOf(element: Element, surface: Rgb): Rgb | null {
  const style = getComputedStyle(element);
  const parts = /^rgba?\(([^)]+)\)$/.exec(style.fill)?.[1].split(/[\s,/]+/).map(Number);
  if (!parts) return null;
  const alpha = (parts[3] ?? 1) * Number(style.fillOpacity);
  return alpha < 0.1 ? null : mix([parts[0], parts[1], parts[2]], surface, alpha);
}

export const mix = (color: Rgb, ground: Rgb, share: number) => color.map((c, i) => Math.round(c * share + ground[i] * (1 - share))) as Rgb;

export function contrast(a: Rgb, b: Rgb): number {
  const [low, high] = [luminance(a), luminance(b)].sort((x, y) => x - y);
  return (high + 0.05) / (low + 0.05);
}

function luminance(color: Rgb): number {
  const [r, g, b] = color.map((c) => (c / 255 <= 0.04045 ? c / 255 / 12.92 : ((c / 255 + 0.055) / 1.055) ** 2.4));
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

export const rgbOf = (hex: string) => [1, 3, 5].map((i) => parseInt(hex.slice(i, i + 2), 16)) as Rgb;
