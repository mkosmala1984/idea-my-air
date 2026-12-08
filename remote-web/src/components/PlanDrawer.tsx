import React, { useCallback, useEffect, useMemo, useState } from "react";
import { answerPlanQuestions, fetchFolderPlan } from "../api";
import type { RemotePlanQuestion, RemotePlanResponse } from "../types";

interface Props {
  folderId: string;
  sessionId: string;
  refreshTick: number;
  onClose: () => void;
  onAnswered: () => void;
}

interface QuestionDraft {
  option: string | null;
  custom: string;
}

function combinedAnswer(draft: QuestionDraft | undefined): string | null {
  if (!draft) return null;
  const custom = draft.custom.trim();
  if (draft.option && custom) return `${draft.option} — ${custom}`;
  if (draft.option) return draft.option;
  if (custom) return custom;
  return null;
}

export function PlanDrawer({ folderId, sessionId, refreshTick, onClose, onAnswered }: Props) {
  const [plan, setPlan] = useState<RemotePlanResponse | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [info, setInfo] = useState<string | null>(null);
  const [sending, setSending] = useState(false);
  const [drafts, setDrafts] = useState<Record<string, QuestionDraft>>({});

  const load = useCallback(async () => {
    try {
      const next = await fetchFolderPlan(folderId);
      setPlan(next);
      setError(null);
    } catch (e) {
      setError(e instanceof Error ? e.message : "Failed to load plan");
    } finally {
      setLoading(false);
    }
  }, [folderId]);

  useEffect(() => {
    setLoading(true);
    setDrafts({});
    setInfo(null);
    void load();
  }, [folderId, load]);

  useEffect(() => {
    void load();
  }, [refreshTick, load]);

  const openQuestions = useMemo(
    () => plan?.questions.filter((q) => !q.resolved) ?? [],
    [plan],
  );

  const readyAnswers = useMemo(() => {
    const out: Record<string, string> = {};
    for (const q of openQuestions) {
      const ans = combinedAnswer(drafts[q.id]);
      if (ans) out[q.id] = ans;
    }
    return out;
  }, [openQuestions, drafts]);

  const answeredCount = Object.keys(readyAnswers).length;

  const toggleOption = (q: RemotePlanQuestion, opt: string) => {
    setDrafts((prev) => {
      const cur = prev[q.id] ?? { option: null, custom: "" };
      return {
        ...prev,
        [q.id]: { ...cur, option: cur.option === opt ? null : opt },
      };
    });
  };

  const setCustom = (q: RemotePlanQuestion, custom: string) => {
    setDrafts((prev) => {
      const cur = prev[q.id] ?? { option: null, custom: "" };
      return {
        ...prev,
        [q.id]: { ...cur, custom },
      };
    });
  };

  const onSendAnswers = async () => {
    if (answeredCount === 0 || sending) return;
    setSending(true);
    setError(null);
    setInfo(null);
    try {
      const targetSession = plan?.managerSessionId ?? sessionId;
      await answerPlanQuestions(folderId, readyAnswers, targetSession);
      setDrafts({});
      setInfo(`Sent ${answeredCount} answer${answeredCount === 1 ? "" : "s"} to Claude.`);
      onAnswered();
      window.setTimeout(() => void load(), 1000);
    } catch (e) {
      setError(e instanceof Error ? e.message : "Failed to send answers");
    } finally {
      setSending(false);
    }
  };

  return (
    <section className="remote-drawer">
      <div className="drawer-header">
        <div className="drawer-title">
          <strong>Plan{plan ? `: ${plan.folderName}` : ""}</strong>
          {openQuestions.length > 0 && (
            <span className="badge badge-needs">{openQuestions.length} open</span>
          )}
        </div>
        <div className="drawer-actions">
          <button type="button" className="icon-btn" onClick={() => void load()} title="Refresh plan">
            ↻
          </button>
          <button type="button" className="icon-btn" onClick={onClose} title="Close">
            ✕
          </button>
        </div>
      </div>

      {error && <div className="error-banner">{error}</div>}
      {info && <div className="info-banner">{info}</div>}

      <div className="drawer-body">
        {loading ? (
          <div className="drawer-empty">Loading plan…</div>
        ) : !plan ? (
          <div className="drawer-empty">No plan available for this folder.</div>
        ) : (
          <div className="plan-sections">
            {openQuestions.length > 0 && (
              <div className="plan-section">
                <div className="plan-section-head">
                  <span>Open Questions ({openQuestions.length})</span>
                  <button
                    type="button"
                    className="primary-btn compact-btn"
                    disabled={answeredCount === 0 || sending}
                    onClick={() => void onSendAnswers()}
                  >
                    {sending ? "Sending…" : `Send answers (${answeredCount})`}
                  </button>
                </div>
                {openQuestions.map((q) => {
                  const draft = drafts[q.id] ?? { option: null, custom: "" };
                  return (
                    <div key={q.id} className="plan-question-card">
                      <div className="plan-q-title">
                        <span className="plan-id">{q.id}</span> {q.text}
                      </div>
                      {q.options.length > 0 && (
                        <div className="plan-options">
                          {q.options.map((opt) => (
                            <button
                              key={opt}
                              type="button"
                              className={`option-chip ${draft.option === opt ? "selected" : ""}`}
                              onClick={() => toggleOption(q, opt)}
                            >
                              {opt}
                            </button>
                          ))}
                        </div>
                      )}
                      <input
                        type="text"
                        className="text-input compact"
                        placeholder={q.options.length > 0 ? "Optional note or custom answer…" : "Type your answer…"}
                        value={draft.custom}
                        onChange={(e) => setCustom(q, e.target.value)}
                      />
                    </div>
                  );
                })}
              </div>
            )}

            {plan.milestones.length > 0 && (
              <div className="plan-section">
                <div className="plan-section-head">
                  <span>Milestones</span>
                </div>
                {plan.milestones.map((m) => (
                  <div key={m.id} className="plan-milestone">
                    <div className="plan-m-title">
                      <span className="plan-id">{m.id}</span> {m.title}
                      {m.done && <span className="plan-done-tag">done</span>}
                    </div>
                    {m.tasks.length > 0 && (
                      <ul className="plan-tasks">
                        {m.tasks.map((t) => (
                          <li key={t.id} className={`plan-task status-${t.status}`}>
                            <span className="plan-id">{t.id}</span>
                            <span className="plan-task-title">{t.title}</span>
                            <span className="plan-task-status">{t.status.replace("_", " ")}</span>
                          </li>
                        ))}
                      </ul>
                    )}
                  </div>
                ))}
              </div>
            )}

            {plan.decisions.length > 0 && (
              <div className="plan-section">
                <div className="plan-section-head">
                  <span>Decisions ({plan.decisions.length})</span>
                </div>
                <ul className="plan-decisions">
                  {plan.decisions.map((d) => (
                    <li key={d.id} className={d.status === "revoked" ? "revoked" : ""}>
                      <span className="plan-id">{d.id}</span> {d.text}
                    </li>
                  ))}
                </ul>
              </div>
            )}
          </div>
        )}
      </div>
    </section>
  );
}
