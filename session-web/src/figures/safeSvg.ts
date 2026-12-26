// What of a drawn diagram gets into the page. Mermaid's strict level already keeps markup out of labels; this holds even
// when it slips, because the text it draws is a model's.

const ELEMENTS = new Set(("svg g path rect circle ellipse line polygon polyline text tspan textpath defs marker style title desc symbol use " +
  "lineargradient radialgradient stop clippath mask pattern filter fedropshadow fegaussianblur feoffset feflood fecomposite femerge femergenode feblend fecolormatrix").split(" "));

/** The drawing [markup] with nothing in it that runs, loads or styles anything else on the page; throws on an element no diagram needs. */
export function safeSvg(markup: string, id: string): { svg: SVGSVGElement; width: number } {
  const template = document.createElement("template");
  template.innerHTML = markup;
  const svg = template.content.querySelector("svg");
  if (!svg) throw new Error("Mermaid drew nothing");
  // A link keeps its text only: nothing in a diagram can be clicked.
  for (const link of svg.querySelectorAll("a")) {
    const group = document.createElementNS("http://www.w3.org/2000/svg", "g");
    // Mermaid places a linked node by the link's own transform.
    for (const { name, value } of link.attributes) if (/^(id|class|transform|style)$/.test(name)) group.setAttribute(name, value);
    group.append(...link.childNodes);
    link.replaceWith(group);
  }
  for (const element of [svg, ...svg.querySelectorAll("*")]) {
    const name = element.localName.toLowerCase();
    if (!ELEMENTS.has(name)) throw new Error(`this diagram needs <${name}>, which is not drawn here`);
    for (const { name: attribute, value } of [...element.attributes]) {
      const local = attribute.toLowerCase().replace(/^.*:/, "");
      if (local.startsWith("on") || (local === "href" && !value.startsWith("#")) || loads(value)) element.removeAttribute(attribute);
    }
    if (name === "style") element.textContent = ownRules(element.textContent!, id);
  }
  const box = svg.getAttribute("viewBox")?.trim().split(/[\s,]+/).map(Number);
  if (box?.length !== 4 || !box.every(Number.isFinite) || box[2] <= 0 || box[3] <= 0) throw new Error("Mermaid drew nothing");
  ["width", "height", "style"].forEach((attribute) => svg.removeAttribute(attribute));
  return { svg: document.importNode(svg, true), width: box[2] };
}

/** Whether a style or attribute names anything but a part of the drawing itself. */
const loads = (value: string) => /url\(\s*(?!["']?#)|image-set|@import/i.test(value.replaceAll("\\", ""));

/** The rules of [css] that reach only into the drawing. */
function ownRules(css: string, id: string): string {
  const sheet = new CSSStyleSheet();
  sheet.replaceSync(css);
  return [...sheet.cssRules].filter((rule) => {
    if (rule instanceof CSSKeyframesRule) return true;
    return rule instanceof CSSStyleRule && rule.selectorText.split(",").every((s) => s.trim().startsWith(`#${id}`)) && !loads(rule.cssText);
  }).map((rule) => rule.cssText).join("\n");
}
