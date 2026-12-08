import type {
  ProjectBranchesResponse,
  RemoteActionResponse,
  RemoteGitDiffResponse,
  RemoteGitStatusResponse,
  RemotePlanResponse,
  RemoteState,
  ScreenSnapshotResponse,
  StartSessionPayload,
  TranscriptFeedResponse,
  UploadImageResponse,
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

export async function setSessionPinned(sessionId: string, pinned: boolean): Promise<RemoteActionResponse> {
  const id = encodeURIComponent(sessionId);
  return request<RemoteActionResponse>(`/api/remote/sessions/${id}/pin`, {
    method: "POST",
    body: JSON.stringify({ pinned }),
  });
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

function readFileAsBase64(file: File): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => {
      const result = typeof reader.result === "string" ? reader.result : "";
      resolve(result);
    };
    reader.onerror = () => reject(new Error("Failed to read image file"));
    reader.readAsDataURL(file);
  });
}

export async function uploadImage(file: File): Promise<UploadImageResponse> {
  const dataBase64 = await readFileAsBase64(file);
  const mimeType = file.type || "image/png";
  return request<UploadImageResponse>("/api/remote/images", {
    method: "POST",
    body: JSON.stringify({
      filename: file.name || null,
      mimeType,
      dataBase64,
    }),
  });
}

export async function fetchGitStatus(sessionId: string): Promise<RemoteGitStatusResponse> {
  const id = encodeURIComponent(sessionId);
  return request<RemoteGitStatusResponse>(`/api/remote/sessions/${id}/git`);
}

export async function fetchGitDiff(
  sessionId: string,
  relativePath: string,
  scope: "branch" | "uncommitted" = "branch",
): Promise<RemoteGitDiffResponse> {
  const id = encodeURIComponent(sessionId);
  return request<RemoteGitDiffResponse>(
    `/api/remote/sessions/${id}/git/diff?path=${encodeURIComponent(relativePath)}&scope=${scope}`,
  );
}

export async function fetchFolderPlan(folderId: string): Promise<RemotePlanResponse> {
  const id = encodeURIComponent(folderId);
  return request<RemotePlanResponse>(`/api/remote/folders/${id}/plan`);
}

export async function answerPlanQuestions(
  folderId: string,
  answers: Record<string, string>,
  sessionId?: string | null,
): Promise<RemoteActionResponse> {
  const id = encodeURIComponent(folderId);
  return request<RemoteActionResponse>(`/api/remote/folders/${id}/plan/answers`, {
    method: "POST",
    body: JSON.stringify({
      answers,
      ...(sessionId ? { sessionId } : {}),
    }),
  });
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
