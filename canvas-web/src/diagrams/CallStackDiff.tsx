// CallStackDiff: indented base-vs-head call tree with SVG elbow connectors, status badges, and clickable ref/callSite links.
import { useMemo, useState } from "react";
import { useTriggerAction } from "@openuidev/react-lang";
import { formatSourceRef, openFileParams, type SourceRef } from "../code/anchor";

export interface CallStackFrame {
  id: string;
  name: string;
  parent?: string;
  status?: "unchanged" | "added" | "removed" | "modified";
  via?: "call" | "async" | "callback" | "rpc" | "event";
  detail?: string;
  ref?: SourceRef;
  callSite?: SourceRef;
}

export interface CallStackDiffProps {
  frames: CallStackFrame[];
  title?: string;
}

interface TreeRow {
  frame: CallStackFrame;
  depth: number;
  hasChangedDescendant: boolean;
}

const STATUS_MARK: Record<NonNullable<CallStackFrame["status"]>, string> = {
  unchanged: "·",
  added: "+",
  removed: "−",
  modified: "~",
};

/** Flattens [frames] into depth-first tree rows, marking branches that contain any changed frame. */
export function buildCallTreeRows(frames: CallStackFrame[]): TreeRow[] {
  const byId = new Map(frames.map((f) => [f.id, f]));
  const children = new Map<string | null, CallStackFrame[]>();
  for (const f of frames) {
    const key = f.parent && byId.has(f.parent) && f.parent !== f.id ? f.parent : null;
    const list = children.get(key) ?? [];
    list.push(f);
    children.set(key, list);
  }

  const changedSubtree = new Map<string, boolean>();
  const visiting = new Set<string>();
  const hasChange = (id: string): boolean => {
    if (changedSubtree.has(id)) return changedSubtree.get(id)!;
    if (visiting.has(id)) return false;
    visiting.add(id);
    const f = byId.get(id);
    const selfChanged = f?.status != null && f.status !== "unchanged";
    const kidsChanged = (children.get(id) ?? []).some((c) => hasChange(c.id));
    visiting.delete(id);
    const res = selfChanged || kidsChanged;
    changedSubtree.set(id, res);
    return res;
  };

  const rows: TreeRow[] = [];
  const emitted = new Set<string>();
  const walk = (parentId: string | null, depth: number) => {
    for (const f of children.get(parentId) ?? []) {
      if (emitted.has(f.id)) continue;
      emitted.add(f.id);
      rows.push({ frame: f, depth, hasChangedDescendant: hasChange(f.id) });
      walk(f.id, depth + 1);
    }
  };
  walk(null, 0);
  // Any disconnected cycle elements fall back to root depth.
  for (const f of frames) {
    if (!emitted.has(f.id)) rows.push({ frame: f, depth: 0, hasChangedDescendant: hasChange(f.id) });
  }
  return rows;
}

export function CallStackDiffView({ props }: { props: CallStackDiffProps }) {
  const trigger = useTriggerAction();
  const [changedOnly, setChangedOnly] = useState(false);
  const rows = useMemo(() => buildCallTreeRows(props.frames ?? []), [props.frames]);
  const visible = changedOnly ? rows.filter((r) => r.hasChangedDescendant) : rows;
  const counts = useMemo(() => {
    let added = 0;
    let removed = 0;
    let modified = 0;
    for (const f of props.frames ?? []) {
      if (f.status === "added") added++;
      else if (f.status === "removed") removed++;
      else if (f.status === "modified") modified++;
    }
    return { added, removed, modified };
  }, [props.frames]);

  const open = (ref: SourceRef) =>
    trigger("", undefined, { steps: [{ type: "custom_action", name: "OpenFile", params: openFileParams(ref) }] });

  if (rows.length === 0) {
    return <div className="myair-diag-empty">CallStackDiff: no call frames provided.</div>;
  }

  return (
    <div className="myair-diag myair-calltree" data-canvas-section={props.title ? `Call Stack: ${props.title}` : "Call Stack Diff"}>
      <div className="myair-diag-bar">
        <strong>{props.title ?? "Call Stack Diff"}</strong>
        <span className="myair-diag-meta">
          {counts.added > 0 ? <span className="myair-diff-add">+{counts.added} </span> : null}
          {counts.removed > 0 ? <span className="myair-diff-del">−{counts.removed} </span> : null}
          {counts.modified > 0 ? <span className="myair-calltree-mod">~{counts.modified}</span> : null}
        </span>
        <span className="myair-tour-spacer" />
        <button type="button" className="myair-tour-btn" aria-pressed={changedOnly} onClick={() => setChangedOnly((c) => !c)}>
          {changedOnly ? "Showing changed" : "Changed only"}
        </button>
      </div>

      <div className="myair-calltree-rows">
        {visible.map(({ frame, depth }) => {
          const status = frame.status ?? "unchanged";
          return (
            <div key={frame.id} className={`myair-calltree-row myair-calltree-${status}`} style={{ paddingLeft: 10 + depth * 20 }}>
              {depth > 0 ? (
                <svg className="myair-calltree-elbow" width="14" height="18" viewBox="0 0 14 18" aria-hidden="true">
                  <path d="M 3 0 V 10 H 13" fill="none" stroke="currentColor" strokeWidth="1.3" />
                </svg>
              ) : null}
              <span className={`myair-calltree-glyph myair-calltree-glyph-${status}`}>{STATUS_MARK[status]}</span>
              {frame.via ? (
                frame.callSite ? (
                  <button type="button" className="myair-calltree-via myair-calltree-via-link"
                    title={`Open call site ${formatSourceRef(frame.callSite)}`} onClick={() => open(frame.callSite!)}>
                    {frame.via} ↗
                  </button>
                ) : (
                  <span className="myair-calltree-via">{frame.via}</span>
                )
              ) : null}
              {frame.ref ? (
                <button type="button" className="myair-fileref myair-calltree-name" title={`Open ${formatSourceRef(frame.ref)}`} onClick={() => open(frame.ref!)}>
                  {frame.name}
                </button>
              ) : (
                <span className="myair-calltree-name">{frame.name}</span>
              )}
              {frame.detail ? <span className="myair-calltree-detail">{frame.detail}</span> : null}
            </div>
          );
        })}
      </div>
    </div>
  );
}
