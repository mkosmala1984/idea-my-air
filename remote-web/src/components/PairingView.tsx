import React, { useEffect, useState } from "react";
import { pair } from "../api";

interface Props {
  initialToken: string | null;
  onPaired: () => void;
}

export function PairingView({ initialToken, onPaired }: Props) {
  const [token, setToken] = useState(initialToken ?? "");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const submit = async (value: string) => {
    const trimmed = value.trim();
    if (!trimmed) return;
    setBusy(true);
    setError(null);
    try {
      await pair(trimmed);
      if (window.location.hash.includes("pair=")) {
        window.history.replaceState(null, "", window.location.pathname + window.location.search);
      }
      onPaired();
    } catch (e) {
      setError(e instanceof Error ? e.message : "Pairing failed");
    } finally {
      setBusy(false);
    }
  };

  useEffect(() => {
    if (initialToken) {
      void submit(initialToken);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [initialToken]);

  return (
    <div className="pair-screen">
      <div className="pair-card">
        <div className="pair-logo">My Air Remote</div>
        <p className="pair-sub">
          Paste the remote token from <strong>Settings › Tools › My Air › Remote Control</strong>, or scan the QR code
          shown there.
        </p>
        <form
          onSubmit={(e) => {
            e.preventDefault();
            void submit(token);
          }}
        >
          <input
            type="password"
            className="text-input"
            placeholder="Remote token"
            value={token}
            onChange={(e) => setToken(e.target.value)}
            autoFocus
            disabled={busy}
          />
          {error && <div className="error-banner">{error}</div>}
          <button type="submit" className="primary-btn full-width" disabled={busy || !token.trim()}>
            {busy ? "Pairing…" : "Connect"}
          </button>
        </form>
      </div>
    </div>
  );
}
