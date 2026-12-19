// A Board's parsed items (OpenUI element nodes) as the solver's specs. Pure, so a parse result is enough: the report
// can be computed without rendering.
import type { ElementNode } from "@openuidev/react-lang";
import { boardReports, type BoardLayout, type BoardReport, type Box, type ContainerLayout, type EdgeSpec, type ElementKind, type ElementSpec, type Problem, type Route } from "./layout";
import type { LayoutDirection } from "../diagrams/elkLayout";

const KINDS: Record<string, ElementKind> = { Shape: "shape", Note: "note", Frame: "frame" };

export interface BoardSpec {
  elements: ElementSpec[];
  edges: EdgeSpec[];
  /** The element nodes by id: the view renders a frame's content and a note's text from them. */
  nodes: Map<string, ElementNode>;
  problems: Problem[];
}

const isElement = (v: unknown): v is ElementNode =>
  typeof v === "object" && v != null && (v as ElementNode).type === "element" && typeof (v as ElementNode).typeName === "string";

export function boardSpec(items: unknown[]): BoardSpec {
  const out: BoardSpec = { elements: [], edges: [], nodes: new Map(), problems: [] };
  let inline = 0;
  const idOf = (node: ElementNode) => {
    if (node.statementId) return node.statementId;
    inline += 1;
    const id = `${node.typeName.toLowerCase()}#${inline}`;
    out.problems.push({
      severity: "warning",
      code: "inline-element",
      ids: [id],
      message: `A ${node.typeName} is written inline, so nothing can anchor to it, connect to it or patch it; give it its own statement.`,
    });
    return id;
  };
  const collect = (list: unknown[], into: ElementSpec[]) => {
    for (const item of list) {
      if (!isElement(item)) continue;
      const p = item.props;
      if (item.typeName === "Edge") {
        const edge: EdgeSpec = { id: idOf(item), from: String(p.from), to: String(p.to) };
        if (p.route) edge.route = p.route as Route;
        out.edges.push(edge);
        continue;
      }
      const kind = KINDS[item.typeName];
      if (!kind) {
        out.problems.push({
          severity: "error",
          code: "not-a-board-element",
          ids: [item.statementId ?? item.typeName],
          message: `${item.typeName} cannot lie on a board directly; put it in a Frame.`,
        });
        continue;
      }
      const id = idOf(item);
      out.nodes.set(id, item);
      const spec: ElementSpec = { id, kind, box: (p.box as Box | undefined) ?? {}, children: [] };
      if (kind === "shape") {
        spec.label = (p.label as string | undefined) || undefined;
        spec.layout = p.layout as ContainerLayout | undefined;
        spec.gap = p.gap as number | undefined;
        spec.columns = p.columns as number | undefined;
        collect((p.children as unknown[] | undefined) ?? [], spec.children);
      }
      into.push(spec);
    }
  };
  collect(items, out.elements);
  return out;
}

/** Every Board in a parsed tree, in document order: its statement name, items, unit, layout and direction. */
export function boardsIn(node: unknown, found: { board: string; items: unknown[]; unit?: number; layout?: BoardLayout; direction?: LayoutDirection }[] = []) {
  if (Array.isArray(node)) {
    for (const n of node) boardsIn(n, found);
  } else if (isElement(node)) {
    if (node.typeName === "Board") {
      found.push({
        board: node.statementId ?? "board",
        items: (node.props.items as unknown[] | undefined) ?? [],
        unit: node.props.unit as number | undefined,
        layout: node.props.layout as BoardLayout | undefined,
        direction: node.props.direction as LayoutDirection | undefined,
      });
    }
    for (const v of Object.values(node.props)) boardsIn(v, found);
  }
  return found;
}

/** The geometry report of every Board under [root] (a parse result's root), as the `validated` answer carries it. */
export function checkBoards(root: unknown): BoardReport[] {
  return boardReports(boardsIn(root).map((b) => ({ board: b.board, spec: boardSpec(b.items), unit: b.unit, layout: b.layout, direction: b.direction })));
}
