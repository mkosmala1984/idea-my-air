// Shared Guided Tour inspector panel used by SequenceDiagram and FlowTour to show step notes and live CodePeek excerpts.
import { useTriggerAction } from "@openuidev/react-lang";
import { formatSourceRef, openFileParams, type SourceRef } from "../code/anchor";
import { CodePeekView } from "../code/CodePeek";

export interface GuidedTourPanelProps {
  index: number;
  total: number;
  heading: string;
  note?: string;
  source?: SourceRef;
  onStep: (nextIndex: number) => void;
  onClose?: () => void;
}

export function GuidedTourPanel({ index, total, heading, note, source, onStep, onClose }: GuidedTourPanelProps) {
  const trigger = useTriggerAction();
  const openSource = () => {
    if (!source) return;
    trigger("", undefined, { steps: [{ type: "custom_action", name: "OpenFile", params: openFileParams(source) }] });
  };

  return (
    <div className="myair-tour-panel">
      <div className="myair-tour-head">
        <span className="myair-tour-count">Step {index + 1} / {total}</span>
        <strong className="myair-tour-heading">{heading}</strong>
        <span className="myair-tour-spacer" />
        <button type="button" className="myair-tour-btn" disabled={index <= 0} onClick={() => onStep(index - 1)} title="Previous step">←</button>
        <button type="button" className="myair-tour-btn" disabled={index >= total - 1} onClick={() => onStep(index + 1)} title="Next step">→</button>
        {onClose ? <button type="button" className="myair-tour-btn" onClick={onClose} title="Close tour panel" aria-label="Close">×</button> : null}
      </div>
      {note ? <p className="myair-tour-note">{note}</p> : null}
      {source ? (
        source.side === "diff" ? (
          <div className="myair-tour-diff-row">
            <button type="button" className="myair-fileref" onClick={openSource}>
              Open diff: {formatSourceRef(source)}
            </button>
          </div>
        ) : (
          <CodePeekView
            props={{
              path: source.path,
              startLine: source.line,
              endLine: source.endLine,
              side: source.side === "base" ? "base" : "head",
              symbol: source.symbol,
            }}
          />
        )
      ) : null}
    </div>
  );
}
