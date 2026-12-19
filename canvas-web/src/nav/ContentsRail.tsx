// Minimalist right-edge Contents Rail for navigating long canvas frames (headings, CodePeeks, Diffs and Boards).
import { useEffect, useState, type RefObject } from "react";

export interface RailSection {
  id: string;
  label: string;
  level: 1 | 2;
  element: HTMLElement;
}

const SECTION_SELECTOR = "h1, h2, h3, [data-canvas-section]";

/** Collects visible navigable sections inside [root], ignoring elements nested inside boards or the rail itself. */
export function collectSections(root: HTMLElement | null): RailSection[] {
  if (!root) return [];
  const seen = new Set<HTMLElement>();
  const out: RailSection[] = [];
  for (const el of root.querySelectorAll<HTMLElement>(SECTION_SELECTOR)) {
    if (seen.has(el)) continue;
    if (el.closest(".myair-board-frame-body, .myair-rail, .myair-selection-bar")) continue;
    const label = (el.dataset.canvasSection ?? el.textContent ?? "").replace(/\s+/g, " ").trim();
    if (!label) continue;
    seen.add(el);
    const level: 1 | 2 = el.tagName === "H1" || el.tagName === "H2" ? 1 : 2;
    out.push({ id: `sec-${out.length}`, label: label.length > 48 ? `${label.slice(0, 47)}…` : label, level, element: el });
  }
  return out;
}

export function ContentsRail({ rootRef, contentKey }: { rootRef: RefObject<HTMLElement | null>; contentKey: string }) {
  const [sections, setSections] = useState<RailSection[]>([]);
  const [active, setActive] = useState(0);
  const [open, setOpen] = useState(false);

  useEffect(() => {
    const root = rootRef.current;
    if (!root) return;
    const refresh = () => setSections(collectSections(root));
    const timer = setTimeout(refresh, 50);
    const observer = new MutationObserver(refresh);
    observer.observe(root, { childList: true, subtree: true });
    return () => {
      clearTimeout(timer);
      observer.disconnect();
    };
  }, [rootRef, contentKey]);

  useEffect(() => {
    if (sections.length < 2) return;
    const onScroll = () => {
      let best = 0;
      for (let i = 0; i < sections.length; i++) {
        const top = sections[i].element.getBoundingClientRect().top;
        if (top <= 120) best = i;
        else break;
      }
      setActive(best);
    };
    onScroll();
    window.addEventListener("scroll", onScroll, { passive: true });
    return () => window.removeEventListener("scroll", onScroll);
  }, [sections]);

  if (sections.length < 2) return null;

  const jump = (s: RailSection, index: number) => {
    setActive(index);
    s.element.scrollIntoView({ behavior: "smooth", block: "start" });
  };

  return (
    <nav
      className={`myair-rail${open ? " myair-rail-open" : ""}`}
      aria-label="Frame contents"
      onMouseEnter={() => setOpen(true)}
      onMouseLeave={() => setOpen(false)}
      onFocus={() => setOpen(true)}
      onBlur={(e) => { if (!e.currentTarget.contains(e.relatedTarget as Node | null)) setOpen(false); }}
    >
      <div className="myair-rail-ticks" aria-hidden={open}>
        {sections.map((s, i) => (
          <button
            key={s.id}
            type="button"
            className={`myair-rail-tick myair-rail-tick-l${s.level}${i === active ? " myair-rail-tick-active" : ""}`}
            title={s.label}
            aria-label={s.label}
            onClick={() => jump(s, i)}
          />
        ))}
      </div>
      {open ? (
        <div className="myair-rail-popover">
          <div className="myair-rail-heading">Contents</div>
          {sections.map((s, i) => (
            <button
              key={s.id}
              type="button"
              className={`myair-rail-item myair-rail-item-l${s.level}${i === active ? " myair-rail-item-active" : ""}`}
              onClick={() => jump(s, i)}
            >
              {s.label}
            </button>
          ))}
        </div>
      ) : null}
    </nav>
  );
}
