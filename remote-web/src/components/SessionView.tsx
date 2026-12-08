import React, { useCallback, useEffect, useRef, useState } from "react";
import {
  fetchMessages,
  fetchScreen,
  markSessionSeen,
  openSessionInIde,
  replyToSession,
  sendSessionKey,
  setSessionPinned,
  settleSession,
  uploadImage,
} from "../api";
import { Markdown } from "../markdown";
import type { FeedTurn, RemoteFolder, RemoteSession, ScreenSnapshotResponse } from "../types";
import { ChangesDrawer } from "./ChangesDrawer";
import { PlanDrawer } from "./PlanDrawer";

interface Props {
  session: RemoteSession;
  folder: RemoteFolder | null;
  refreshTick: number;
  fontSize: number;
  onStepFontSize: (delta: number) => void;
  onBack: () => void;
  onActionDone: () => void;
}

type DrawerMode = "none" | "tui" | "diff" | "plan";

const TUI_KEYS: Array<{ label: string; key: string; accent?: string }> = [
  { label: "1", key: "1", accent: "allow" },
  { label: "2", key: "2" },
  { label: "3", key: "3" },
  { label: "↑", key: "up" },
  { label: "↓", key: "down" },
  { label: "Enter", key: "enter", accent: "primary" },
  { label: "Shift+Tab", key: "shift_tab" },
  { label: "Esc", key: "esc", accent: "warn" },
  { label: "Ctrl+C", key: "ctrl_c", accent: "danger" },
];

const QUICK_PROMPTS: Array<{ label: string; text: string }> = [
  { label: "/compact", text: "/compact" },
  { label: "/clear", text: "/clear" },
  { label: "Continue", text: "Continue" },
  { label: "Run tests", text: "Run the tests and fix any failures." },
  { label: "Commit", text: "Review the changes and commit them with a clear message." },
];

function draftKey(sessionId: string): string {
  return `myair-remote-draft:${sessionId}`;
}

function readDraft(sessionId: string): string {
  try {
    return window.localStorage.getItem(draftKey(sessionId)) ?? "";
  } catch {
    return "";
  }
}

function writeDraft(sessionId: string, text: string): void {
  try {
    if (text) window.localStorage.setItem(draftKey(sessionId), text);
    else window.localStorage.removeItem(draftKey(sessionId));
  } catch {
    // ignore storage quota errors
  }
}

