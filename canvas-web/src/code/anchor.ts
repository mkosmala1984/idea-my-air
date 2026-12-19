// Shared source anchor model and key formatting, matching Kotlin `dev.myair.canvas.CanvasSourcesKt.sourceAnchorKey`.
import { z } from "zod/v4";

export const SourceSideSchema = z.enum(["head", "base", "diff"]);
export type SourceSide = z.infer<typeof SourceSideSchema>;

export const SourceRefSchema = z.object({
  path: z.string(),
  line: z.number().int().positive().optional(),
  endLine: z.number().int().positive().optional(),
  side: SourceSideSchema.optional(),
  symbol: z.string().optional(),
});
export type SourceRef = z.infer<typeof SourceRefSchema>;

/** Deterministic lookup key for snippets and stale flags; matches Kotlin `sourceAnchorKey`. */
export function sourceAnchorKey(
  path: string,
  startLine?: number | null,
  endLine?: number | null,
  side?: SourceSide | null,
  symbol?: string | null,
): string {
  const s = side ?? "head";
  let out = `${s}:${path}`;
  if (startLine != null) {
    out += `:${startLine}`;
    if (endLine != null && endLine !== startLine) out += `-${endLine}`;
  }
  if (symbol && symbol.trim().length > 0) out += `#${symbol.trim()}`;
  return out;
}

/** Formats a source reference for display in FileRef, CodePeek headers, and board ref badges. */
export function formatSourceRef(ref: SourceRef, label?: string): string {
  if (label) return label;
  let out = ref.path;
  if (ref.line != null) {
    out += ref.endLine != null && ref.endLine > ref.line ? `:${ref.line}-${ref.endLine}` : `:${ref.line}`;
  } else if (ref.symbol) {
    out += ` · ${ref.symbol}`;
  }
  if (ref.side && ref.side !== "head") out += ` (${ref.side})`;
  return out;
}

/** Builds clean OpenFile action params, omitting undefined/null fields. */
export function openFileParams(ref: SourceRef): Record<string, unknown> {
  const params: Record<string, unknown> = { path: ref.path };
  if (ref.line != null) params.line = ref.line;
  if (ref.endLine != null) params.endLine = ref.endLine;
  if (ref.side != null) params.side = ref.side;
  if (ref.symbol != null && ref.symbol.trim().length > 0) params.symbol = ref.symbol.trim();
  return params;
}
