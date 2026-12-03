import type {
  ProjectBranchesResponse,
  RemoteActionResponse,
  RemoteState,
  ScreenSnapshotResponse,
  StartSessionPayload,
  TranscriptFeedResponse,
} from "./types";

export class ApiError extends Error {
  constructor(
    public readonly status: number,
    public readonly code: string,
    message: string,
  ) {
    super(message);
  }
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const res = await fetch(path, {
    credentials: "same-origin",
    headers: {
      "Content-Type": "application/json",
      ...(init?.headers ?? {}),
    },
    ...init,
  });
  const text = await res.text();
  const data = text ? JSON.parse(text) : {};
  if (!res.ok) {
    throw new ApiError(res.status, data.code ?? "http_error", data.message ?? `HTTP ${res.status}`);
  }
  return data as T;
}

export async function checkAuth(): Promise<boolean> {
  const res = await request<{ authenticated: boolean }>("/api/remote/auth");
  return res.authenticated;
}

export async function pair(token: string): Promise<RemoteActionResponse> {
  return request<RemoteActionResponse>("/api/remote/pair", {
    method: "POST",
    body: JSON.stringify({ token }),
  });
}

export async function logout(): Promise<void> {
  await request<RemoteActionResponse>("/api/remote/logout", { method: "POST" });
}

export async function fetchState(): Promise<RemoteState> {
  return request<RemoteState>("/api/remote/state");
}

export async function fetchMessages(sessionId: string, after = 0): Promise<TranscriptFeedResponse> {
  const id = encodeURIComponent(sessionId);
  return request<TranscriptFeedResponse>(`/api/remote/sessions/${id}/messages?after=${after}`);
}

export async function fetchScreen(sessionId: string): Promise<ScreenSnapshotResponse> {
  const id = encodeURIComponent(sessionId);
  return request<ScreenSnapshotResponse>(`/api/remote/sessions/${id}/screen`);
}

export async function openSessionInIde(sessionId: string): Promise<RemoteActionResponse> {
  const id = encodeURIComponent(sessionId);
  return request<RemoteActionResponse>(`/api/remote/sessions/${id}/open`, { method: "POST" });
}

export async function replyToSession(sessionId: string, text: string): Promise<RemoteActionResponse> {
  const id = encodeURIComponent(sessionId);
  return request<RemoteActionResponse>(`/api/remote/sessions/${id}/reply`, {
    method: "POST",
    body: JSON.stringify({ text }),
  });
}

export async function sendSessionKey(sessionId: string, key: string): Promise<RemoteActionResponse> {
  const id = encodeURIComponent(sessionId);
  return request<RemoteActionResponse>(`/api/remote/sessions/${id}/keys`, {
    method: "POST",
    body: JSON.stringify({ key }),
  });
}

export async function markSessionSeen(sessionId: string): Promise<RemoteActionResponse> {
  const id = encodeURIComponent(sessionId);
  return request<RemoteActionResponse>(`/api/remote/sessions/${id}/seen`, { method: "POST" });
}

export async function settleSession(sessionId: string): Promise<RemoteActionResponse> {
  const id = encodeURIComponent(sessionId);
  return request<RemoteActionResponse>(`/api/remote/sessions/${id}/settle`, { method: "POST" });
}

export async function startNewSession(payload: StartSessionPayload): Promise<RemoteActionResponse> {
  return request<RemoteActionResponse>("/api/remote/sessions/start", {
    method: "POST",
    body: JSON.stringify(payload),
  });
}

export async function fetchBranches(projectDir: string): Promise<ProjectBranchesResponse> {
  return request<ProjectBranchesResponse>(`/api/remote/projects/branches?dir=${encodeURIComponent(projectDir)}`);
}

export function connectEvents(onUpdate: () => void, onStatus: (connected: boolean) => void): () => void {
  const es = new EventSource("/api/remote/events", { withCredentials: true });
  es.addEventListener("connected", () => onStatus(true));
  es.addEventListener("state", () => onUpdate());
  es.onerror = () => onStatus(false);
  return () => {
    es.close();
  };
}
