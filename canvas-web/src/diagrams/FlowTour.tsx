// FlowTour: declarative stepped architecture/data-flow player backed by elkjs with animated token moves, scenarios, zoom/pan and GuidedTourPanel.
import { useCallback, useEffect, useId, useMemo, useRef, useState } from "react";
import { useTriggerAction } from "@openuidev/react-lang";
import { formatSourceRef, openFileParams, type SourceRef } from "../code/anchor";
import {
  fallbackLayeredLayout,
  runElkLayout,
  type GraphLayoutResult,
  type LayoutDirection,
  type LayoutPoint,
} from "./elkLayout";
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

const STEP_MS = 2200;
const MIN_ZOOM = 0.35;
const MAX_ZOOM = 2.5;
const ZOOM_STEP = 1.18;

export function FlowTourView({ props }: { props: FlowTourProps }) {
  const trigger = useTriggerAction();
  const uid = useId().replace(/:/g, "");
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

  const stageRef = useRef<HTMLDivElement | null>(null);
  const [zoom, setZoom] = useState(1);
  const userZoomedRef = useRef(false);
  const [panning, setPanning] = useState(false);
  const dragRef = useRef<{ startX: number; startY: number; scrollLeft: number; scrollTop: number; moved: boolean } | null>(null);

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

  const nodeMetrics = useMemo(() => {
    const map = new Map<string, { lines: string[]; w: number; h: number }>();
    for (const n of nodes) {
      const lines = wrapNodeLabel(n.label);
      const maxLineLen = Math.max(...lines.map((l) => l.length), 8);
      const tagLen = (n.tag ?? n.kind ?? "").length;
      const w = Math.round(
        Math.max(
          168,
          Math.min(256, Math.max(maxLineLen * 7.4 + 28, tagLen * 6.4 + (n.ref ? 38 : 22))),
        ),
      );
      const h = lines.length > 1 ? 68 : 56;
      map.set(n.id, { lines, w, h });
    }
    return map;
  }, [nodes]);

  const groupLabels = useMemo(() => new Map(groups.map((g) => [g.id, g.label])), [groups]);

  const layoutInputs = useMemo(
    () =>
      nodes.map((n) => {
        const m = nodeMetrics.get(n.id)!;
        return { id: n.id, w: m.w, h: m.h, group: n.group };
      }),
    [nodes, nodeMetrics],
  );
  const edgeInputs = useMemo(
    () => edges.map((e, i) => ({ id: e.id ?? `e-${i}`, from: e.from, to: e.to, label: e.label })),
    [edges],
  );
  const fallback = useMemo(
    () => fallbackLayeredLayout(layoutInputs, edgeInputs, direction, 84, 44),
    [layoutInputs, edgeInputs, direction],
  );
  const [layout, setLayout] = useState<GraphLayoutResult>(fallback);

  useEffect(() => {
    setLayout(fallback);
    let cancelled = false;
    void runElkLayout(layoutInputs, edgeInputs, direction, 44, 92, groupLabels).then((res) => {
      if (!cancelled) setLayout(res);
    });
    return () => { cancelled = true; };
  }, [fallback, layoutInputs, edgeInputs, direction, groupLabels]);

  const clampZoom = (z: number) => Math.round(Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, z)) * 100) / 100;

  const setZoomManual = useCallback((next: number) => {
    userZoomedRef.current = true;
    setZoom(clampZoom(next));
  }, []);

  const zoomBy = useCallback((factor: number) => {
    userZoomedRef.current = true;
    setZoom((z) => clampZoom(z * factor));
  }, []);

  const fitToStage = useCallback(() => {
    const stage = stageRef.current;
    if (!stage || layout.width <= 0 || layout.height <= 0) {
      setZoomManual(1);
      return;
    }
    const availW = Math.max(120, stage.clientWidth - 20);
    const availH = Math.max(120, stage.clientHeight - 20);
    const ratio = stage.clientHeight > 0 ? Math.min(availW / layout.width, availH / layout.height, 1) : Math.min(availW / layout.width, 1);
    userZoomedRef.current = true;
    setZoom(clampZoom(ratio));
  }, [layout.width, layout.height, setZoomManual]);

  // Auto-fit once when a wide diagram settles inside a narrower container, unless the user already zoomed.
  useEffect(() => {
    if (userZoomedRef.current) return;
    const stage = stageRef.current;
    if (!stage || stage.clientWidth <= 0 || layout.width <= 0) return;
    const availW = stage.clientWidth - 20;
    if (layout.width > availW) {
      setZoom(clampZoom(Math.max(0.45, availW / layout.width)));
    } else {
      setZoom(1);
    }
  }, [layout.width, layout.height]);

  // Ctrl/Meta + wheel zooms smoothly around the pointer without blocking normal page scroll.
  useEffect(() => {
    const stage = stageRef.current;
    if (!stage) return;
    const onWheel = (e: WheelEvent) => {
      if (!e.ctrlKey && !e.metaKey) return;
      e.preventDefault();
      const rect = stage.getBoundingClientRect();
      const pointerX = e.clientX - rect.left + stage.scrollLeft;
      const pointerY = e.clientY - rect.top + stage.scrollTop;
      const factor = e.deltaY < 0 ? 1.12 : 1 / 1.12;
      userZoomedRef.current = true;
      setZoom((prev) => {
        const next = clampZoom(prev * factor);
        if (next === prev) return prev;
        const scale = next / prev;
        requestAnimationFrame(() => {
          stage.scrollLeft = pointerX * scale - (e.clientX - rect.left);
          stage.scrollTop = pointerY * scale - (e.clientY - rect.top);
        });
        return next;
      });
    };
    stage.addEventListener("wheel", onWheel, { passive: false });
    return () => stage.removeEventListener("wheel", onWheel);
  }, []);

  const focusSet = useMemo(() => {
    const set = new Set<string>(current?.focus ?? []);
    for (const m of current?.moves ?? []) {
      set.add(m.from);
      set.add(m.to);
    }
    return set;
  }, [current]);

  const activeMoves = current?.moves ?? [];

  // Suppress static edge labels when an active move on the same pair has its own label, preventing collisions.
  const activeMoveLabelPairs = useMemo(() => {
    const pairs = new Set<string>();
    for (const m of activeMoves) {
      if (m.label) {
        pairs.add(`${m.from}->${m.to}`);
        pairs.add(`${m.to}->${m.from}`);
      }
    }
    return pairs;
  }, [activeMoves]);

  // Map (from->to) to ELK-routed polyline so active moves follow the same clean path as their underlying edge.
  const routedEdgeByPair = useMemo(() => {
    const map = new Map<string, LayoutPoint[]>();
    edges.forEach((e, i) => {
      const pts = layout.edges.get(e.id ?? `e-${i}`);
      if (pts && pts.length >= 2) {
        map.set(`${e.from}->${e.to}`, pts);
      }
    });
    return map;
  }, [edges, layout.edges]);

  const openRef = (ref: SourceRef) =>
    trigger("", undefined, { steps: [{ type: "custom_action", name: "OpenFile", params: openFileParams(ref) }] });

  if (nodes.length === 0) {
    return <div className="myair-diag-empty">FlowTour: add at least one node.</div>;
  }

  const arrowEdgeId = `myair-ft-arrow-edge-${uid}`;
  const arrowCallId = `myair-ft-arrow-call-${uid}`;
  const arrowReplyId = `myair-ft-arrow-reply-${uid}`;
  const arrowFailedId = `myair-ft-arrow-failed-${uid}`;

  const edgeRenderData = edges.map((e, i) => {
    const a = layout.nodes.get(e.from);
    const b = layout.nodes.get(e.to);
    if (!a || !b) return null;
    const edgeId = e.id ?? `e-${i}`;
    const pts = layout.edges.get(edgeId) ?? connectBoxes(a, b);
    const mid = polylineMidpoint(pts);
    const dimmed = focusSet.size > 0 && !(focusSet.has(e.from) && focusSet.has(e.to));
    const hideLabel = activeMoveLabelPairs.has(`${e.from}->${e.to}`);
    return { edge: e, key: edgeId, pts, d: pointsToPath(pts), mid, dimmed, hideLabel };
  });

  const moveRenderData = activeMoves.map((m, i) => {
    const a = layout.nodes.get(m.from);
    const b = layout.nodes.get(m.to);
    if (!a || !b) return null;
    const forward = routedEdgeByPair.get(`${m.from}->${m.to}`);
    const reverse = routedEdgeByPair.get(`${m.to}->${m.from}`);
    const pts = forward ?? (reverse ? [...reverse].reverse() : connectBoxes(a, b));
    const mid = polylineMidpoint(pts);
    const cls = m.failed ? "myair-ft-move-failed" : m.reply ? "myair-ft-move-reply" : "myair-ft-move-call";
    const markerId = m.failed ? arrowFailedId : m.reply ? arrowReplyId : arrowCallId;
    return { move: m, key: `m-${i}`, pts, d: pointsToPath(pts), mid, cls, markerId };
  });

  const svgWidth = Math.max(1, Math.round(layout.width * zoom));
  const svgHeight = Math.max(1, Math.round(layout.height * zoom));

  return (
    <div
      className="myair-diag myair-flowtour"
      tabIndex={0}
      data-canvas-section={props.title ? `Flow Tour: ${props.title}` : "Flow Tour"}
      onKeyDown={(e) => {
        if (e.key === "+" || e.key === "=") { e.preventDefault(); zoomBy(ZOOM_STEP); return; }
        if (e.key === "-" || e.key === "_") { e.preventDefault(); zoomBy(1 / ZOOM_STEP); return; }
        if (e.key === "0") { e.preventDefault(); fitToStage(); return; }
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
        <div className="myair-flowtour-zoom" role="group" aria-label="Zoom controls">
          <button type="button" className="myair-tour-btn" disabled={zoom <= MIN_ZOOM}
            onClick={() => zoomBy(1 / ZOOM_STEP)} title="Zoom out (−)" aria-label="Zoom out">−</button>
          <button type="button" className="myair-tour-btn myair-flowtour-zoom-pct"
            onClick={() => setZoomManual(1)} title="Reset zoom to 100%">{Math.round(zoom * 100)}%</button>
          <button type="button" className="myair-tour-btn" disabled={zoom >= MAX_ZOOM}
            onClick={() => zoomBy(ZOOM_STEP)} title="Zoom in (+)" aria-label="Zoom in">+</button>
          <button type="button" className="myair-tour-btn"
            onClick={fitToStage} title="Fit diagram to view (0)">Fit</button>
        </div>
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

      <div
        ref={stageRef}
        className={`myair-flowtour-stage${panning ? " myair-flowtour-panning" : ""}`}
        onMouseDown={(e) => {
          if (e.button !== 0 || !stageRef.current) return;
          dragRef.current = {
            startX: e.clientX,
            startY: e.clientY,
            scrollLeft: stageRef.current.scrollLeft,
            scrollTop: stageRef.current.scrollTop,
            moved: false,
          };
        }}
        onMouseMove={(e) => {
          const drag = dragRef.current;
          const stage = stageRef.current;
          if (!drag || !stage) return;
          const dx = e.clientX - drag.startX;
          const dy = e.clientY - drag.startY;
          if (!drag.moved && Math.hypot(dx, dy) > 4) {
            drag.moved = true;
            setPanning(true);
          }
          if (drag.moved) {
            stage.scrollLeft = drag.scrollLeft - dx;
            stage.scrollTop = drag.scrollTop - dy;
          }
        }}
        onMouseUp={() => {
          if (dragRef.current?.moved) setPanning(false);
          if (dragRef.current && !dragRef.current.moved) dragRef.current = null;
        }}
        onMouseLeave={() => {
          if (dragRef.current) {
            dragRef.current = null;
            setPanning(false);
          }
        }}
        onClickCapture={(e) => {
          if (dragRef.current?.moved) {
            e.preventDefault();
            e.stopPropagation();
          }
          dragRef.current = null;
        }}
      >
        <svg
          className="myair-flowtour-svg"
          width={svgWidth}
          height={svgHeight}
          viewBox={`0 0 ${layout.width} ${layout.height}`}
          role="img"
          aria-label={props.title ?? "Flow Tour"}
        >
          <defs>
            <marker id={arrowEdgeId} viewBox="0 0 10 10" refX="8.5" refY="5" markerWidth="6.5" markerHeight="6.5" orient="auto-start-reverse">
              <path d="M 0 1.2 L 9.5 5 L 0 8.8 z" className="myair-ft-arrow-edge" />
            </marker>
            <marker id={arrowCallId} viewBox="0 0 10 10" refX="8.5" refY="5" markerWidth="6.5" markerHeight="6.5" orient="auto-start-reverse">
              <path d="M 0 1.2 L 9.5 5 L 0 8.8 z" fill="#3574f0" />
            </marker>
            <marker id={arrowReplyId} viewBox="0 0 10 10" refX="8.5" refY="5" markerWidth="6.5" markerHeight="6.5" orient="auto-start-reverse">
              <path d="M 0 1.2 L 9.5 5 L 0 8.8 z" fill="#1a7f37" />
            </marker>
            <marker id={arrowFailedId} viewBox="0 0 10 10" refX="8.5" refY="5" markerWidth="6.5" markerHeight="6.5" orient="auto-start-reverse">
              <path d="M 0 1.2 L 9.5 5 L 0 8.8 z" fill="#cf222e" />
            </marker>
          </defs>

          {/* Groups */}
          {groups.map((g) => {
            const box = layout.groups.get(g.id);
            if (!box) return null;
            return (
              <g key={g.id} className={`myair-ft-group myair-ft-group-${g.color ?? "gray"}`}>
                <rect x={box.x} y={box.y} width={box.w} height={box.h} rx={10} />
                <text x={box.x + 12} y={box.y + 18} className="myair-ft-group-label">{g.label}</text>
              </g>
            );
          })}

          {/* Static edge paths */}
          {edgeRenderData.map((item) => {
            if (!item) return null;
            const { edge, key, d, dimmed } = item;
            return (
              <g key={key} className={`myair-ft-edge${dimmed ? " myair-ft-dim" : ""}`}
                style={edge.ref ? { cursor: "pointer" } : undefined}
                onClick={() => edge.ref && openRef(edge.ref)}>
                <path d={d} fill="none" strokeDasharray={edge.dashed ? "5 3" : undefined} markerEnd={`url(#${arrowEdgeId})`} />
              </g>
            );
          })}

          {/* Active step animated move paths */}
          {moveRenderData.map((item) => {
            if (!item) return null;
            const { move, key, d, mid, cls, markerId } = item;
            return (
              <g key={key} className={`myair-ft-move ${cls}`}>
                <path d={d} fill="none" strokeDasharray={move.reply ? "6 4" : "8 4"} markerEnd={`url(#${markerId})`} />
                <circle cx={mid.x} cy={mid.y} r={4.5} className="myair-ft-token" />
              </g>
            );
          })}

          {/* Nodes */}
          {nodes.map((n) => {
            const box = layout.nodes.get(n.id);
            const metrics = nodeMetrics.get(n.id);
            if (!box || !metrics) return null;
            const focused = focusSet.size === 0 || focusSet.has(n.id);
            const { lines } = metrics;
            const hasTag = Boolean(n.tag || n.kind);
            const bodyTop = hasTag ? box.y + 20 : box.y + 6;
            const bodyCenterY = bodyTop + (box.y + box.h - bodyTop) / 2;
            const firstLineY = lines.length > 1 ? bodyCenterY - 4 : bodyCenterY + 4;
            return (
              <g
                key={n.id}
                className={`myair-ft-node myair-ft-kind-${n.kind ?? "component"}${focused ? " myair-ft-focused" : " myair-ft-dim"}`}
                style={n.ref ? { cursor: "pointer" } : undefined}
                onClick={() => n.ref && openRef(n.ref)}
              >
                <title>{n.ref ? `${n.label} — Open ${formatSourceRef(n.ref)}` : n.label}</title>
                <rect x={box.x} y={box.y} width={box.w} height={box.h} rx={n.kind === "person" ? 18 : 8}
                  strokeDasharray={n.kind === "external" ? "5 3" : undefined} />
                {hasTag ? (
                  <text x={box.x + 10} y={box.y + 15} className="myair-ft-node-tag">{(n.tag ?? n.kind ?? "").toUpperCase()}</text>
                ) : null}
                {n.ref ? (
                  <text x={box.x + box.w - 9} y={box.y + 15} textAnchor="end" className="myair-ft-node-ref" aria-hidden="true">↗</text>
                ) : null}
                <text x={box.x + box.w / 2} y={firstLineY} textAnchor="middle" className="myair-ft-node-label">
                  {lines.map((line, idx) => (
                    <tspan key={idx} x={box.x + box.w / 2} dy={idx === 0 ? 0 : 15}>{line}</tspan>
                  ))}
                </text>
              </g>
            );
          })}

          {/* Static edge label pills (rendered above edges/nodes so they never get clipped) */}
          {edgeRenderData.map((item) => {
            if (!item || item.hideLabel) return null;
            const text = item.edge.label;
            if (!text) return null;
            const { edge, key, mid, dimmed } = item;
            const pillW = Math.round(text.length * 6.1 + 12);
            const pillH = 18;
            return (
              <g key={`lbl-${key}`} className={`myair-ft-edge-lbl-group${dimmed ? " myair-ft-dim" : ""}`}
                style={edge.ref ? { cursor: "pointer" } : undefined}
                onClick={() => edge.ref && openRef(edge.ref)}>
                <rect x={mid.x - pillW / 2} y={mid.y - pillH / 2} width={pillW} height={pillH} rx={4} className="myair-ft-label-pill" />
                <text x={mid.x} y={mid.y + 3.5} textAnchor="middle" className="myair-ft-edge-label">{text}</text>
              </g>
            );
          })}

          {/* Active move label pills */}
          {moveRenderData.map((item) => {
            if (!item) return null;
            const label = item.move.label;
            if (!label) return null;
            const { move, key, mid, cls } = item;
            const text = move.failed ? `✕ ${label}` : label;
            const pillW = Math.round(text.length * 6.5 + 14);
            const pillH = 20;
            const cy = mid.y - 16;
            return (
              <g key={`mlbl-${key}`} className={`myair-ft-move-lbl-group ${cls}`}>
                <rect x={mid.x - pillW / 2} y={cy - pillH / 2} width={pillW} height={pillH} rx={5} className="myair-ft-move-pill" />
                <text x={mid.x} y={cy + 4} textAnchor="middle" className="myair-ft-move-label">{text}</text>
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

/** Splits a node label into 1–2 balanced lines so long names stay legible without truncating at 20 chars. */
export function wrapNodeLabel(label: string, maxChars = 26): string[] {
  const trimmed = label.trim();
  if (trimmed.length <= maxChars) return [trimmed];
  const target = Math.ceil(trimmed.length / 2);
  let bestWordIdx = -1;
  let bestWordDist = Number.POSITIVE_INFINITY;
  let bestCamelIdx = -1;
  let bestCamelDist = Number.POSITIVE_INFINITY;
  for (let i = 1; i < trimmed.length - 1; i++) {
    const ch = trimmed[i];
    const prev = trimmed[i - 1];
    const dist = Math.abs(i - target);
    if (ch === " " || ch === "/" || ch === ">" || ch === "+" || ch === "(" || ch === ":" || ch === "-") {
      if (dist < bestWordDist) {
        bestWordDist = dist;
        bestWordIdx = i;
      }
    } else if (prev >= "a" && prev <= "z" && ch >= "A" && ch <= "Z") {
      if (dist < bestCamelDist) {
        bestCamelDist = dist;
        bestCamelIdx = i;
      }
    }
  }
  const splitAt =
    bestWordIdx > 0 && bestWordDist <= maxChars * 0.45
      ? bestWordIdx
      : bestCamelIdx > 0 && bestCamelDist <= maxChars * 0.45
        ? bestCamelIdx
        : Math.min(maxChars, target);
  let line1 = trimmed.slice(0, splitAt).trim();
  let line2 = trimmed.slice(splitAt).trim();
  if (line1.length > maxChars + 4) line1 = `${line1.slice(0, maxChars + 3)}…`;
  if (line2.length > maxChars + 4) line2 = `${line2.slice(0, maxChars + 3)}…`;
  return line2 ? [line1, line2] : [line1];
}

function connectBoxes(
  a: { x: number; y: number; w: number; h: number },
  b: { x: number; y: number; w: number; h: number },
): LayoutPoint[] {
  const acx = a.x + a.w / 2;
  const acy = a.y + a.h / 2;
  const bcx = b.x + b.w / 2;
  const bcy = b.y + b.h / 2;
  const dx = bcx - acx;
  const dy = bcy - acy;
  if (Math.abs(dx) >= Math.abs(dy)) {
    return dx >= 0
      ? [{ x: a.x + a.w, y: acy }, { x: b.x - 4, y: bcy }]
      : [{ x: a.x, y: acy }, { x: b.x + b.w + 4, y: bcy }];
  }
  return dy >= 0
    ? [{ x: acx, y: a.y + a.h }, { x: bcx, y: b.y - 4 }]
    : [{ x: acx, y: a.y }, { x: bcx, y: b.y + b.h + 4 }];
}

function pointsToPath(pts: LayoutPoint[], cornerRadius = 8): string {
  if (pts.length === 0) return "";
  if (pts.length === 1) return `M ${pts[0].x} ${pts[0].y}`;
  if (pts.length === 2) return `M ${pts[0].x} ${pts[0].y} L ${pts[1].x} ${pts[1].y}`;
  let d = `M ${pts[0].x} ${pts[0].y}`;
  for (let i = 1; i < pts.length - 1; i++) {
    const prev = pts[i - 1];
    const cur = pts[i];
    const next = pts[i + 1];
    const d1 = Math.hypot(cur.x - prev.x, cur.y - prev.y);
    const d2 = Math.hypot(next.x - cur.x, next.y - cur.y);
    const r = Math.min(cornerRadius, d1 / 2, d2 / 2);
    if (r <= 0.5) {
      d += ` L ${cur.x} ${cur.y}`;
      continue;
    }
    const p1x = cur.x - ((cur.x - prev.x) / d1) * r;
    const p1y = cur.y - ((cur.y - prev.y) / d1) * r;
    const p2x = cur.x + ((next.x - cur.x) / d2) * r;
    const p2y = cur.y + ((next.y - cur.y) / d2) * r;
    d += ` L ${p1x.toFixed(1)} ${p1y.toFixed(1)} Q ${cur.x} ${cur.y} ${p2x.toFixed(1)} ${p2y.toFixed(1)}`;
  }
  const last = pts[pts.length - 1];
  d += ` L ${last.x} ${last.y}`;
  return d;
}

function polylineMidpoint(pts: LayoutPoint[]): LayoutPoint {
  if (pts.length === 0) return { x: 0, y: 0 };
  if (pts.length === 1) return pts[0];
  let total = 0;
  const segs: number[] = [];
  for (let i = 1; i < pts.length; i++) {
    const len = Math.hypot(pts[i].x - pts[i - 1].x, pts[i].y - pts[i - 1].y);
    segs.push(len);
    total += len;
  }
  if (total === 0) return pts[0];
  let rem = total / 2;
  for (let i = 0; i < segs.length; i++) {
    if (rem <= segs[i] || i === segs.length - 1) {
      const t = segs[i] === 0 ? 0 : rem / segs[i];
      return {
        x: Math.round(pts[i].x + (pts[i + 1].x - pts[i].x) * t),
        y: Math.round(pts[i].y + (pts[i + 1].y - pts[i].y) * t),
      };
    }
    rem -= segs[i];
  }
  return pts[Math.floor(pts.length / 2)];
}
