export type SessionStatus = "WORKING" | "NEEDS_INPUT" | "IDLE" | "OFFLINE";

export interface RemoteCounts {
  needsInput: number;
  unread: number;
  working: number;
}

export interface RemoteSession {
  id: string;
  title: string;
  project: string;
  projectName: string;
  cwd: string;
  branch: string | null;
  profile: string;
  status: SessionStatus;
  unread: boolean;
  pinned: boolean;
  settled: boolean;
  asks: boolean;
  openInIde: boolean;
  runningOutside: boolean;
  lastMessageEpochMs: number;
  briefGoal: string | null;
  briefCurrentTask: string | null;
  briefDone: number;
  briefTotal: number;
  folderId: string | null;
}

export interface RemoteFolder {
  id: string;
  name: string;
  parentId: string | null;
  boundDirs: string[];
}

export interface RemoteProject {
  name: string;
  path: string;
}

export interface RemotePreset {
  name: string;
  model: string | null;
  effort: string | null;
  worktree: boolean;
  profile: string | null;
  dir: string | null;
}

export interface RemoteState {
  generatedAtEpochMs: number;
  counts: RemoteCounts;
  sessions: RemoteSession[];
  folders: RemoteFolder[];
  projects: RemoteProject[];
  presets: RemotePreset[];
  profiles: string[];
}

export interface FeedToolCall {
  id: string;
  name: string;
  summary: string | null;
  isError: boolean;
}

export interface FeedTurn {
  index: number;
  prompt: string | null;
  promptTimestamp: string | null;
  timestamp: string | null;
  blocks: string[];
  tools: FeedToolCall[];
}

export interface TranscriptFeedResponse {
  sessionId: string;
  offset: number;
  turns: FeedTurn[];
  pendingPrompt: string | null;
  pendingPromptTimestamp: string | null;
}

export interface ScreenSnapshotResponse {
  available: boolean;
  lines: string[];
  status: string;
  reason: string | null;
}

export interface ProjectBranchesResponse {
  projectDir: string;
  current: string | null;
  branches: string[];
}

export interface RemoteActionResponse {
  ok: boolean;
  sessionId?: string | null;
  message?: string | null;
}

export interface StartSessionPayload {
  projectDir: string;
  folderId?: string | null;
  preset?: string | null;
  prompt?: string | null;
  worktree?: boolean;
  baseBranch?: string | null;
  profile?: string | null;
}
