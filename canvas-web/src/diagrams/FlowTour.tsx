// FlowTour: declarative stepped architecture/data-flow player backed by elkjs with animated token moves, scenarios and GuidedTourPanel.
import { useEffect, useMemo, useState } from "react";
import { useTriggerAction } from "@openuidev/react-lang";
import { formatSourceRef, openFileParams, type SourceRef } from "../code/anchor";
import { fallbackLayeredLayout, runElkLayout, type GraphLayoutResult, type LayoutDirection } from "./elkLayout";
import { GuidedTourPanel } from "./GuidedCodePanel";

export interface FlowTourNode {
  id: string;
  label: string;
  kind?: "person" | "system" | "container" | "component" | "database" | "queue" | "external";
  tag?: string;
  group?: string;
  ref?: SourceRef;
}

export interface FlowTourEdge {
  id?: string;
  from: string;
  to: string;
  label?: string;
  dashed?: boolean;
  ref?: SourceRef;
}

export interface FlowTourGroup {
  id: string;
  label: string;
  color?: "blue" | "green" | "amber" | "purple" | "gray";
}

export interface FlowTourMove {
  from: string;
  to: string;
  label?: string;
  reply?: boolean;
  failed?: boolean;
}

export interface FlowTourStep {
  caption: string;
  focus?: string[];
  moves?: FlowTourMove[];
  ref?: SourceRef;
  scenario?: string;
}

export interface FlowTourProps {
  nodes: FlowTourNode[];
  edges: FlowTourEdge[];
  steps: FlowTourStep[];
  groups?: FlowTourGroup[];
  scenarios?: { id: string; label: string }[];
  direction?: LayoutDirection;
  title?: string;
}

const NODE_W = 152;
const NODE_H = 54;
const STEP_MS = 2200;

