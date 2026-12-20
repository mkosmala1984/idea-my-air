// Canvas typography controls: independent font sizes for messages/prose and code, persisted in localStorage.
import { useEffect, useRef, useState, type CSSProperties } from "react";

export interface CanvasFontSizes {
  /** Base prose/message font size in px (maps to OpenUI body-default; default 16). */
  text: number;
  /** Monospace code font size in px (CodePeek, Diff, CallStackDiff, inline/block code; default 12). */
  code: number;
}

export const DEFAULT_FONT_SIZES: CanvasFontSizes = { text: 16, code: 12 };
export const TEXT_SIZE_RANGE = { min: 11, max: 24 } as const;
export const CODE_SIZE_RANGE = { min: 9, max: 22 } as const;
export const FONT_SIZES_STORAGE_KEY = "myair-canvas-font-sizes";

function clamp(n: number, min: number, max: number): number {
  return Math.max(min, Math.min(max, Math.round(n)));
}

export function loadFontSizes(): CanvasFontSizes {
  try {
    const raw = localStorage.getItem(FONT_SIZES_STORAGE_KEY);
    if (!raw) return DEFAULT_FONT_SIZES;
    const parsed = JSON.parse(raw) as Partial<CanvasFontSizes>;
    return {
      text: typeof parsed.text === "number" && Number.isFinite(parsed.text)
        ? clamp(parsed.text, TEXT_SIZE_RANGE.min, TEXT_SIZE_RANGE.max)
        : DEFAULT_FONT_SIZES.text,
      code: typeof parsed.code === "number" && Number.isFinite(parsed.code)
        ? clamp(parsed.code, CODE_SIZE_RANGE.min, CODE_SIZE_RANGE.max)
        : DEFAULT_FONT_SIZES.code,
    };
  } catch {
    return DEFAULT_FONT_SIZES;
  }
}

export function saveFontSizes(sizes: CanvasFontSizes): void {
  try {
    if (sizes.text === DEFAULT_FONT_SIZES.text && sizes.code === DEFAULT_FONT_SIZES.code) {
      localStorage.removeItem(FONT_SIZES_STORAGE_KEY);
    } else {
      localStorage.setItem(FONT_SIZES_STORAGE_KEY, JSON.stringify(sizes));
    }
  } catch {
    // Ignore storage quota or sandbox restrictions.
  }
}

const BODY_FONT = '"Inter", system-ui, sans-serif';
const CODE_FONT = '"SFMono-Regular", Menlo, ui-monospace, monospace';

function px(base: number, scale: number): string {
  return `${Math.round(base * scale * 10) / 10}px`;
}

/**
 * Produces CSS custom properties for `.canvas` (inside ThemeProvider) so both OpenUI components
 * (messages, headings, tables, labels) and My Air custom views (CodePeek, Diff, Tour notes) scale cleanly.
 */
export function fontSizeStyle(sizes: CanvasFontSizes): CSSProperties {
  const s = sizes.text / DEFAULT_FONT_SIZES.text;
  const c = sizes.code;
  const vars: Record<string, string> = {
    "--myair-text-scale": String(Math.round(s * 1000) / 1000),
    "--myair-code-font-size": `${c}px`,
    "--openui-font-size-2xs": px(10, s),
    "--openui-font-size-xs": px(12, s),
    "--openui-font-size-sm": px(14, s),
    "--openui-font-size-md": px(16, s),
    "--openui-font-size-lg": px(18, s),
    "--openui-font-size-xl": px(20, s),
    "--openui-font-size-2xl": px(24, s),
    "--openui-font-size-3xl": px(28, s),
    "--openui-font-size-4xl": px(32, s),
    "--openui-font-size-5xl": px(36, s),
    "--openui-text-body-xs": `400 ${px(12, s)}/1.5 ${BODY_FONT}`,
    "--openui-text-body-xs-heavy": `560 ${px(12, s)}/1.5 ${BODY_FONT}`,
    "--openui-text-body-sm": `400 ${px(14, s)}/1.5 ${BODY_FONT}`,
    "--openui-text-body-sm-heavy": `560 ${px(14, s)}/1.5 ${BODY_FONT}`,
    "--openui-text-body-default": `400 ${px(16, s)}/1.5 ${BODY_FONT}`,
    "--openui-text-body-default-heavy": `560 ${px(16, s)}/1.5 ${BODY_FONT}`,
    "--openui-text-body-lg": `400 ${px(18, s)}/1.5 ${BODY_FONT}`,
    "--openui-text-body-lg-heavy": `560 ${px(18, s)}/1.5 ${BODY_FONT}`,
    "--openui-text-heading-xs": `600 ${px(16, s)}/1.25 ${BODY_FONT}`,
    "--openui-text-heading-sm": `600 ${px(18, s)}/1.25 ${BODY_FONT}`,
    "--openui-text-heading-md": `600 ${px(24, s)}/1.15 ${BODY_FONT}`,
    "--openui-text-heading-lg": `600 ${px(28, s)}/1.15 ${BODY_FONT}`,
    "--openui-text-heading-xl": `700 ${px(32, s)}/1.15 ${BODY_FONT}`,
    "--openui-text-label-xs": `400 ${px(12, s)}/1.25 ${BODY_FONT}`,
    "--openui-text-label-xs-heavy": `560 ${px(12, s)}/1.25 ${BODY_FONT}`,
    "--openui-text-label-sm": `400 ${px(14, s)}/1.25 ${BODY_FONT}`,
    "--openui-text-label-sm-heavy": `560 ${px(14, s)}/1.25 ${BODY_FONT}`,
    "--openui-text-label-default": `400 ${px(16, s)}/1.25 ${BODY_FONT}`,
    "--openui-text-label-default-heavy": `560 ${px(16, s)}/1.25 ${BODY_FONT}`,
    "--openui-text-label-lg": `400 ${px(18, s)}/1.25 ${BODY_FONT}`,
    "--openui-text-label-lg-heavy": `560 ${px(18, s)}/1.25 ${BODY_FONT}`,
    "--openui-text-numbers-xs": `400 ${px(12, s)}/1.5 ${BODY_FONT}`,
    "--openui-text-numbers-xs-heavy": `560 ${px(12, s)}/1.5 ${BODY_FONT}`,
    "--openui-text-numbers-sm": `400 ${px(14, s)}/1.5 ${BODY_FONT}`,
    "--openui-text-numbers-sm-heavy": `560 ${px(14, s)}/1.5 ${BODY_FONT}`,
    "--openui-text-numbers-default": `400 ${px(16, s)}/1.5 ${BODY_FONT}`,
    "--openui-text-numbers-default-heavy": `560 ${px(16, s)}/1.5 ${BODY_FONT}`,
    "--openui-text-numbers-lg": `400 ${px(18, s)}/1.5 ${BODY_FONT}`,
    "--openui-text-numbers-lg-heavy": `560 ${px(18, s)}/1.5 ${BODY_FONT}`,
    "--openui-text-code-sm": `400 ${c}px/1.5 ${CODE_FONT}`,
    "--openui-text-code-sm-heavy": `700 ${c}px/1.5 ${CODE_FONT}`,
    "--openui-text-code-default": `400 ${c + 1}px/1.5 ${CODE_FONT}`,
    "--openui-text-code-default-heavy": `700 ${c + 1}px/1.5 ${CODE_FONT}`,
  };
  return vars as CSSProperties;
}

