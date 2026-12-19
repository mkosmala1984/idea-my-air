// DatabaseLens: interactive ERD and data-flow viewer with PK/FK links, example values, and use-case operation highlighting.
import { useMemo, useState } from "react";
import { useTriggerAction } from "@openuidev/react-lang";
import { formatSourceRef, openFileParams, type SourceRef } from "../code/anchor";

export interface DbField {
  name: string;
  type?: string;
  key?: "pk" | "fk";
  fkTarget?: string;
  example?: string;
}

export interface DbCollection {
  id: string;
  name: string;
  fields: DbField[];
  ref?: SourceRef;
}

export interface DbStore {
  id: string;
  name: string;
  kind?: "relational" | "document" | "kv";
  collections: DbCollection[];
}

export interface DbOperation {
  actor: string;
  target: string;
  op: "read" | "write" | "delete";
  label?: string;
  ref?: SourceRef;
}

export interface DbUseCase {
  id: string;
  name: string;
  description?: string;
  operations: DbOperation[];
}

export interface DatabaseLensProps {
  stores: DbStore[];
  actors?: { id: string; name: string }[];
  cases?: DbUseCase[];
  title?: string;
}

export function DatabaseLensView({ props }: { props: DatabaseLensProps }) {
  const trigger = useTriggerAction();
  const stores = props.stores ?? [];
  const cases = props.cases ?? [];
  const actorsById = useMemo(() => new Map((props.actors ?? []).map((a) => [a.id, a.name])), [props.actors]);
  const [caseId, setCaseId] = useState<string | null>(cases[0]?.id ?? null);
  const [showExamples, setShowExamples] = useState(true);

  const activeCase = cases.find((c) => c.id === caseId) ?? null;
  const opsByTarget = useMemo(() => {
    const map = new Map<string, DbOperation[]>();
    for (const op of activeCase?.operations ?? []) {
      const list = map.get(op.target) ?? [];
      list.push(op);
      map.set(op.target, list);
    }
    return map;
  }, [activeCase]);

  const open = (ref: SourceRef) =>
    trigger("", undefined, { steps: [{ type: "custom_action", name: "OpenFile", params: openFileParams(ref) }] });

  if (stores.length === 0) {
    return <div className="myair-diag-empty">DatabaseLens: no stores provided.</div>;
  }

  return (
    <div className="myair-diag myair-dblens" data-canvas-section={props.title ? `Database: ${props.title}` : "Database Lens"}>
      <div className="myair-diag-bar">
        <strong>{props.title ?? "Database Lens"}</strong>
        <span className="myair-tour-spacer" />
        <button type="button" className="myair-tour-btn" aria-pressed={showExamples} onClick={() => setShowExamples((s) => !s)}>
          Examples
        </button>
      </div>

      {cases.length > 0 ? (
        <div className="myair-dblens-cases">
          <div className="myair-dblens-case-tabs" role="tablist" aria-label="Use cases">
            <button type="button" role="tab" aria-selected={caseId === null} className={`myair-tour-btn${caseId === null ? " myair-tour-btn-active" : ""}`}
              onClick={() => setCaseId(null)}>
              Schema only
            </button>
            {cases.map((c) => (
              <button key={c.id} type="button" role="tab" aria-selected={caseId === c.id}
                className={`myair-tour-btn${caseId === c.id ? " myair-tour-btn-active" : ""}`}
                onClick={() => setCaseId(c.id)}>
                {c.name}
              </button>
            ))}
          </div>
          {activeCase?.description ? <p className="myair-dblens-case-desc">{activeCase.description}</p> : null}
        </div>
      ) : null}

      <div className="myair-dblens-stores">
        {stores.map((store) => (
          <div key={store.id} className="myair-dblens-store">
            <div className="myair-dblens-store-head">
              <span>{store.name}</span>
              <span className="myair-dblens-kind">{store.kind ?? "relational"}</span>
            </div>
            <div className="myair-dblens-grid">
              {store.collections.map((col) => {
                const ops = opsByTarget.get(col.id) ?? [];
                const touched = ops.length > 0;
                return (
                  <div key={col.id} className={`myair-dblens-card${activeCase && !touched ? " myair-dblens-dim" : ""}${touched ? " myair-dblens-touched" : ""}`}>
                    <div className="myair-dblens-card-head">
                      <strong>{col.name}</strong>
                      {col.ref ? (
                        <button type="button" className="myair-fileref myair-dblens-ref" title={`Open ${formatSourceRef(col.ref)}`} onClick={() => open(col.ref!)}>
                          schema ↗
                        </button>
                      ) : null}
                    </div>
                    <table className="myair-dblens-fields">
                      <tbody>
                        {col.fields.map((f) => (
                          <tr key={f.name}>
                            <td className="myair-dblens-fname">
                              {f.key ? <span className={`myair-dblens-key myair-dblens-key-${f.key}`}>{f.key.toUpperCase()}</span> : null}
                              {f.name}
                            </td>
                            <td className="myair-dblens-ftype">
                              {f.type ?? ""}
                              {f.fkTarget ? <span className="myair-dblens-fk"> → {f.fkTarget}</span> : null}
                            </td>
                            {showExamples && f.example ? <td className="myair-dblens-fex">{f.example}</td> : null}
                          </tr>
                        ))}
                      </tbody>
                    </table>
                    {ops.length > 0 ? (
                      <div className="myair-dblens-ops">
                        {ops.map((op, i) => (
                          <div key={i} className={`myair-dblens-op myair-dblens-op-${op.op}`}>
                            <span className="myair-dblens-op-badge">{op.op.toUpperCase()}</span>
                            <span>{actorsById.get(op.actor) ?? op.actor}{op.label ? `: ${op.label}` : ""}</span>
                            {op.ref ? (
                              <button type="button" className="myair-fileref" title={`Open ${formatSourceRef(op.ref)}`} onClick={() => open(op.ref!)}>↗</button>
                            ) : null}
                          </div>
                        ))}
                      </div>
                    ) : null}
                  </div>
                );
              })}
            </div>
          </div>
        ))}
      </div>
    </div>
  );
}
