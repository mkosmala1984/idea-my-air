import { useEffect, useLayoutEffect, useRef, useState } from "react";
import { useActions } from "../actions";
import { watchSelection } from "./copySelection";

const SHOWN_MS = 1200;
const COPIED = "Copied";
const HOLE = "Not copied: some of the selected turns are not loaded. Select fewer.";

/** Copies what is selected, while [on], and says so for a moment in the page's corner. */
export function SelectionCopy({ on }: { on: boolean }) {
  const { post, announce } = useActions();
  const [said, setSaid] = useState<{ text: string } | null>(null);
  const sign = useRef<HTMLDivElement>(null);
  const wanted = useRef(on);
  wanted.current = on;

  useEffect(() => {
    const say = (text: string) => {
      announce(text);
      setSaid({ text });
    };
    return watchSelection({
      on: () => wanted.current,
      copy: (text) => {
        post({ type: "copy", text });
        say(COPIED);
      },
      refuse: () => say(HOLE),
    });
  }, [post, announce]);

  useLayoutEffect(() => {
    if (!said) return;
    // A popover, to stand above an enlarged diagram too.
    sign.current!.showPopover();
    const timer = setTimeout(() => setSaid(null), said.text === COPIED ? SHOWN_MS : 4 * SHOWN_MS);
    return () => clearTimeout(timer);
  }, [said]);

  return said && <div ref={sign} className="sign" popover="manual" aria-hidden="true">{said.text}</div>;
}
