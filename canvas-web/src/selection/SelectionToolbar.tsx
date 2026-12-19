// Floating selection toolbar over prose, tables, CodePeek and Diff: lets the user send the selection to the manager or copy an agent-ready reference.
import { useEffect, useState, type RefObject } from "react";
import { extractTextSelection, formatSelectionMarkdown, selectionAskPayload, type CanvasTextSelection } from "./selection";

export interface SelectionToolbarProps {
  rootRef: RefObject<HTMLElement | null>;
  onAsk: (message: string, context: Record<string, unknown>) => void;
  onCopy: (text: string) => void;
}

export function SelectionToolbar({ rootRef, onAsk, onCopy }: SelectionToolbarProps) {
  const [sel, setSel] = useState<CanvasTextSelection | null>(null);
  const [asking, setAsking] = useState(false);
  const [question, setQuestion] = useState("");
  const [copied, setCopied] = useState(false);

  useEffect(() => {
    const update = () => {
      // While the user is typing in the Ask box, keep the captured selection alive.
      if (asking) return;
      const next = extractTextSelection(window.getSelection(), rootRef.current);
      setSel(next);
      setCopied(false);
    };
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        setAsking(false);
        setQuestion("");
        setSel(null);
      }
    };
    document.addEventListener("selectionchange", update);
    document.addEventListener("mouseup", update);
    document.addEventListener("keyup", update);
    window.addEventListener("scroll", update, true);
    document.addEventListener("keydown", onKeyDown);
    return () => {
      document.removeEventListener("selectionchange", update);
      document.removeEventListener("mouseup", update);
      document.removeEventListener("keyup", update);
      window.removeEventListener("scroll", update, true);
      document.removeEventListener("keydown", onKeyDown);
    };
  }, [rootRef, asking]);

  if (!sel) return null;

  const top = sel.rect.top > 52 ? sel.rect.top - 40 : sel.rect.top + sel.rect.height + 8;
  const left = Math.max(12, Math.min(window.innerWidth - (asking ? 360 : 220), sel.rect.left + sel.rect.width / 2 - (asking ? 170 : 100)));

  const clear = () => {
    setAsking(false);
    setQuestion("");
    setSel(null);
    window.getSelection()?.removeAllRanges();
  };

  const submitAsk = () => {
    const { message, context } = selectionAskPayload(sel, question);
    onAsk(message, context);
    clear();
  };

  const copyRef = () => {
    onCopy(formatSelectionMarkdown(sel));
    setCopied(true);
    setTimeout(() => setCopied(false), 1200);
  };

  return (
    <div
      className="myair-selection-bar"
      style={{ top, left }}
      role="toolbar"
      aria-label="Selection actions"
      onMouseDown={(e) => {
        // Keep the browser text selection intact when clicking toolbar buttons.
        if (!(e.target instanceof HTMLInputElement)) e.preventDefault();
      }}
    >
      {asking ? (
        <>
          <input
            autoFocus
            value={question}
            placeholder="Ask manager about selection (Enter sends)"
            aria-label="Question about selection"
            onChange={(e) => setQuestion(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === "Enter") submitAsk();
              if (e.key === "Escape") clear();
            }}
          />
          <button type="button" className="myair-selection-primary" onClick={submitAsk}>Send</button>
          <button type="button" onClick={clear} aria-label="Close">×</button>
        </>
      ) : (
        <>
          <button type="button" className="myair-selection-primary" onClick={() => setAsking(true)}>Ask Manager</button>
          <button type="button" onClick={copyRef}>{copied ? "Copied" : "Copy Ref"}</button>
        </>
      )}
    </div>
  );
}
