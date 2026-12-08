import type { RemoteSession, SessionStatus } from "./types";

const ALERTS_KEY = "myair-remote-alerts";

export interface SessionSnapshot {
  status: SessionStatus;
  unread: boolean;
}

export interface AlertEvent {
  sessionId: string;
  kind: "needs_input" | "finished";
  title: string;
  body: string;
}

export function readAlertsEnabled(): boolean {
  return window.localStorage.getItem(ALERTS_KEY) === "1";
}

export function writeAlertsEnabled(enabled: boolean): void {
  window.localStorage.setItem(ALERTS_KEY, enabled ? "1" : "0");
}

export async function requestAlertPermission(): Promise<NotificationPermission | "unsupported"> {
  if (typeof Notification === "undefined") return "unsupported";
  if (Notification.permission === "granted") return "granted";
  try {
    return await Notification.requestPermission();
  } catch {
    return Notification.permission;
  }
}

export function detectAlertEvents(
  prev: Map<string, SessionSnapshot>,
  sessions: RemoteSession[],
): AlertEvent[] {
  const events: AlertEvent[] = [];
  for (const s of sessions) {
    const before = prev.get(s.id);
    if (!before) continue;
    if (s.status === "NEEDS_INPUT" && before.status !== "NEEDS_INPUT") {
      events.push({
        sessionId: s.id,
        kind: "needs_input",
        title: `Needs input: ${s.title}`,
        body: `${s.projectName}${s.branch ? ` · ${s.branch}` : ""}`,
      });
    } else if (before.status === "WORKING" && s.status === "IDLE") {
      events.push({
        sessionId: s.id,
        kind: "finished",
        title: `Finished: ${s.title}`,
        body: `${s.projectName}${s.branch ? ` · ${s.branch}` : ""}`,
      });
    }
  }
  return events;
}

function playChime(kind: "needs_input" | "finished"): void {
  try {
    const AudioCtx = window.AudioContext || (window as unknown as { webkitAudioContext?: typeof AudioContext }).webkitAudioContext;
    if (!AudioCtx) return;
    const ctx = new AudioCtx();
    const notes = kind === "needs_input" ? [660, 880] : [523.25, 659.25];
    notes.forEach((freq, i) => {
      const osc = ctx.createOscillator();
      const gain = ctx.createGain();
      osc.type = "sine";
      osc.frequency.value = freq;
      const start = ctx.currentTime + i * 0.12;
      gain.gain.setValueAtTime(0.001, start);
      gain.gain.exponentialRampToValueAtTime(0.12, start + 0.02);
      gain.gain.exponentialRampToValueAtTime(0.001, start + 0.18);
      osc.connect(gain);
      gain.connect(ctx.destination);
      osc.start(start);
      osc.stop(start + 0.2);
    });
    window.setTimeout(() => void ctx.close().catch(() => {}), 600);
  } catch {
    // Audio may be blocked until user interaction
  }
}

export function fireAlert(event: AlertEvent, onSelectSession: (id: string) => void): void {
  playChime(event.kind);
  try {
    navigator.vibrate?.(event.kind === "needs_input" ? [140, 70, 140] : [90]);
  } catch {
    // Vibration not supported
  }
  if (typeof Notification !== "undefined" && Notification.permission === "granted") {
    try {
      const n = new Notification(event.title, {
        body: event.body,
        tag: `myair-${event.sessionId}-${event.kind}`,
      });
      n.onclick = () => {
        window.focus();
        onSelectSession(event.sessionId);
        n.close();
      };
    } catch {
      // Some mobile browsers require ServiceWorkerRegistration.showNotification
    }
  }
}