export function FlowTourView({ props }: { props: FlowTourProps }) {
  const trigger = useTriggerAction();
  const nodes = props.nodes ?? [];
  const edges = props.edges ?? [];
  const groups = props.groups ?? [];
  const scenarios = props.scenarios ?? [];
  const direction: LayoutDirection = props.direction ?? "right";

  const [scenario, setScenario] = useState<string | null>(scenarios[0]?.id ?? null);
  const steps = useMemo(
    () => (scenario ? (props.steps ?? []).filter((s) => !s.scenario || s.scenario === scenario) : (props.steps ?? [])),
    [props.steps, scenario],
  );
  const [stepIdx, setStepIdx] = useState(0);
  const [playing, setPlaying] = useState(false);

  const clampedIdx = steps.length === 0 ? 0 : Math.min(stepIdx, steps.length - 1);
  const current = steps[clampedIdx];

  useEffect(() => {
    setStepIdx(0);
    setPlaying(false);
  }, [scenario]);

  useEffect(() => {
    if (!playing || steps.length <= 1) return;
    const timer = setTimeout(() => {
      if (clampedIdx >= steps.length - 1) setPlaying(false);
      else setStepIdx((i) => Math.min(steps.length - 1, i + 1));
    }, STEP_MS);
    return () => clearTimeout(timer);
  }, [playing, clampedIdx, steps.length]);

  const layoutInputs = useMemo(() => nodes.map((n) => ({ id: n.id, w: NODE_W, h: NODE_H, group: n.group })), [nodes]);
  const edgeInputs = useMemo(() => edges.map((e, i) => ({ id: e.id ?? `e-${i}`, from: e.from, to: e.to })), [edges]);
  const fallback = useMemo(() => fallbackLayeredLayout(layoutInputs, edgeInputs, direction), [layoutInputs, edgeInputs, direction]);
  const [layout, setLayout] = useState<GraphLayoutResult>(fallback);

  useEffect(() => {
    setLayout(fallback);
    let cancelled = false;
    void runElkLayout(layoutInputs, edgeInputs, direction).then((res) => {
      if (!cancelled) setLayout(res);
    });
    return () => { cancelled = true; };
  }, [fallback, layoutInputs, edgeInputs, direction]);

  const focusSet = useMemo(() => {
    const set = new Set<string>(current?.focus ?? []);
    for (const m of current?.moves ?? []) {
      set.add(m.from);
      set.add(m.to);
    }
    return set;
  }, [current]);

  const activeMoves = current?.moves ?? [];
  const openRef = (ref: SourceRef) =>
    trigger("", undefined, { steps: [{ type: "custom_action", name: "OpenFile", params: openFileParams(ref) }] });

  if (nodes.length === 0) {
    return <div className="myair-diag-empty">FlowTour: add at least one node.</div>;
  }

  return (
    <div
      className="myair-diag myair-flowtour"
      tabIndex={0}
      data-canvas-section={props.title ? `Flow Tour: ${props.title}` : "Flow Tour"}
      onKeyDown={(e) => {
        if (steps.length === 0) return;
        if (e.key === "ArrowRight") { e.preventDefault(); setPlaying(false); setStepIdx((i) => Math.min(steps.length - 1, i + 1)); }
        if (e.key === "ArrowLeft") { e.preventDefault(); setPlaying(false); setStepIdx((i) => Math.max(0, i - 1)); }
        if (e.key === " ") { e.preventDefault(); setPlaying((p) => !p); }
      }}
    >
      <div className="myair-diag-bar">
        <strong>{props.title ?? "Flow Tour"}</strong>
        {scenarios.length > 0 ? (
          <div className="myair-flowtour-scenarios" role="tablist" aria-label="Scenarios">
            {scenarios.map((sc) => (
              <button key={sc.id} type="button" role="tab" aria-selected={scenario === sc.id}
                className={`myair-tour-btn${scenario === sc.id ? " myair-tour-btn-active" : ""}`}
                onClick={() => setScenario(sc.id)}>
                {sc.label}
              </button>
            ))}
          </div>
        ) : null}
        <span className="myair-tour-spacer" />
        {steps.length > 0 ? (
          <div className="myair-flowtour-controls">
            <button type="button" className="myair-tour-btn" disabled={clampedIdx <= 0}
              onClick={() => (setPlaying(false), setStepIdx((i) => Math.max(0, i - 1)))} title="Previous step">←</button>
            <button type="button" className="myair-tour-btn myair-tour-btn-active"
              onClick={() => {
                if (!playing && clampedIdx >= steps.length - 1) setStepIdx(0);
                setPlaying((p) => !p);
              }}>
              {playing ? "Pause" : clampedIdx >= steps.length - 1 && steps.length > 1 ? "Replay" : "Play"}
            </button>
            <button type="button" className="myair-tour-btn" disabled={clampedIdx >= steps.length - 1}
              onClick={() => (setPlaying(false), setStepIdx((i) => Math.min(steps.length - 1, i + 1)))} title="Next step">→</button>
          </div>
        ) : null}
      </div>

      <div className="myair-flowtour-stage">
        <svg className="myair-flowtour-svg" width={layout.width} height={layout.height} role="img" aria-label={props.title ?? "Flow Tour"}>
          <defs>
            <marker id="myair-ft-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
              <path d="M 0 1 L 10 5 L 0 9 z" fill="currentColor" />
            </marker>
          </defs>

          {/* Groups */}
          {groups.map((g) => {
            const box = layout.groups.get(g.id);
            if (!box) return null;
            return (
              <g key={g.id} className={`myair-ft-group myair-ft-group-${g.color ?? "gray"}`}>
                <rect x={box.x} y={box.y} width={box.w} height={box.h} rx={8} />
                <text x={box.x + 10} y={box.y + 16} className="myair-ft-group-label">{g.label}</text>
              </g>
            );
          })}

          {/* Static edges */}
          {edges.map((e, i) => {
            const a = layout.nodes.get(e.from);
            const b = layout.nodes.get(e.to);
            if (!a || !b) return null;
            const { x1, y1, x2, y2 } = connectBoxes(a, b);
            const dimmed = focusSet.size > 0 && !(focusSet.has(e.from) && focusSet.has(e.to));
            return (
              <g key={e.id ?? i} className={`myair-ft-edge${dimmed ? " myair-ft-dim" : ""}`}
                style={e.ref ? { cursor: "pointer" } : undefined}
                onClick={() => e.ref && openRef(e.ref)}>
                <line x1={x1} y1={y1} x2={x2} y2={y2} strokeDasharray={e.dashed ? "5 3" : undefined} markerEnd="url(#myair-ft-arrow)" />
                {e.label ? <text x={(x1 + x2) / 2} y={(y1 + y2) / 2 - 5} textAnchor="middle" className="myair-ft-edge-label">{e.label}</text> : null}
              </g>
            );
          })}

          {/* Active step animated moves */}
          {activeMoves.map((m, i) => {
            const a = layout.nodes.get(m.from);
            const b = layout.nodes.get(m.to);
            if (!a || !b) return null;
            const { x1, y1, x2, y2 } = connectBoxes(a, b);
            const midX = (x1 + x2) / 2;
            const midY = (y1 + y2) / 2;
            const cls = m.failed ? "myair-ft-move-failed" : m.reply ? "myair-ft-move-reply" : "myair-ft-move-call";
            return (
              <g key={`m-${i}`} className={`myair-ft-move ${cls}`}>
                <line x1={x1} y1={y1} x2={x2} y2={y2} strokeDasharray={m.reply ? "6 4" : "8 4"} markerEnd="url(#myair-ft-arrow)" />
                <circle cx={midX} cy={midY} r={4.5} className="myair-ft-token" />
                {m.label ? (
                  <text x={midX} y={midY - 9} textAnchor="middle" className="myair-ft-move-label">
                    {m.failed ? `✕ ${m.label}` : m.label}
                  </text>
                ) : null}
              </g>
            );
          })}

          {/* Nodes */}
          {nodes.map((n) => {
            const box = layout.nodes.get(n.id);
            if (!box) return null;
            const focused = focusSet.size === 0 || focusSet.has(n.id);
            return (
              <g
                key={n.id}
                className={`myair-ft-node myair-ft-kind-${n.kind ?? "component"}${focused ? " myair-ft-focused" : " myair-ft-dim"}`}
                style={n.ref ? { cursor: "pointer" } : undefined}
                onClick={() => n.ref && openRef(n.ref)}
              >
                {n.ref ? <title>{`Open ${formatSourceRef(n.ref)}`}</title> : null}
                <rect x={box.x} y={box.y} width={box.w} height={box.h} rx={n.kind === "person" ? 18 : 7}
                  strokeDasharray={n.kind === "external" ? "5 3" : undefined} />
                {n.tag || n.kind ? (
                  <text x={box.x + 8} y={box.y + 14} className="myair-ft-node-tag">{(n.tag ?? n.kind ?? "").toUpperCase()}</text>
                ) : null}
                <text x={box.x + box.w / 2} y={box.y + box.h / 2 + 7} textAnchor="middle" className="myair-ft-node-label">
                  {n.label.length > 20 ? `${n.label.slice(0, 19)}…` : n.label}{n.ref ? " ↗" : ""}
                </text>
              </g>
            );
          })}
        </svg>
      </div>

      {steps.length > 0 ? (
        <>
          <div className="myair-flowtour-dots" role="tablist" aria-label="Tour steps">
            {steps.map((s, i) => (
              <button
                key={i}
                type="button"
                role="tab"
                aria-selected={i === clampedIdx}
                className={`myair-flowtour-dot${i === clampedIdx ? " myair-flowtour-dot-active" : ""}`}
                title={`Step ${i + 1}: ${s.caption}`}
                onClick={() => (setPlaying(false), setStepIdx(i))}
              >
                {i + 1}
              </button>
            ))}
          </div>
          {current ? (
            <GuidedTourPanel
              index={clampedIdx}
              total={steps.length}
              heading={current.caption}
              source={current.ref}
              onStep={(next) => (setPlaying(false), setStepIdx(next))}
            />
          ) : null}
        </>
      ) : null}
    </div>
  );
}

function connectBoxes(a: { x: number; y: number; w: number; h: number }, b: { x: number; y: number; w: number; h: number }) {
  const acx = a.x + a.w / 2;
  const acy = a.y + a.h / 2;
  const bcx = b.x + b.w / 2;
  const bcy = b.y + b.h / 2;
  const dx = bcx - acx;
  const dy = bcy - acy;
  if (Math.abs(dx) >= Math.abs(dy)) {
    return dx >= 0
      ? { x1: a.x + a.w, y1: acy, x2: b.x - 4, y2: bcy }
      : { x1: a.x, y1: acy, x2: b.x + b.w + 4, y2: bcy };
  }
  return dy >= 0
    ? { x1: acx, y1: a.y + a.h, x2: bcx, y2: b.y - 4 }
    : { x1: acx, y1: a.y, x2: bcx, y2: b.y + b.h + 4 };
}
