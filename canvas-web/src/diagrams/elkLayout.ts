// Shared ELK layered layout helper (elkjs bundled, zero web-worker/network requests) plus a pure synchronous
// topological layered fallback used during initial render, SSR, and synchronous geometry checks.
import ELK, { type ElkExtendedEdge, type ElkNode } from "elkjs/lib/elk.bundled.js";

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
  label?: string;
}

export interface LayoutPoint {
  x: number;
  y: number;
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
  edges: Map<string, LayoutPoint[]>;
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
  return { nodes: placed, groups, edges: new Map(), width: Math.max(width, 200), height: Math.max(height, 140) };
}

const GROUP_PREFIX = "__group__:";

interface ElkSection {
  startPoint: { x: number; y: number };
  bendPoints?: { x: number; y: number }[];
  endPoint: { x: number; y: number };
}

interface ElkEdgeOut {
  id: string;
  container?: string;
  sections?: ElkSection[];
}

interface ElkNodeOut {
  id: string;
  x?: number;
  y?: number;
  width?: number;
  height?: number;
  children?: ElkNodeOut[];
  edges?: ElkEdgeOut[];
}

/** Runs `elkjs` layered algorithm (crossing minimization + compound group layout + orthogonal routing) in-thread with zero workers. */
export async function runElkLayout(
  nodes: LayoutNodeInput[],
  edges: LayoutEdgeInput[],
  direction: LayoutDirection = "right",
  spacing = 36,
  layerSpacing = 56,
  groupLabels?: Map<string, string>,
): Promise<GraphLayoutResult> {
  if (nodes.length === 0) return { nodes: new Map(), groups: new Map(), edges: new Map(), width: 200, height: 140 };
  const validIds = new Set(nodes.map((n) => n.id));
  const hasGroups = nodes.some((n) => Boolean(n.group));

  const children: ElkNode[] = [];
  if (hasGroups) {
    const grouped = new Map<string, LayoutNodeInput[]>();
    const ungrouped: LayoutNodeInput[] = [];
    for (const n of nodes) {
      if (n.group) {
        const list = grouped.get(n.group) ?? [];
        list.push(n);
        grouped.set(n.group, list);
      } else {
        ungrouped.push(n);
      }
    }
    for (const [gid, members] of grouped) {
      const label = groupLabels?.get(gid) ?? "";
      const minW = Math.max(120, Math.round(label.length * 7.2 + 32));
      children.push({
        id: `${GROUP_PREFIX}${gid}`,
        layoutOptions: {
          "elk.padding": "[top=36,left=18,bottom=18,right=18]",
          "elk.spacing.nodeNode": String(spacing),
          "elk.layered.spacing.nodeNodeBetweenLayers": String(layerSpacing),
          "elk.nodeSize.constraints": "MINIMUM_SIZE",
          "elk.nodeSize.minimum": `(${minW}, 60)`,
        },
        children: members.map((n) => ({ id: n.id, width: n.w, height: n.h })),
      });
    }
    for (const n of ungrouped) {
      children.push({ id: n.id, width: n.w, height: n.h });
    }
  } else {
    for (const n of nodes) {
      children.push({ id: n.id, width: n.w, height: n.h });
    }
  }

  const graph: ElkNode = {
    id: "root",
    layoutOptions: {
      "elk.algorithm": "layered",
      "elk.direction": direction === "right" ? "RIGHT" : "DOWN",
      "elk.hierarchyHandling": hasGroups ? "INCLUDE_CHILDREN" : "DIRECT_CHILDREN",
      "elk.spacing.nodeNode": String(spacing),
      "elk.spacing.componentComponent": String(Math.max(spacing, 40)),
      "elk.layered.spacing.nodeNodeBetweenLayers": String(layerSpacing),
      "elk.layered.spacing.edgeNodeBetweenLayers": String(Math.round(layerSpacing * 0.45)),
      "elk.layered.spacing.edgeEdgeBetweenLayers": "18",
      "elk.spacing.edgeNode": "22",
      "elk.spacing.edgeEdge": "16",
      "elk.padding": "[top=24,left=24,bottom=24,right=24]",
      "elk.layered.crossingMinimization.strategy": "LAYER_SWEEP",
      "elk.layered.nodePlacement.strategy": "BRANDES_KOEPF",
    },
    children,
    edges: edges
      .filter((e) => validIds.has(e.from) && validIds.has(e.to) && e.from !== e.to)
      .map((e, i): ElkExtendedEdge => {
        const edgeObj: ElkExtendedEdge = {
          id: e.id || `e-${i}`,
          sources: [e.from],
          targets: [e.to],
        };
        if (e.label) {
          edgeObj.labels = [{
            text: e.label,
            width: Math.min(200, Math.max(36, Math.round(e.label.length * 6.4 + 14))),
            height: 18,
          }];
        }
        return edgeObj;
      }),
  };

  try {
    const laid = (await elk.layout(graph)) as ElkNodeOut;
    const placed = new Map<string, LayoutBox>();
    const groups = new Map<string, LayoutBox>();
    const containerOffsets = new Map<string, LayoutPoint>([["root", { x: 0, y: 0 }]]);
    const collectedEdges: { edge: ElkEdgeOut; ownerOffset: LayoutPoint }[] = [];

    const visit = (node: ElkNodeOut, offsetX: number, offsetY: number) => {
      const absX = offsetX + (node.x ?? 0);
      const absY = offsetY + (node.y ?? 0);
      if (node.id !== "root") {
        containerOffsets.set(node.id, { x: absX, y: absY });
      }
      if (node.id.startsWith(GROUP_PREFIX)) {
        const gid = node.id.slice(GROUP_PREFIX.length);
        groups.set(gid, {
          x: Math.round(absX),
          y: Math.round(absY),
          w: Math.round(node.width ?? 140),
          h: Math.round(node.height ?? 80),
        });
      } else if (node.id !== "root") {
        placed.set(node.id, {
          x: Math.round(absX),
          y: Math.round(absY),
          w: Math.round(node.width ?? 120),
          h: Math.round(node.height ?? 48),
        });
      }
      for (const e of node.edges ?? []) {
        collectedEdges.push({ edge: e, ownerOffset: { x: absX, y: absY } });
      }
      for (const c of node.children ?? []) {
        visit(c, absX, absY);
      }
    };
    visit(laid, 0, 0);

    const routedEdges = new Map<string, LayoutPoint[]>();
    for (const { edge, ownerOffset } of collectedEdges) {
      const section = edge.sections?.[0];
      if (!section) continue;
      const refOffset = edge.container ? (containerOffsets.get(edge.container) ?? ownerOffset) : ownerOffset;
      const pts: LayoutPoint[] = [
        { x: Math.round(refOffset.x + section.startPoint.x), y: Math.round(refOffset.y + section.startPoint.y) },
        ...(section.bendPoints ?? []).map((p) => ({
          x: Math.round(refOffset.x + p.x),
          y: Math.round(refOffset.y + p.y),
        })),
        { x: Math.round(refOffset.x + section.endPoint.x), y: Math.round(refOffset.y + section.endPoint.y) },
      ];
      routedEdges.set(edge.id, pts);
    }

    let width = Math.round(laid.width ?? 240);
    let height = Math.round(laid.height ?? 160);
    for (const g of groups.values()) {
      width = Math.max(width, g.x + g.w + 24);
      height = Math.max(height, g.y + g.h + 24);
    }
    for (const b of placed.values()) {
      width = Math.max(width, b.x + b.w + 24);
      height = Math.max(height, b.y + b.h + 24);
    }
    return { nodes: placed, groups, edges: routedEdges, width, height };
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
