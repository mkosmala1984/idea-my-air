import { afterEach, describe, expect, it } from "vitest";
import { act, useState } from "react";
import { createRoot, type Root } from "react-dom/client";
import {
  DEFAULT_FONT_SIZES,
  FONT_SIZES_STORAGE_KEY,
  FontSizeControl,
  fontSizeStyle,
  loadFontSizes,
  saveFontSizes,
  type CanvasFontSizes,
} from "./FontSizeControl";

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

describe("FontSizeControl", () => {
  let root: Root | undefined;
  afterEach(() => {
    act(() => root?.unmount());
    localStorage.removeItem(FONT_SIZES_STORAGE_KEY);
  });

  it("loads, clamps, persists and clears default font sizes in localStorage", () => {
    expect(loadFontSizes()).toEqual(DEFAULT_FONT_SIZES);
    saveFontSizes({ text: 18, code: 14 });
    expect(loadFontSizes()).toEqual({ text: 18, code: 14 });

    localStorage.setItem(FONT_SIZES_STORAGE_KEY, JSON.stringify({ text: 99, code: 2 }));
    expect(loadFontSizes()).toEqual({ text: 24, code: 9 });

    saveFontSizes(DEFAULT_FONT_SIZES);
    expect(localStorage.getItem(FONT_SIZES_STORAGE_KEY)).toBeNull();
  });

  it("produces OpenUI and My Air CSS variables scaled independently for messages and code", () => {
    const vars = fontSizeStyle({ text: 12, code: 15 }) as Record<string, string>;
    expect(vars["--myair-text-scale"]).toBe("0.75");
    expect(vars["--myair-code-font-size"]).toBe("15px");
    expect(vars["--openui-text-body-default"]).toContain("12px/1.5");
    expect(vars["--openui-text-body-sm"]).toContain("10.5px/1.5");
    expect(vars["--openui-text-code-sm"]).toContain("15px/1.5");
    expect(vars["--openui-text-code-default"]).toContain("16px/1.5");
  });

  it("opens popover, adjusts Messages and Code sizes independently and resets", async () => {
    let latest: CanvasFontSizes = DEFAULT_FONT_SIZES;
    function Harness() {
      const [sizes, setSizes] = useState<CanvasFontSizes>(DEFAULT_FONT_SIZES);
      latest = sizes;
      return <FontSizeControl value={sizes} onChange={setSizes} />;
    }

    const host = document.createElement("div");
    document.body.appendChild(host);
    root = createRoot(host);
    await act(async () => root!.render(<Harness />));

    const trigger = host.querySelector<HTMLButtonElement>(".myair-fontctl-trigger")!;
    expect(host.querySelector(".myair-fontctl-popover")).toBeNull();
    await act(async () => trigger.click());
    expect(host.querySelector(".myair-fontctl-popover")).not.toBeNull();

    const decMsg = host.querySelector<HTMLButtonElement>('button[aria-label="Decrease message font size"]')!;
    const incCode = host.querySelector<HTMLButtonElement>('button[aria-label="Increase code font size"]')!;
    await act(async () => decMsg.click());
    await act(async () => incCode.click());
    await act(async () => incCode.click());

    expect(latest).toEqual({ text: 15, code: 14 });
    expect(host.querySelector('[data-testid="text-font-size"]')?.textContent).toBe("15px");
    expect(host.querySelector('[data-testid="code-font-size"]')?.textContent).toBe("14px");

    const reset = host.querySelector<HTMLButtonElement>(".myair-fontctl-reset")!;
    expect(reset.disabled).toBe(false);
    await act(async () => reset.click());
    expect(latest).toEqual(DEFAULT_FONT_SIZES);
  });
});
