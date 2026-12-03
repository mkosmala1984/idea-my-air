import React, { useEffect, useState } from "react";
import { fetchBranches, startNewSession } from "../api";
import type { RemoteState } from "../types";

interface Props {
  state: RemoteState;
  onClose: () => void;
  onStarted: (sessionId: string) => void;
}

export function NewSessionSheet({ state, onClose, onStarted }: Props) {
  const [projectDir, setProjectDir] = useState(state.projects[0]?.path ?? "");
  const [preset, setPreset] = useState("");
  const [folderId, setFolderId] = useState("");
  const [profile, setProfile] = useState("default");
  const [worktree, setWorktree] = useState(false);
  const [branches, setBranches] = useState<string[]>([]);
  const [baseBranch, setBaseBranch] = useState("");
  const [prompt, setPrompt] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!worktree || !projectDir) return;
    let cancelled = false;
    fetchBranches(projectDir)
      .then((res) => {
        if (cancelled) return;
        setBranches(res.branches);
        setBaseBranch(res.current ?? res.branches[0] ?? "");
      })
      .catch((e) => {
        if (!cancelled) setError(e instanceof Error ? e.message : "Failed to load branches");
      });
    return () => {
      cancelled = true;
    };
  }, [worktree, projectDir]);

  const onSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!projectDir || busy) return;
    setBusy(true);
    setError(null);
    try {
      const res = await startNewSession({
        projectDir,
        folderId: folderId || null,
        preset: preset || null,
        prompt: prompt.trim() || null,
        worktree,
        baseBranch: worktree ? baseBranch : null,
        profile: profile === "default" ? null : profile,
      });
      onStarted(res.sessionId ?? "");
    } catch (err) {
      setError(err instanceof Error ? err.message : "Failed to start session");
      setBusy(false);
    }
  };

  return (
    <div className="sheet-backdrop" onClick={onClose}>
      <div className="sheet-card" onClick={(e) => e.stopPropagation()}>
        <div className="sheet-header">
          <h2>New Claude Session</h2>
          <button type="button" className="icon-btn" onClick={onClose}>
            ✕
          </button>
        </div>
        <form onSubmit={onSubmit} className="sheet-form">
          <label className="field">
            <span>Project</span>
            <select className="text-input" value={projectDir} onChange={(e) => setProjectDir(e.target.value)} required>
              {state.projects.map((p) => (
                <option key={p.path} value={p.path}>
                  {p.name}
                </option>
              ))}
            </select>
          </label>

          {state.presets.length > 0 && (
            <label className="field">
              <span>Configuration (optional)</span>
              <select className="text-input" value={preset} onChange={(e) => setPreset(e.target.value)}>
                <option value="">None</option>
                {state.presets.map((p) => (
                  <option key={p.name} value={p.name}>
                    {p.name}
                  </option>
                ))}
              </select>
            </label>
          )}

          {state.folders.length > 0 && (
            <label className="field">
              <span>Folder (optional)</span>
              <select className="text-input" value={folderId} onChange={(e) => setFolderId(e.target.value)}>
                <option value="">Unfiled</option>
                {state.folders.map((f) => (
                  <option key={f.id} value={f.id}>
                    {f.name}
                  </option>
                ))}
              </select>
            </label>
          )}

          {state.profiles.length > 1 && (
            <label className="field">
              <span>Profile</span>
              <select className="text-input" value={profile} onChange={(e) => setProfile(e.target.value)}>
                {state.profiles.map((p) => (
                  <option key={p} value={p}>
                    {p}
                  </option>
                ))}
              </select>
            </label>
          )}

          <label className="checkbox-row">
            <input type="checkbox" checked={worktree} onChange={(e) => setWorktree(e.target.checked)} />
            <span>Start in a new git worktree</span>
          </label>

          {worktree && (
            <label className="field">
              <span>Base branch</span>
              <select className="text-input" value={baseBranch} onChange={(e) => setBaseBranch(e.target.value)} required>
                {branches.map((b) => (
                  <option key={b} value={b}>
                    {b}
                  </option>
                ))}
              </select>
            </label>
          )}

          <label className="field">
            <span>First prompt (optional)</span>
            <textarea
              className="text-input"
              rows={4}
              placeholder="What should Claude work on?"
              value={prompt}
              onChange={(e) => setPrompt(e.target.value)}
            />
          </label>

          {error && <div className="error-banner">{error}</div>}

          <div className="sheet-actions">
            <button type="button" className="chip-btn" onClick={onClose} disabled={busy}>
              Cancel
            </button>
            <button type="submit" className="primary-btn" disabled={busy || !projectDir}>
              {busy ? "Starting…" : "Start in IDE"}
            </button>
          </div>
        </form>
      </div>
    </div>
  );
}
