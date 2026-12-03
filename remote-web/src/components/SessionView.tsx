import React, { useCallback, useEffect, useRef, useState } from "react";
import {
  fetchMessages,
  fetchScreen,
  markSessionSeen,
  openSessionInIde,
  replyToSession,
  sendSessionKey,
  settleSession,
} from "../api";
import { Markdown } from "../markdown";
import type { FeedTurn, RemoteSession, ScreenSnapshotResponse } from "../types";

interface Props {
  session: RemoteSession;
  refreshTick: number;
  onBack: () => void;
  onActionDone: () => void;
}

const TUI_KEYS: Array<{ label: string; key: string; accent?: string }> = [
  { label: "1", key: "1", accent: "allow" },
  { label: "2", key: "2" },
  { label: "3", key: "3" },
  { label: "↑", key: "up" },
  { label: "↓", key: "down" },
  { label: "Enter", key: "enter", accent: "primary" },
  { label: "Esc", key: "esc", accent: "warn" },
  { label: "Ctrl+C", key: "ctrl_c", accent: "danger" },
];

export function SessionView({ session, refreshTick, onBack, onActionDone }: Props) {
  const [turns, setTurns] = useState<FeedTurn[]>([]);
  const [pendingPrompt, setPendingPrompt] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [replyText, setReplyText] = useState("");
  const [sending, setSending] = useState(false);
  const [banner, setBanner] = useState<string | null>(null);
  const [showTui, setShowTui] = useState(session.status === "NEEDS_INPUT");
  const [screen, setScreen] = useState<ScreenSnapshotResponse | null>(null);
  const [expandedTools, setExpandedTools] = useState<Record<number, boolean>>({});
  const bottomRef = useRef<HTMLDivElement | null>(null);
  const prevTurnCount = useRef(0);

  const loadMessages = useCallback(async () => {
    try {
      const feed = await fetchMessages(session.id, 0);
      setTurns(feed.turns);
      setPendingPrompt(feed.pendingPrompt);
      setLoading(false);
    } catch (e) {
      setBanner(e instanceof Error ? e.message : "Failed to load transcript");
      setLoading(false);
    }
  }, [session.id]);

  // Reset when switching sessions
  useEffect(() => {
    setTurns([]);
    setPendingPrompt(null);
    setLoading(true);
    setBanner(null);
    setScreen(null);
    setExpandedTools({});
    setShowTui(session.status === "NEEDS_INPUT");
    prevTurnCount.current = 0;
    void loadMessages();
    if (session.unread) {
      void markSessionSeen(session.id).then(onActionDone).catch(() => {});
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [session.id]);

  // Auto-open TUI drawer when session transitions into NEEDS_INPUT
  useEffect(() => {
    if (session.status === "NEEDS_INPUT") {
      setShowTui(true);
    }
  }, [session.status]);

  // Refresh transcript whenever SSE fires
  useEffect(() => {
    void loadMessages();
  }, [refreshTick, loadMessages]);

  // Poll transcript while working
  useEffect(() => {
    if (session.status !== "WORKING" && !pendingPrompt) return;
    const id = window.setInterval(() => {
      void loadMessages();
    }, 2500);
    return () => window.clearInterval(id);
  }, [session.status, pendingPrompt, loadMessages]);

  // Poll TUI terminal screen while drawer is visible
  useEffect(() => {
    if (!showTui) return;
    let cancelled = false;
    const poll = async () => {
      try {
        const snap = await fetchScreen(session.id);
        if (!cancelled) setScreen(snap);
      } catch {
        // ignore transient poll errors
      }
    };
    void poll();
    const id = window.setInterval(() => void poll(), 1500);
    return () => {
      cancelled = true;
      window.clearInterval(id);
    };
  }, [showTui, session.id]);

  // Scroll to bottom when new turns arrive
  useEffect(() => {
    const count = turns.length + (pendingPrompt ? 1 : 0);
    if (count > prevTurnCount.current) {
      bottomRef.current?.scrollIntoView({ behavior: "smooth" });
    }
    prevTurnCount.current = count;
  }, [turns.length, pendingPrompt]);

  const onSend = async () => {
    const text = replyText.trim();
    if (!text || sending) return;
    setSending(true);
    setBanner(null);
    try {
      await replyToSession(session.id, text);
      setReplyText("");
      setPendingPrompt(text);
      onActionDone();
      window.setTimeout(() => void loadMessages(), 800);
    } catch (e) {
      setBanner(e instanceof Error ? e.message : "Failed to send reply");
    } finally {
      setSending(false);
    }
  };

  const onKey = async (key: string) => {
    setBanner(null);
    try {
      await sendSessionKey(session.id, key);
      window.setTimeout(async () => {
        try {
          setScreen(await fetchScreen(session.id));
        } catch {
          // ignore
        }
        onActionDone();
      }, 300);
    } catch (e) {
      setBanner(e instanceof Error ? e.message : "Failed to send key");
    }
  };

  const onOpenInIde = async () => {
    setBanner(null);
    try {
      await openSessionInIde(session.id);
      setBanner("Opened in IntelliJ IDEA");
      window.setTimeout(() => setBanner(null), 2000);
      onActionDone();
    } catch (e) {
      setBanner(e instanceof Error ? e.message : "Failed to open in IDE");
    }
  };

  const onSettle = async () => {
    setBanner(null);
    try {
      await settleSession(session.id);
      onActionDone();
    } catch (e) {
      setBanner(e instanceof Error ? e.message : "Failed to settle session");
    }
  };

  return (
    <main className="chat-pane">
      <header className="chat-header">
        <button type="button" className="icon-btn mobile-only" onClick={onBack} aria-label="Back to list">
          ←
        </button>
        <div className="chat-title-wrap">
          <div className="chat-title">{session.title}</div>
          <div className="chat-subtitle">
            <span>{session.projectName}</span>
            {session.branch && <span>· {session.branch}</span>}
            <span className={`status-pill status-${session.status.toLowerCase()}`}>{session.status}</span>
          </div>
        </div>
        <div className="chat-actions">
          <button
            type="button"
            className={`chip-btn ${showTui ? "active" : ""}`}
            onClick={() => setShowTui((v) => !v)}
            title="Toggle terminal screen & keys"
          >
            TUI
          </button>
          <button type="button" className="chip-btn" onClick={onOpenInIde}>
            IDE
          </button>
          <button type="button" className="chip-btn" onClick={onSettle} title="Close and settle">
            ✓
          </button>
        </div>
      </header>

      {session.runningOutside && (
        <div className="warn-banner">
          This session is running outside My Air (read-only from remote).
        </div>
      )}
      {banner && <div className="info-banner">{banner}</div>}

      <div className="chat-scroll">
        {loading ? (
          <div className="empty-state">Loading conversation…</div>
        ) : turns.length === 0 && !pendingPrompt ? (
          <div className="empty-state">No messages yet. Send a prompt below to start.</div>
        ) : (
          <>
            {turns.map((turn) => (
              <div key={turn.index} className="turn">
                {turn.prompt && (
                  <div className="msg-user">
                    <div className="msg-bubble user">{turn.prompt}</div>
                  </div>
                )}
                {turn.tools.length > 0 && (
                  <div className="tools-box">
                    <button
                      type="button"
                      className="tools-toggle"
                      onClick={() => setExpandedTools((prev) => ({ ...prev, [turn.index]: !prev[turn.index] }))}
                    >
                      {expandedTools[turn.index] ? "▾" : "▸"} {turn.tools.length} tool{" "}
                      {turn.tools.length === 1 ? "call" : "calls"}
                      {turn.tools.some((t) => t.isError) && <span className="tool-err-badge">error</span>}
                    </button>
                    {expandedTools[turn.index] && (
                      <ul className="tools-list">
                        {turn.tools.map((t) => (
                          <li key={t.id} className={t.isError ? "tool-err" : ""}>
                            <span className="tool-name">{t.name}</span>
                            {t.summary && <span className="tool-summary">{t.summary}</span>}
                          </li>
                        ))}
                      </ul>
                    )}
                  </div>
                )}
                {turn.blocks.length > 0 && (
                  <div className="msg-assistant">
                    <Markdown text={turn.blocks.join("\n\n")} />
                  </div>
                )}
              </div>
            ))}
            {pendingPrompt && (
              <div className="turn">
                <div className="msg-user">
                  <div className="msg-bubble user">{pendingPrompt}</div>
                </div>
                <div className="thinking-pill">Claude is working…</div>
              </div>
            )}
          </>
        )}
        <div ref={bottomRef} />
      </div>

      {showTui && (
        <section className="tui-drawer">
          <div className="tui-screen">
            {screen?.available ? (
              <pre>{screen.lines.length ? screen.lines.join("\n") : "(empty terminal screen)"}</pre>
            ) : (
              <div className="tui-unavailable">
                {screen?.reason ?? "Open this session in IDE to view live terminal prompt."}
              </div>
            )}
          </div>
          <div className="tui-keys">
            {TUI_KEYS.map((item) => (
              <button
                key={item.key}
                type="button"
                className={`key-btn ${item.accent ?? ""}`}
                onClick={() => void onKey(item.key)}
                disabled={session.runningOutside}
              >
                {item.label}
              </button>
            ))}
          </div>
        </section>
      )}

      <footer className="composer">
        <textarea
          className="composer-input"
          rows={1}
          placeholder={
            session.runningOutside
              ? "Running outside My Air…"
              : session.openInIde
                ? "Reply to Claude…"
                : "Send reply (opens tab in IDE)…"
          }
          value={replyText}
          onChange={(e) => setReplyText(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === "Enter" && (e.ctrlKey || e.metaKey)) {
              e.preventDefault();
              void onSend();
            }
          }}
          disabled={sending || session.runningOutside}
        />
        <button
          type="button"
          className="send-btn"
          onClick={() => void onSend()}
          disabled={sending || !replyText.trim() || session.runningOutside}
        >
          {sending ? "…" : "Send"}
        </button>
      </footer>
    </main>
  );
}
