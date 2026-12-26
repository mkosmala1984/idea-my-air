// Going back to a message of the user's, and beginning a session from it.
import { useContext, type MouseEvent } from "react";
import { useActions, type Actions } from "../actions";
import { PointsContext } from "./points";

const REWIND = "Rewind to here";
const NEW_SESSION = "New session from here";

/** Beside the message's time; in sight while the message is pointed at or one of them has the focus. */
export function PromptActions({ turn }: { turn: string }) {
  const { post } = useActions();
  const reasons = useContext(PointsContext);
  return (
    <div className="prompt-actions">
      <Action name={REWIND} off={reasons.rewind(turn)} run={() => post({ type: "rewind", turn })}>
        <path d="M6.5 3 3 6.5 6.5 10M3.5 6.5H10a3 3 0 0 1 0 6H6" />
      </Action>
      <Action name={NEW_SESSION} off={reasons.newSession(turn)} run={(at) => post({ type: "newSession", turn, ...at })}>
        <path d="M4.5 13.5v-7M4.5 9.5h4a3 3 0 0 0 3-3v0" /><circle cx="4.5" cy="4" r="1.75" /><circle cx="11.5" cy="4" r="1.75" />
      </Action>
    </div>
  );
}

type Place = { x: number; y: number };

/** One that is [off] stays where the keyboard and a screen reader find it, with the reason. */
function Action({ name, off, run, children }: { name: string; off: string | null; run: (at: Place) => void; children: React.ReactNode }) {
  const click = (event: MouseEvent<HTMLButtonElement>) => {
    if (off !== null) return;
    const box = event.currentTarget.getBoundingClientRect();
    run({ x: Math.round(box.left), y: Math.round(box.bottom) });
  };
  return (
    <button type="button" className="prompt-action" aria-disabled={off !== null} aria-label={off === null ? name : `${name}, not possible: ${off}`} data-tip={off === null ? name : off} onClick={click}>
      <svg viewBox="0 0 16 16" aria-hidden="true">{children}</svg>
    </button>
  );
}

/** Asks for the menu with both. A key brings it at the element with the focus. */
export function promptMenu(turn: string, { post }: Actions) {
  return (event: MouseEvent<HTMLElement>) => {
    event.preventDefault();
    let { clientX: x, clientY: y } = event;
    if (x === 0 && y === 0) ({ left: x, bottom: y } = (event.target as Element).getBoundingClientRect());
    post({ type: "promptMenu", turn, x: Math.round(x), y: Math.round(y) });
  };
}
