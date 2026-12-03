import React, { useCallback, useEffect, useMemo, useState } from "react";
import { ApiError, checkAuth, connectEvents, fetchState } from "./api";
import { NewSessionSheet } from "./components/NewSessionSheet";
import { PairingView } from "./components/PairingView";
import { SessionList } from "./components/SessionList";
import { SessionView } from "./components/SessionView";
import type { RemoteState } from "./types";

function readPairTokenFromHash(): string | null {
  const hash = window.location.hash.replace(/^#/, "");
  if (!hash) return null;
  const params = new URLSearchParams(hash);
  return params.get("pair");
}

const THEME_KEY = "myair-remote-theme";

function readInitialTheme(): "light" | "dark" {
  const saved = window.localStorage.getItem(THEME_KEY);
  if (saved === "light" || saved === "dark") return saved;
  return window.matchMedia?.("(prefers-color-scheme: light)").matches ? "light" : "dark";
}

export function App() {
  const [theme, setTheme] = useState<"light" | "dark">(() => readInitialTheme());
  const [authState, setAuthState] = useState<"checking" | "unauth" | "auth">("checking");
  const [initialPairToken] = useState<string | null>(() => readPairTokenFromHash());
  const [state, setState] = useState<RemoteState | null>(null);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [connected, setConnected] = useState(false);
  const [refreshTick, setRefreshTick] = useState(0);
  const [showNewSheet, setShowNewSheet] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);

  useEffect(() => {
    document.documentElement.dataset.theme = theme;
    const meta = document.querySelector('meta[name="theme-color"]');
    if (meta) meta.setAttribute("content", theme === "light" ? "#f4f6fa" : "#0f1117");
  }, [theme]);

  const toggleTheme = useCallback(() => {
    setTheme((prev) => {
      const next = prev === "dark" ? "light" : "dark";
      window.localStorage.setItem(THEME_KEY, next);
      return next;
    });
  }, []);

  const loadState = useCallback(async () => {
    try {
      const next = await fetchState();
      setState(next);
      setLoadError(null);
      setRefreshTick((t) => t + 1);
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) {
        setAuthState("unauth");
        return;
      }
      setLoadError(e instanceof Error ? e.message : "Failed to load state");
    }
  }, []);

  useEffect(() => {
    if (initialPairToken) {
      setAuthState("unauth");
      return;
    }
    checkAuth()
      .then((ok) => setAuthState(ok ? "auth" : "unauth"))
      .catch(() => setAuthState("unauth"));
  }, [initialPairToken]);

  useEffect(() => {
    if (authState !== "auth") return;
    void loadState();
    const disconnect = connectEvents(
      () => void loadState(),
      (isUp) => setConnected(isUp),
    );
    const fallbackPoll = window.setInterval(() => {
      if (!document.hidden) void loadState();
    }, 15000);
    return () => {
      disconnect();
      window.clearInterval(fallbackPoll);
    };
  }, [authState, loadState]);

  const selectedSession = useMemo(
    () => state?.sessions.find((s) => s.id === selectedId) ?? null,
    [state, selectedId],
  );

  if (authState === "checking") {
    return <div className="loading-screen">Connecting to My Air…</div>;
  }

  if (authState === "unauth") {
    return <PairingView initialToken={initialPairToken} onPaired={() => setAuthState("auth")} />;
  }

  if (!state) {
    return (
      <div className="loading-screen">
        <div>{loadError ?? "Loading sessions…"}</div>
        {loadError && (
          <button type="button" className="primary-btn" onClick={() => void loadState()}>
            Retry
          </button>
        )}
      </div>
    );
  }

  return (
    <div className={`app-shell ${selectedSession ? "has-selection" : ""}`}>
      <SessionList
        state={state}
        selectedId={selectedId}
        connected={connected}
        theme={theme}
        onToggleTheme={toggleTheme}
        onSelect={(id) => setSelectedId(id)}
        onNewSession={() => setShowNewSheet(true)}
        onRefresh={() => void loadState()}
      />

      {selectedSession ? (
        <SessionView
          session={selectedSession}
          refreshTick={refreshTick}
          onBack={() => setSelectedId(null)}
          onActionDone={() => void loadState()}
        />
      ) : (
        <main className="chat-pane placeholder-pane">
          <div className="empty-state">
            Select a session on the left, or tap <strong>+</strong> to start a new Claude Code session in IntelliJ.
          </div>
        </main>
      )}

      {showNewSheet && (
        <NewSessionSheet
          state={state}
          onClose={() => setShowNewSheet(false)}
          onStarted={(newId) => {
            setShowNewSheet(false);
            if (newId) setSelectedId(newId);
            void loadState();
          }}
        />
      )}
    </div>
  );
}
