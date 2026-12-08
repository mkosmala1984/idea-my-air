export type SessionStatus = "WORKING" | "NEEDS_INPUT" | "IDLE" | "OFFLINE";

export interface RemoteCounts {
  needsInput: number;
  unread: number;
  working: number;
}

export interface RemoteBackgroundTask {
  id: string;
  kind: "SHELL" | "MONITOR" | "AGENT" | "WORKFLOW" | string;
  description: string;
  status: "RUNNING" | "COMPLETED" | "FAILED" | "KILLED" | "STOPPED" | "EXPIRED" | string;
  summary: string | null;
  model: string | null;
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
  backgroundTasks?: RemoteBackgroundTask[];
  contextTokens?: number | null;
  contextWindow?: number | null;
  contextPercent?: number | null;
  contextLevel?: "NORMAL" | "HIGH" | "CRITICAL" | string | null;
  cacheHitPercent?: number | null;
  estimatedCostUsd?: number | null;
}

export interface RemoteFolder {
  id: string;
  name: string;
  parentId: string | null;
  boundDirs: string[];
  hasPlan?: boolean;
  openQuestions?: number;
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

export interface UploadImageResponse {
  ok: boolean;
  path: string;
  mention: string;
}

export interface RemoteGitFile {
  path: string;
  kind: "ADDED" | "MODIFIED" | "DELETED" | "UNTRACKED" | string;
  added: number;
  removed: number;
  stage: "UNCOMMITTED" | "COMMITTED" | "PUSHED" | string;
}

export interface RemoteGitStatusResponse {
  available: boolean;
  branch: string | null;
  base: string | null;
  files: RemoteGitFile[];
  uncommittedCount: number;
  added: number;
  removed: number;
  problem: string | null;
}

export interface RemoteGitDiffResponse {
  path: string;
  diff: string;
  truncated: boolean;
}

export interface RemotePlanTask {
  id: string;
  title: string;
  status: string;
  next: string | null;
}

export interface RemotePlanMilestone {
  id: string;
  title: string;
  done: boolean;
  tasks: RemotePlanTask[];
}

export interface RemotePlanQuestion {
  id: string;
  date: string;
  text: string;
  resolved: boolean;
  options: string[];
}

export interface RemotePlanDecision {
  id: string;
  date: string;
  text: string;
  status: string;
}

export interface RemotePlanResponse {
  folderId: string;
  folderName: string;
  description: string | null;
  milestones: RemotePlanMilestone[];
  questions: RemotePlanQuestion[];
  decisions: RemotePlanDecision[];
  managerSessionId: string | null;
}
