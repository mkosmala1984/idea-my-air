import React, { useCallback, useEffect, useState } from "react";
import { fetchGitDiff, fetchGitStatus } from "../api";
import type { RemoteGitDiffResponse, RemoteGitFile, RemoteGitStatusResponse } from "../types";

interface Props {
  sessionId: string;
  refreshTick: number;
  onClose: () => void;
}

function kindBadge(kind: string): { label: string; cls: string } {
  switch (kind) {
    case "ADDED":
      return { label: "A", cls: "git-kind-a" };
    case "DELETED":
      return { label: "D", cls: "git-kind-d" };
    case "UNTRACKED":
      return { label: "?", cls: "git-kind-u" };
    default:
      return { label: "M", cls: "git-kind-m" };
  }
}

function DiffLines({ diff }: { diff: string }) {
  if (!diff.trim()) {
    return <div className="drawer-empty">No textual diff available.</div>;
  }
  const lines = diff.split("\n");
  return (
    <pre className="diff-code">
      {lines.map((line, i) => {
        let cls = "diff-ctx";
        if (line.startsWith("+++") || line.startsWith("---")) cls = "diff-hdr";
        else if (line.startsWith("@@")) cls = "diff-hunk";
        else if (line.startsWith("+")) cls = "diff-add";
        else if (line.startsWith("-")) cls = "diff-del";
        return (
          <div key={i} className={cls}>
            {line || " "}
          </div>
        );
      })}
    </pre>
  );
}

export function ChangesDrawer({ sessionId, refreshTick, onClose }: Props) {
  const [status, setStatus] = useState<RemoteGitStatusResponse | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [scope, setScope] = useState<"branch" | "uncommitted">("branch");
  const [openPath, setOpenPath] = useState<string | null>(null);
  const [diffs, setDiffs] = useState<Record<string, RemoteGitDiffResponse>>({});
  const [loadingDiff, setLoadingDiff] = useState<string | null>(null);

  const load = useCallback(async () => {
    try {
      const next = await fetchGitStatus(sessionId);
      setStatus(next);
      setError(null);
    } catch (e) {
      setError(e instanceof Error ? e.message : "Failed to load git status");
    } finally {
      setLoading(false);
    }
  }, [sessionId]);

  useEffect(() => {
    setLoading(true);
    setOpenPath(null);
    setDiffs({});
    void load();
  }, [sessionId, load]);

  useEffect(() => {
    void load();
  }, [refreshTick, load]);

  const toggleFile = async (file: RemoteGitFile) => {
    if (openPath === file.path) {
      setOpenPath(null);
      return;
    }
    setOpenPath(file.path);
    const cacheKey = `${scope}:${file.path}`;
    if (diffs[cacheKey]) return;
    setLoadingDiff(file.path);
    try {
      const res = await fetchGitDiff(sessionId, file.path, scope);
      setDiffs((prev) => ({ ...prev, [cacheKey]: res }));
    } catch (e) {
      setError(e instanceof Error ? e.message : "Failed to load diff");
    } finally {
      setLoadingDiff(null);
    }
  };

  const visibleFiles =
    status?.files.filter((f) => (scope === "uncommitted" ? f.stage === "UNCOMMITTED" : true)) ?? [];

  return (
    <section className="remote-drawer">
      <div className="drawer-header">
        <div className="drawer-title">
          <strong>Changes</strong>
          {status?.available && (
            <span className="drawer-meta">
              {status.branch}
              {status.base ? ` → ${status.base}` : ""} ·{" "}
              <span className="stat-add">+{status.added}</span>{" "}
              <span className="stat-del">-{status.removed}</span>
            </span>
          )}
        </div>
        <div className="drawer-actions">
          <button
            type="button"
            className={`chip-btn ${scope === "branch" ? "active" : ""}`}
            onClick={() => setScope("branch")}
          >
            Branch
          </button>
          <button
            type="button"
            className={`chip-btn ${scope === "uncommitted" ? "active" : ""}`}
            onClick={() => setScope("uncommitted")}
          >
            Uncommitted{status ? ` (${status.uncommittedCount})` : ""}
          </button>
          <button type="button" className="icon-btn" onClick={() => void load()} title="Refresh changes">
            ↻
          </button>
          <button type="button" className="icon-btn" onClick={onClose} title="Close">
            ✕
          </button>
        </div>
      </div>

      {error && <div className="error-banner">{error}</div>}

      <div className="drawer-body">
        {loading ? (
          <div className="drawer-empty">Loading git changes…</div>
        ) : !status?.available ? (
          <div className="drawer-empty">{status?.problem ?? "Git changes are not available."}</div>
        ) : status.problem ? (
          <div className="drawer-empty">{status.problem}</div>
        ) : visibleFiles.length === 0 ? (
          <div className="drawer-empty">No {scope === "uncommitted" ? "uncommitted " : ""}changes.</div>
        ) : (
          <ul className="git-file-list">
            {visibleFiles.map((file) => {
              const badge = kindBadge(file.kind);
              const isOpen = openPath === file.path;
              const diffData = diffs[`${scope}:${file.path}`];
              return (
                <li key={file.path} className="git-file-item">
                  <button
                    type="button"
                    className={`git-file-row ${isOpen ? "open" : ""}`}
                    onClick={() => void toggleFile(file)}
                  >
                    <span className={`git-kind ${badge.cls}`}>{badge.label}</span>
                    <span className="git-path">{file.path}</span>
                    {file.stage === "UNCOMMITTED" && <span className="git-stage">wip</span>}
                    <span className="git-stats">
                      {file.added > 0 && <span className="stat-add">+{file.added}</span>}
                      {file.removed > 0 && <span className="stat-del">-{file.removed}</span>}
                    </span>
                  </button>
                  {isOpen && (
                    <div className="git-diff-box">
                      {loadingDiff === file.path ? (
                        <div className="drawer-empty">Loading diff…</div>
                      ) : diffData ? (
                        <DiffLines diff={diffData.diff} />
                      ) : null}
                    </div>
                  )}
                </li>
              );
            })}
          </ul>
        )}
      </div>
    </section>
  );
}
