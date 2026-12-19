// SequenceDiagram: interactive SVG lifelines and arrows linked to repository code via GuidedTourPanel.
import { useState } from "react";
import { useTriggerAction } from "@openuidev/react-lang";
import { openFileParams, type SourceRef } from "../code/anchor";
import { GuidedTourPanel } from "./GuidedCodePanel";

export interface SequenceActor {
  id: string;
  label: string;
  kind?: "person" | "service" | "database" | "queue" | "external";
}

export interface SequenceStep {
  from: string;
  to: string;
  label: string;
  kind?: "call" | "return" | "async";
  note?: string;
  ref?: SourceRef;
}

export interface SequenceDiagramProps {
  actors: SequenceActor[];
  steps: SequenceStep[];
  title?: string;
}

const LANE_W = 164;
const PAD_X = 24;
const HEAD_H = 44;
const ROW_H = 44;
const PAD_B = 20;

export function SequenceDiagramView({ props }: { props: SequenceDiagramProps }) {
  const trigger = useTriggerAction();
  const actors = props.actors ?? [];
  const steps = props.steps ?? [];
  const [selected, setSelected] = useState<number | null>(() => {
    const firstWithRef = steps.findIndex((s) => s.ref != null || s.note != null);
    return firstWithRef >= 0 ? firstWithRef : null;
  });

  if (actors.length === 0) {
    return <div className="myair-diag-empty">SequenceDiagram: add at least one actor.</div>;
  }

  const laneX = new Map<string, number>();
  actors.forEach((a, i) => laneX.set(a.id, PAD_X + i * LANE_W + LANE_W / 2));
  const svgW = Math.max(320, PAD_X * 2 + actors.length * LANE_W);
  const svgH = HEAD_H + Math.max(1, steps.length) * ROW_H + PAD_B;

  const activeStep = selected != null ? steps[selected] : undefined;

  return (
    <div className="myair-diag myair-seq" data-canvas-section={props.title ? `Sequence: ${props.title}` : "Sequence Diagram"}>
      <div className="myair-diag-bar">
        <strong>{props.title ?? "Sequence Diagram"}</strong>
        <span className="myair-diag-meta">{actors.length} actors · {steps.length} steps</span>
      </div>
      <div className="myair-seq-scroll">
        <svg className="myair-seq-svg" width={svgW} height={svgH} role="img" aria-label={props.title ?? "Sequence Diagram"}>
          <defs>
            <marker id="myair-seq-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
              <path d="M 0 1 L 10 5 L 0 9 z" fill="currentColor" />
            </marker>
            <marker id="myair-seq-open" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
              <path d="M 1 1 L 9 5 L 1 9" fill="none" stroke="currentColor" strokeWidth="1.5" />
            </marker>
          </defs>

          {/* Actor headers and vertical lifelines */}
          {actors.map((actor) => {
            const x = laneX.get(actor.id)!;
            return (
              <g key={actor.id} className={`myair-seq-actor myair-seq-actor-${actor.kind ?? "service"}`}>
                <line x1={x} y1={HEAD_H} x2={x} y2={svgH - 8} className="myair-seq-lifeline" />
                <rect x={x - 68} y={6} width={136} height={32} rx={6} className="myair-seq-box" />
                <text x={x} y={26} textAnchor="middle" className="myair-seq-actor-label">{truncate(actor.label, 18)}</text>
              </g>
            );
          })}

          {/* Message arrows */}
          {steps.map((step, i) => {
            const x1 = laneX.get(step.from);
            const x2 = laneX.get(step.to);
            if (x1 == null || x2 == null) return null;
            const y = HEAD_H + i * ROW_H + 26;
            const isSelected = selected === i;
            const isSelf = step.from === step.to;
            const isReturn = step.kind === "return";
            const isAsync = step.kind === "async";
            const marker = isAsync ? "url(#myair-seq-open)" : "url(#myair-seq-arrow)";
            const dir = x2 >= x1 ? 1 : -1;
            const labelX = isSelf ? x1 + 44 : (x1 + x2) / 2;

            return (
              <g
                key={i}
                className={`myair-seq-step${isSelected ? " myair-seq-step-active" : ""}${isReturn ? " myair-seq-step-return" : ""}`}
                onClick={() => setSelected(i)}
                onDoubleClick={() => {
                  if (step.ref) trigger("", undefined, { steps: [{ type: "custom_action", name: "OpenFile", params: openFileParams(step.ref) }] });
                }}
                style={{ cursor: "pointer" }}
              >
                <rect x={8} y={y - 20} width={svgW - 16} height={ROW_H - 4} rx={4} className="myair-seq-row-hit" />
                {isSelf ? (
                  <path
                    d={`M ${x1} ${y - 6} H ${x1 + 36} V ${y + 10} H ${x1 + 4}`}
                    fill="none"
                    className="myair-seq-line"
                    strokeDasharray={isReturn ? "5 3" : undefined}
                    markerEnd={marker}
                  />
                ) : (
                  <line
                    x1={x1}
                    y1={y}
                    x2={x2 - dir * 4}
                    y2={y}
                    className="myair-seq-line"
                    strokeDasharray={isReturn ? "5 3" : undefined}
                    markerEnd={marker}
                  />
                )}
                <text x={labelX} y={y - 6} textAnchor={isSelf ? "start" : "middle"} className="myair-seq-msg">
                  {i + 1}. {step.label}{step.ref ? " ↗" : ""}
                </text>
              </g>
            );
          })}
        </svg>
      </div>

      {activeStep && selected != null ? (
        <GuidedTourPanel
          index={selected}
          total={steps.length}
          heading={`${activeStep.from} → ${activeStep.to}: ${activeStep.label}`}
          note={activeStep.note}
          source={activeStep.ref}
          onStep={(next) => setSelected(next)}
          onClose={() => setSelected(null)}
        />
      ) : null}
    </div>
  );
}

const truncate = (s: string, max: number) => (s.length > max ? `${s.slice(0, max - 1)}…` : s);