export function SessionView({ session, folder, refreshTick, fontSize, onStepFontSize, onBack, onActionDone }: Props) {
  const [turns, setTurns] = useState<FeedTurn[]>([]);
  const [pendingPrompt, setPendingPrompt] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [replyText, setReplyText] = useState(() => readDraft(session.id));
  const [sending, setSending] = useState(false);
  const [uploading, setUploading] = useState(false);
  const [banner, setBanner] = useState<string | null>(null);
  const [drawer, setDrawer] = useState<DrawerMode>(session.status === "NEEDS_INPUT" ? "tui" : "none");
  const [screen, setScreen] = useState<ScreenSnapshotResponse | null>(null);
  const [expandedTools, setExpandedTools] = useState<Record<number, boolean>>({});
  const [bgExpanded, setBgExpanded] = useState(false);
  const bottomRef = useRef<HTMLDivElement | null>(null);
  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const textareaRef = useRef<HTMLTextAreaElement | null>(null);
  const prevTurnCount = useRef(0);
  const showTui = drawer === "tui";
  const bgTasks = session.backgroundTasks ?? [];
  const runningBgCount = bgTasks.filter((t) => t.status === "RUNNING").length;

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
    setBgExpanded(false);
    setReplyText(readDraft(session.id));
    setDrawer(session.status === "NEEDS_INPUT" ? "tui" : "none");
    prevTurnCount.current = 0;
    void loadMessages();
    if (session.unread) {
      void markSessionSeen(session.id).then(onActionDone).catch(() => {});
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [session.id]);

  // Persist draft per session and auto-grow composer textarea
  useEffect(() => {
    writeDraft(session.id, replyText);
    const el = textareaRef.current;
    if (!el) return;
    el.style.height = "auto";
    el.style.height = `${Math.min(el.scrollHeight, 160)}px`;
  }, [session.id, replyText, fontSize]);

  // Auto-open TUI drawer when session transitions into NEEDS_INPUT
  useEffect(() => {
    if (session.status === "NEEDS_INPUT") {
      setDrawer("tui");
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

  const onTogglePin = async () => {
    setBanner(null);
    try {
      await setSessionPinned(session.id, !session.pinned);
      onActionDone();
    } catch (e) {
      setBanner(e instanceof Error ? e.message : "Failed to update pin");
    }
  };

  const applyQuickPrompt = (text: string) => {
    setReplyText(text);
    window.setTimeout(() => textareaRef.current?.focus(), 0);
  };

  const handleImageFile = async (file: File) => {
    if (uploading || session.runningOutside) return;
    setUploading(true);
    setBanner(null);
    try {
      const res = await uploadImage(file);
      setReplyText((prev) => {
        const sep = prev.length > 0 && !/\s$/.test(prev) ? " " : "";
        return `${prev}${sep}${res.mention} `;
      });
    } catch (e) {
      setBanner(e instanceof Error ? e.message : "Failed to upload image");
    } finally {
      setUploading(false);
    }
  };

  const toggleDrawer = (target: DrawerMode) => {
    setDrawer((cur) => (cur === target ? "none" : target));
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
            {session.contextPercent != null && (
              <span
                className={`ctx-pill ctx-${(session.contextLevel ?? "NORMAL").toLowerCase()}`}
                title={[
                  session.contextTokens != null && session.contextWindow != null
                    ? `Context: ${Math.round(session.contextTokens / 1000)}k / ${Math.round(session.contextWindow / 1000)}k (${session.contextPercent}%)`
                    : `Context: ${session.contextPercent}%`,
                  session.cacheHitPercent != null ? `Cache hit: ${session.cacheHitPercent}%` : null,
                  session.estimatedCostUsd != null ? `Est. ~$${session.estimatedCostUsd.toFixed(2)}` : null,
                ]
                  .filter(Boolean)
                  .join(" · ")}
              >
                {session.contextLevel === "CRITICAL" ? `⚠ ${session.contextPercent}% ctx` : `${session.contextPercent}% ctx`}
              </span>
            )}
          </div>
        </div>
        <div className="chat-actions">
          <span className="font-ctl" aria-label="Font size">
            <button type="button" onClick={() => onStepFontSize(-1)} disabled={fontSize <= 13} title="Smaller font">
              A-
            </button>
            <button type="button" onClick={() => onStepFontSize(1)} disabled={fontSize >= 24} title="Larger font">
              A+
            </button>
          </span>
          <button
            type="button"
            className={`chip-btn ${drawer === "diff" ? "active" : ""}`}
            onClick={() => toggleDrawer("diff")}
            title="View git changes & diff"
          >
            Diff
          </button>
          {folder?.hasPlan && (
            <button
              type="button"
              className={`chip-btn ${drawer === "plan" ? "active" : ""}`}
              onClick={() => toggleDrawer("plan")}
              title="View folder plan & questions"
            >
              Plan{folder.openQuestions ? ` (${folder.openQuestions})` : ""}
            </button>
          )}
          <button
            type="button"
            className={`chip-btn ${showTui ? "active" : ""}`}
            onClick={() => toggleDrawer("tui")}
            title="Toggle terminal screen & keys"
          >
            TUI
          </button>
          <button
            type="button"
            className={`chip-btn ${session.pinned ? "active" : ""}`}
            onClick={() => void onTogglePin()}
            title={session.pinned ? "Unpin session" : "Pin session"}
            aria-label={session.pinned ? "Unpin session" : "Pin session"}
          >
            {session.pinned ? "★" : "☆"}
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

      {bgTasks.length > 0 && (
        <div className="bg-bar">
          <button
            type="button"
            className="bg-bar-toggle"
            onClick={() => setBgExpanded((v) => !v)}
          >
            <span className={`bg-dot ${runningBgCount > 0 ? "running" : "done"}`} />
            <span>
              {runningBgCount > 0
                ? `${runningBgCount} background task${runningBgCount === 1 ? "" : "s"} running`
                : `${bgTasks.length} background task${bgTasks.length === 1 ? "" : "s"}`}
              {runningBgCount > 0 && bgTasks.length > runningBgCount ? ` (${bgTasks.length} total)` : ""}
            </span>
            <span className="bg-chevron">{bgExpanded ? "▾" : "▸"}</span>
          </button>
          {bgExpanded && (
            <ul className="bg-task-list">
              {bgTasks.map((t) => (
                <li key={t.id} className={`bg-task-item bg-status-${t.status.toLowerCase()}`}>
                  <span className="bg-kind">{t.kind}</span>
                  <div className="bg-task-main">
                    <div className="bg-task-desc">{t.description}</div>
                    {t.summary && <div className="bg-task-summary">{t.summary}</div>}
                  </div>
                  <span className="bg-task-status">{t.status.toLowerCase()}</span>
                </li>
              ))}
            </ul>
          )}
        </div>
      )}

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

      {drawer === "diff" && (
        <ChangesDrawer sessionId={session.id} refreshTick={refreshTick} onClose={() => setDrawer("none")} />
      )}

      {drawer === "plan" && folder?.hasPlan && (
        <PlanDrawer
          folderId={folder.id}
          sessionId={session.id}
          refreshTick={refreshTick}
          onClose={() => setDrawer("none")}
          onAnswered={onActionDone}
        />
      )}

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

      {!session.runningOutside && (
        <div className="quick-bar" aria-label="Quick actions">
          <button
            type="button"
            className="quick-chip accent"
            onClick={() => void onKey("shift_tab")}
            disabled={!session.openInIde}
            title="Send Shift+Tab to cycle Claude mode"
          >
            Mode (⇧Tab)
          </button>
          {QUICK_PROMPTS.map((q) => (
            <button
              key={q.label}
              type="button"
              className="quick-chip"
              onClick={() => applyQuickPrompt(q.text)}
            >
              {q.label}
            </button>
          ))}
        </div>
      )}

      <footer className="composer">
        <input
          ref={fileInputRef}
          type="file"
          accept="image/png,image/jpeg,image/webp,image/gif"
          style={{ display: "none" }}
          onChange={(e) => {
            const file = e.target.files?.[0];
            e.target.value = "";
            if (file) void handleImageFile(file);
          }}
        />
        <button
          type="button"
          className="icon-btn attach-btn"
          onClick={() => fileInputRef.current?.click()}
          disabled={uploading || sending || session.runningOutside}
          title="Attach image from phone"
          aria-label="Attach image"
        >
          {uploading ? "…" : "📷"}
        </button>
        <textarea
          ref={textareaRef}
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
          onPaste={(e) => {
            const items = e.clipboardData?.items;
            if (!items) return;
            for (const item of Array.from(items)) {
              if (item.type.startsWith("image/")) {
                const file = item.getAsFile();
                if (file) {
                  e.preventDefault();
                  void handleImageFile(file);
                  return;
                }
              }
            }
          }}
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