export function FontSizeControl({
  value,
  onChange,
}: {
  value: CanvasFontSizes;
  onChange: (next: CanvasFontSizes) => void;
}) {
  const [open, setOpen] = useState(false);
  const rootRef = useRef<HTMLDivElement>(null);
  const isCustom = value.text !== DEFAULT_FONT_SIZES.text || value.code !== DEFAULT_FONT_SIZES.code;

  useEffect(() => {
    if (!open) return;
    const onPointerDown = (e: PointerEvent) => {
      if (rootRef.current && e.target instanceof Node && !rootRef.current.contains(e.target)) {
        setOpen(false);
      }
    };
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === "Escape") setOpen(false);
    };
    document.addEventListener("pointerdown", onPointerDown, true);
    document.addEventListener("keydown", onKeyDown);
    return () => {
      document.removeEventListener("pointerdown", onPointerDown, true);
      document.removeEventListener("keydown", onKeyDown);
    };
  }, [open]);

  const stepText = (delta: number) =>
    onChange({ ...value, text: clamp(value.text + delta, TEXT_SIZE_RANGE.min, TEXT_SIZE_RANGE.max) });
  const stepCode = (delta: number) =>
    onChange({ ...value, code: clamp(value.code + delta, CODE_SIZE_RANGE.min, CODE_SIZE_RANGE.max) });

  return (
    <div ref={rootRef} className="myair-fontctl">
      {open ? (
        <div className="myair-fontctl-popover" role="dialog" aria-label="Font sizes">
          <div className="myair-fontctl-head">
            <span>Font size</span>
            <button
              type="button"
              className="myair-fontctl-reset"
              disabled={!isCustom}
              onClick={() => onChange(DEFAULT_FONT_SIZES)}
              title="Reset font sizes to defaults"
            >
              Reset
            </button>
          </div>
          <div className="myair-fontctl-row">
            <span className="myair-fontctl-label">Messages</span>
            <div className="myair-fontctl-stepper">
              <button
                type="button"
                className="myair-fontctl-step"
                disabled={value.text <= TEXT_SIZE_RANGE.min}
                onClick={() => stepText(-1)}
                aria-label="Decrease message font size"
                title="Decrease message font size"
              >
                −
              </button>
              <span className="myair-fontctl-val" data-testid="text-font-size">{value.text}px</span>
              <button
                type="button"
                className="myair-fontctl-step"
                disabled={value.text >= TEXT_SIZE_RANGE.max}
                onClick={() => stepText(1)}
                aria-label="Increase message font size"
                title="Increase message font size"
              >
                +
              </button>
            </div>
          </div>
          <div className="myair-fontctl-row">
            <span className="myair-fontctl-label">Code</span>
            <div className="myair-fontctl-stepper">
              <button
                type="button"
                className="myair-fontctl-step"
                disabled={value.code <= CODE_SIZE_RANGE.min}
                onClick={() => stepCode(-1)}
                aria-label="Decrease code font size"
                title="Decrease code font size"
              >
                −
              </button>
              <span className="myair-fontctl-val" data-testid="code-font-size">{value.code}px</span>
              <button
                type="button"
                className="myair-fontctl-step"
                disabled={value.code >= CODE_SIZE_RANGE.max}
                onClick={() => stepCode(1)}
                aria-label="Increase code font size"
                title="Increase code font size"
              >
                +
              </button>
            </div>
          </div>
        </div>
      ) : null}
      <button
        type="button"
        className={`myair-fontctl-trigger${open ? " myair-fontctl-trigger-open" : ""}${isCustom ? " myair-fontctl-trigger-custom" : ""}`}
        aria-expanded={open}
        aria-label="Font size settings"
        title={`Font size (Messages ${value.text}px · Code ${value.code}px)`}
        onClick={() => setOpen((o) => !o)}
      >
        Aa
      </button>
    </div>
  );
}
