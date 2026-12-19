// Shared ELK layered layout helper (elkjs bundled, zero web-worker/network requests) plus a pure synchronous
// topological layered fallback used during initial render, SSR, and synchronous geometry checks.
import ELK from "elkjs/lib/elk.bundled.js";

export type LayoutDirection = "right" | "down";

export interface LayoutNodeInput {
  id: string;
  w: number;
  h: number;
  group?: string;
}

export interface LayoutEdgeInput {
  id: string;
  from: string;
  to: string;
}

export interface LayoutBox {
  x: number;
  y: number;
  w: number;
  h: number;
}

export interface GraphLayoutResult {
  nodes: Map<string, LayoutBox>;
  groups: Map<string, LayoutBox>;
  width: number;
  height: number;
}

const elk = new ELK();

/**
 * Pure synchronous layered fallback layout (Kahn/BFS rank assignment): produces clean, non-overlapping coordinates
 * immediately before ELK's async promise settles, and during synchronous `validateDocument` / SSR.
 */
export function fallbackLayeredLayout(
  nodes: LayoutNodeInput[],
  edges: LayoutEdgeInput[],
  direction: LayoutDirection = "right",
  spacingX = 48,
  spacingY = 32,
): GraphLayoutResult {
  const byId = new Map(nodes.map((n) => [n.id, n]));
  const indeg = new Map<string, number>(nodes.map((n) => [n.id, 0]));
  const out = new Map<string, string[]>(nodes.map((n) => [n.id, []]));
  for (const e of edges) {
    if (!byId.has(e.from) || !byId.has(e.to) || e.from === e.to) continue;
    out.get(e.from)!.push(e.to);
    indeg.set(e.to, (indeg.get(e.to) ?? 0) + 1);
  }

  const rank = new Map<string, number>();
  const queue = nodes.filter((n) => (indeg.get(n.id) ?? 0) === 0).map((n) => n.id);
  for (const id of queue) rank.set(id, 0);

  let head = 0;
  while (head < queue.length) {
    const cur = queue[head++];
    const curRank = rank.get(cur) ?? 0;
    for (const next of out.get(cur) ?? []) {
      rank.set(next, Math.max(rank.get(next) ?? 0, curRank + 1));
      const rem = (indeg.get(next) ?? 1) - 1;
      indeg.set(next, rem);
      if (rem === 0) queue.push(next);
    }
  }
  // Nodes in cycles get placed after existing ranks.
  const maxRank = [...rank.values()].reduce((a, b) => Math.max(a, b), 0);
  for (const n of nodes) {
    if (!rank.has(n.id)) rank.set(n.id, maxRank + (queue.length > 0 ? 1 : 0));
  }

  const layers = new Map<number, LayoutNodeInput[]>();
  for (const n of nodes) {
    const r = rank.get(n.id) ?? 0;
    const list = layers.get(r) ?? [];
    list.push(n);
    layers.set(r, list);
  }

  const placed = new Map<string, LayoutBox>();
  const sortedRanks = [...layers.keys()].sort((a, b) => a - b);
  let primaryCursor = 24;
  let width = 0;
  let height = 0;

  for (const r of sortedRanks) {
    const layer = layers.get(r)!;
    let secondaryCursor = 24;
    let layerDepth = 0;
    for (const n of layer) {
      const box = direction === "right"
        ? { x: primaryCursor, y: secondaryCursor, w: n.w, h: n.h }
        : { x: secondaryCursor, y: primaryCursor, w: n.w, h: n.h };
      placed.set(n.id, box);
      width = Math.max(width, box.x + box.w + 24);
      height = Math.max(height, box.y + box.h + 24);
      secondaryCursor += (direction === "right" ? n.h + spacingY : n.w + spacingX);
      layerDepth = Math.max(layerDepth, direction === "right" ? n.w : n.h);
    }
    primaryCursor += layerDepth + (direction === "right" ? spacingX : spacingY);
  }

  const groups = computeGroupBounds(nodes, placed);
  for (const g of groups.values()) {
    width = Math.max(width, g.x + g.w + 20);
    height = Math.max(height, g.y + g.h + 20);
  }
  return { nodes: placed, groups, width: Math.max(width, 200), height: Math.max(height, 140) };
}

/** Runs `elkjs` layered algorithm (crossing minimization + orthogonal spacing) in-thread with zero workers. */
export async function runElkLayout(
  nodes: LayoutNodeInput[],
  edges: LayoutEdgeInput[],
  direction: LayoutDirection = "right",
  spacing = 36,
  layerSpacing = 56,
): Promise<GraphLayoutResult> {
  if (nodes.length === 0) return { nodes: new Map(), groups: new Map(), width: 200, height: 140 };
  const validIds = new Set(nodes.map((n) => n.id));
  const graph = {
    id: "root",
    layoutOptions: {
      "elk.algorithm": "layered",
      "elk.direction": direction === "right" ? "RIGHT" : "DOWN",
      "elk.spacing.nodeNode": String(spacing),
      "elk.layered.spacing.nodeNodeBetweenLayers": String(layerSpacing),
      "elk.padding": "[top=24,left=24,bottom=24,right=24]",
      "elk.layered.crossingMinimization.strategy": "LAYER_SWEEP",
    },
    children: nodes.map((n) => ({ id: n.id, width: n.w, height: n.h })),
    edges: edges
      .filter((e) => validIds.has(e.from) && validIds.has(e.to) && e.from !== e.to)
      .map((e, i) => ({ id: e.id || `e-${i}`, sources: [e.from], targets: [e.to] })),
  };

  try {
    const laid = (await elk.layout(graph)) as {
      width?: number;
      height?: number;
      children?: { id: string; x?: number; y?: number; width?: number; height?: number }[];
    };
    const placed = new Map<string, LayoutBox>();
    for (const c of laid.children ?? []) {
      placed.set(c.id, {
        x: Math.round(c.x ?? 0),
        y: Math.round(c.y ?? 0),
        w: Math.round(c.width ?? 120),
        h: Math.round(c.height ?? 48),
      });
    }
    const groups = computeGroupBounds(nodes, placed);
    let width = Math.round(laid.width ?? 240);
    let height = Math.round(laid.height ?? 160);
    for (const g of groups.values()) {
      width = Math.max(width, g.x + g.w + 20);
      height = Math.max(height, g.y + g.h + 20);
    }
    return { nodes: placed, groups, width, height };
  } catch {
    return fallbackLayeredLayout(nodes, edges, direction, layerSpacing, spacing);
  }
}

function computeGroupBounds(nodes: LayoutNodeInput[], placed: Map<string, LayoutBox>): Map<string, LayoutBox> {
  const byGroup = new Map<string, LayoutBox[]>();
  for (const n of nodes) {
    if (!n.group) continue;
    const b = placed.get(n.id);
    if (!b) continue;
    const list = byGroup.get(n.group) ?? [];
    list.push(b);
    byGroup.set(n.group, list);
  }
  const out = new Map<string, LayoutBox>();
  for (const [gid, boxes] of byGroup) {
    const minX = Math.min(...boxes.map((b) => b.x)) - 14;
    const minY = Math.min(...boxes.map((b) => b.y)) - 28;
    const maxX = Math.max(...boxes.map((b) => b.x + b.w)) + 14;
    const maxY = Math.max(...boxes.map((b) => b.y + b.h)) + 14;
    out.set(gid, { x: Math.max(4, minX), y: Math.max(4, minY), w: maxX - Math.max(4, minX), h: maxY - Math.max(4, minY) });
  }
  return out;
}
