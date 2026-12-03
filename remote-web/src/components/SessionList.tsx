import React, { useMemo, useState } from "react";
import type { RemoteSession, RemoteState } from "../types";

interface Props {
  state: RemoteState;
  selectedId: string | null;
  connected: boolean;
  theme: "light" | "dark";
  onToggleTheme: () => void;
  onSelect: (id: string) => void;
  onNewSession: () => void;
  onRefresh: () => void;
}

type Tab = "attention" | "all";

function formatRelative(epochMs: number): string {
  if (!epochMs) return "";
  const diffSec = Math.max(0, Math.floor((Date.now() - epochMs) / 1000));
  if (diffSec < 60) return "now";
  if (diffSec < 3600) return `${Math.floor(diffSec / 60)}m`;
  if (diffSec < 86400) return `${Math.floor(diffSec / 3600)}h`;
  return `${Math.floor(diffSec / 86400)}d`;
}

function statusClass(s: RemoteSession): string {
  if (s.status === "NEEDS_INPUT") return "dot-needs";
  if (s.status === "WORKING") return "dot-working";
  if (s.unread) return "dot-unread";
  if (s.status === "IDLE") return "dot-idle";
  return "dot-offline";
}

function SessionRow({
  session,
  selected,
  onClick,
}: {
  session: RemoteSession;
  selected: boolean;
  onClick: () => void;
}) {
  const needsAttention = session.status === "NEEDS_INPUT" || session.unread;
  return (
    <button
      type="button"
      className={`session-row ${selected ? "selected" : ""} ${needsAttention ? "attention" : ""}`}
      onClick={onClick}
    >
      <div className="session-row-top">
        <span className={`status-dot ${statusClass(session)}`} />
        <span className="session-title">{session.title}</span>
        <span className="session-time">{formatRelative(session.lastMessageEpochMs)}</span>
      </div>
      <div className="session-row-meta">
        <span className="meta-pill">{session.projectName}</span>
        {session.branch && <span className="meta-branch">{session.branch}</span>}
        {session.profile !== "default" && <span className="meta-pill">{session.profile}</span>}
        {session.openInIde && <span className="meta-open">IDE</span>}
      </div>
      {(session.briefGoal || session.briefCurrentTask) && (
        <div className="session-brief">{session.briefCurrentTask ?? session.briefGoal}</div>
      )}
    </button>
  );
}

export function SessionList({
  state,
  selectedId,
  connected,
  theme,
  onToggleTheme,
  onSelect,
  onNewSession,
  onRefresh,
}: Props) {
  const [tab, setTab] = useState<Tab>("attention");
  const [query, setQuery] = useState("");
  const [showSettled, setShowSettled] = useState(false);

  const filtered = useMemo(() => {
    const words = query.trim().toLowerCase().split(/\s+/).filter(Boolean);
    return state.sessions.filter((s) => {
      if (!showSettled && s.settled && !words.length) return false;
      if (!words.length) return true;
      const haystack = `${s.title} ${s.projectName} ${s.branch ?? ""} ${s.briefGoal ?? ""} ${s.cwd}`.toLowerCase();
      return words.every((w) => haystack.includes(w));
    });
  }, [state.sessions, query, showSettled]);

  const groups = useMemo(() => {
    if (tab === "all") {
      return [{ label: `Sessions (${filtered.length})`, items: filtered }];
    }
    const needsInput = filtered.filter((s) => s.status === "NEEDS_INPUT");
    const unread = filtered.filter((s) => s.status !== "NEEDS_INPUT" && s.unread);
    const working = filtered.filter((s) => s.status === "WORKING");
    const used = new Set([...needsInput, ...unread, ...working].map((s) => s.id));
    const recent = filtered.filter((s) => !used.has(s.id)).slice(0, 15);
    return [
      { label: `Needs Input (${needsInput.length})`, items: needsInput },
      { label: `Unread (${unread.length})`, items: unread },
      { label: `Working (${working.length})`, items: working },
      { label: "Recent", items: recent },
    ].filter((g) => g.items.length > 0);
  }, [filtered, tab]);

  return (
    <aside className="list-pane">
      <header className="list-header">
        <div className="brand-row">
          <div className="brand-title">
            <span className={`conn-dot ${connected ? "online" : "offline"}`} />
            My Air
          </div>
          <div className="counts-bar">
            {state.counts.needsInput > 0 && <span className="badge badge-needs">{state.counts.needsInput} input</span>}
            {state.counts.unread > 0 && <span className="badge badge-unread">{state.counts.unread} unread</span>}
            {state.counts.working > 0 && <span className="badge badge-working">{state.counts.working} active</span>}
            <button
              type="button"
              className="icon-btn"
              onClick={onToggleTheme}
              title={theme === "dark" ? "Switch to light theme" : "Switch to dark theme"}
              aria-label="Toggle theme"
            >
              {theme === "dark" ? "☀" : "☾"}
            </button>
            <button type="button" className="icon-btn" onClick={onRefresh} title="Refresh">
              ↻
            </button>
          </div>
        </div>

        <div className="search-row">
          <input
            type="search"
            className="text-input compact"
            placeholder="Search sessions, projects, branches…"
            value={query}
            onChange={(e) => setQuery(e.target.value)}
          />
        </div>

        <div className="tabs-row">
          <button
            type="button"
            className={`tab-btn ${tab === "attention" ? "active" : ""}`}
            onClick={() => setTab("attention")}
          >
            Attention
          </button>
          <button type="button" className={`tab-btn ${tab === "all" ? "active" : ""}`} onClick={() => setTab("all")}>
            All ({filtered.length})
          </button>
          <label className="settled-toggle">
            <input type="checkbox" checked={showSettled} onChange={(e) => setShowSettled(e.target.checked)} />
            Settled
          </label>
        </div>
      </header>

      <div className="list-scroll">
        {groups.length === 0 ? (
          <div className="empty-state">No matching sessions.</div>
        ) : (
          groups.map((group) => (
            <section key={group.label} className="session-group">
              <div className="group-label">{group.label}</div>
              {group.items.map((s) => (
                <SessionRow key={s.id} session={s} selected={s.id === selectedId} onClick={() => onSelect(s.id)} />
              ))}
            </section>
          ))
        )}
      </div>

      <button type="button" className="fab" onClick={onNewSession} aria-label="New Claude session">
        +
      </button>
    </aside>
  );
}
