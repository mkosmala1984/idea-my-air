import { afterEach, describe, expect, it } from "vitest";
import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { Renderer, type ActionEvent } from "@openuidev/react-lang";
import { validateDocument } from "../bridge";
import { CodeSnippetsContext } from "../code/CodePeek";
import { canvasLibrary } from "../library";
import type { WireSnippet } from "../protocol";
import { fallbackLayeredLayout, runElkLayout } from "./elkLayout";
import { buildCallTreeRows } from "./CallStackDiff";
import { wrapNodeLabel } from "./FlowTour";

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

describe("ELK layout and Board ELK mode", () => {
  it("fallbackLayeredLayout and runElkLayout produce non-overlapping node positions", async () => {
    const nodes = [
      { id: "a", w: 120, h: 48, group: "g1" },
      { id: "b", w: 120, h: 48, group: "g1" },
      { id: "c", w: 120, h: 48 },
    ];
    const edges = [
      { id: "e1", from: "a", to: "b" },
      { id: "e2", from: "b", to: "c" },
    ];
    const fb = fallbackLayeredLayout(nodes, edges, "right");
    expect(fb.nodes.get("a")!.x).toBeLessThan(fb.nodes.get("b")!.x);
    expect(fb.nodes.get("b")!.x).toBeLessThan(fb.nodes.get("c")!.x);
    expect(fb.groups.get("g1")).toBeDefined();

    const elk = await runElkLayout(nodes, edges, "right");
    expect(elk.nodes.get("a")!.x).toBeLessThan(elk.nodes.get("b")!.x);
    expect(elk.nodes.get("b")!.x).toBeLessThan(elk.nodes.get("c")!.x);
  });

  it("runElkLayout lays out multiple groups as non-overlapping containers with routed edges", async () => {
    const nodes = [
      { id: "ui1", w: 190, h: 56, group: "fe" },
      { id: "ui2", w: 190, h: 56, group: "fe" },
      { id: "api", w: 190, h: 56, group: "cfg" },
      { id: "val", w: 190, h: 56, group: "cfg" },
      { id: "pol", w: 190, h: 56, group: "enf" },
      { id: "db", w: 190, h: 56, group: "data" },
      { id: "redis", w: 190, h: 56, group: "data" },
    ];
    const edges = [
      { id: "e1", from: "ui1", to: "api", label: "PUT token" },
      { id: "e2", from: "ui2", to: "val", label: "PUT filter" },
      { id: "e3", from: "api", to: "db", label: "SQL" },
      { id: "e4", from: "api", to: "val", label: "resolve" },
      { id: "e5", from: "pol", to: "db", label: "read" },
      { id: "e6", from: "db", to: "redis", label: "evict" },
    ];
    const res = await runElkLayout(nodes, edges, "right", 44, 92, new Map([
      ["fe", "Frontend (src/app)"],
      ["cfg", "Konfiguracja i walidacja"],
      ["enf", "Egzekwowanie na /mcp i Rovo"],
      ["data", "Dane"],
    ]));

    const groupBoxes = [...res.groups.entries()];
    expect(groupBoxes.length).toBe(4);
    // No two group bounding boxes may overlap.
    for (let i = 0; i < groupBoxes.length; i++) {
      for (let j = i + 1; j < groupBoxes.length; j++) {
        const [, a] = groupBoxes[i];
        const [, b] = groupBoxes[j];
        const overlaps = a.x < b.x + b.w && a.x + a.w > b.x && a.y < b.y + b.h && a.y + a.h > b.y;
        expect(overlaps).toBe(false);
      }
    }
    // Every node sits inside its group container.
    for (const n of nodes) {
      const nb = res.nodes.get(n.id)!;
      const gb = res.groups.get(n.group)!;
      expect(nb.x).toBeGreaterThanOrEqual(gb.x);
      expect(nb.y).toBeGreaterThanOrEqual(gb.y);
      expect(nb.x + nb.w).toBeLessThanOrEqual(gb.x + gb.w);
      expect(nb.y + nb.h).toBeLessThanOrEqual(gb.y + gb.h);
    }
    // Routed edge polylines are populated.
    expect(res.edges.get("e1")?.length).toBeGreaterThanOrEqual(2);
  });

  it("Board with layout 'elk' and C4 shapes validates with zero no-position errors when box is omitted", () => {
    const doc = `root = Stack([b])
b = Board([u, api, db, e1, e2], 24, 320, "elk", "right")
u = Shape("person", "User")
api = Shape("container", "API")
db = Shape("database", "Postgres")
e1 = Edge("u", "api", "HTTP")
e2 = Edge("api", "db", "SQL")`;
    const validated = validateDocument("elk1", doc);
    expect(validated.ok).toBe(true);
    expect(validated.errors).toEqual([]);
    expect(validated.boards[0].problems).toEqual([]);
    expect(validated.boards[0].elements.map((e) => e.id)).toEqual(["u", "api", "db"]);
  });
});

describe("Phase 2 diagram components", () => {
  let root: Root | undefined;
  afterEach(() => act(() => root?.unmount()));

  async function mount(doc: string, snippets: Record<string, WireSnippet> = {}) {
    const events: ActionEvent[] = [];
    const host = document.createElement("div");
    document.body.appendChild(host);
    root = createRoot(host);
    await act(async () =>
      root!.render(
        <CodeSnippetsContext.Provider value={snippets}>
          <Renderer response={doc} library={canvasLibrary} isStreaming={false} onAction={(e) => events.push(e)} />
        </CodeSnippetsContext.Provider>,
      ),
    );
    return { host, events };
  }

  it("SequenceDiagram renders steps and shows live CodePeek in GuidedTourPanel", async () => {
    const doc = `root = Stack([seq])
seq = SequenceDiagram(
  [{id: "cli", label: "Client", kind: "person"}, {id: "srv", label: "Server", kind: "service"}],
  [
    {from: "cli", to: "srv", label: "POST /login", note: "Validates credentials", ref: {path: "src/Auth.kt", line: 10, endLine: 11}},
    {from: "srv", to: "cli", label: "200 OK", kind: "return"}
  ],
  "Auth Flow"
)`;
    const key = "head:src/Auth.kt:10-11";
    const { host } = await mount(doc, {
      [key]: { key, path: "src/Auth.kt", side: "head", startLine: 10, endLine: 11, totalLines: 30, lines: ["fun login() {", "}"], stale: false, error: null },
    });
    expect(host.textContent).toContain("Auth Flow");
    expect(host.textContent).toContain("Validates credentials");
    expect(host.textContent).toContain("fun login() {");
  });

  it("CallStackDiff filters changed branches and opens ref and callSite", async () => {
    const rows = buildCallTreeRows([
      { id: "r", name: "handle", status: "unchanged" },
      { id: "c1", name: "oldHelper", parent: "r", status: "removed" },
      { id: "c2", name: "untouched", parent: "r", status: "unchanged" },
    ]);
    expect(rows.map((r) => [r.frame.id, r.depth, r.hasChangedDescendant])).toEqual([
      ["r", 0, true],
      ["c1", 1, true],
      ["c2", 1, false],
    ]);

    const doc = `root = Stack([tree])
tree = CallStackDiff([
  {id: "a", name: "main", status: "unchanged", ref: {path: "src/Main.kt", line: 1}},
  {id: "b", name: "validate", parent: "a", status: "added", via: "call", callSite: {path: "src/Main.kt", line: 8}, ref: {path: "src/Val.kt", line: 3}}
], "Refactor")`;
    const { host, events } = await mount(doc);
    expect(host.textContent).toContain("Refactor");
    const callSiteBtn = [...host.querySelectorAll("button")].find((b) => b.textContent?.includes("call ↗"));
    await act(async () => callSiteBtn!.click());
    expect(events.at(-1)).toMatchObject({ type: "OpenFile", params: { path: "src/Main.kt", line: 8 } });
  });

  it("DatabaseLens renders tables, highlights active use-case ops and opens schema ref", async () => {
    const doc = `root = Stack([db])
db = DatabaseLens(
  [{id: "pg", name: "Postgres", kind: "relational", collections: [
    {id: "users", name: "users", ref: {path: "db/schema.sql", line: 1}, fields: [
      {name: "id", type: "uuid", key: "pk", example: "u_1"},
      {name: "org_id", type: "uuid", key: "fk", fkTarget: "orgs.id"}
    ]}
  ]}],
  [{id: "api", name: "AuthService"}],
  [{id: "signup", name: "Signup", operations: [{actor: "api", target: "users", op: "write", label: "INSERT user"}]}],
  "Data Model"
)`;
    const { host, events } = await mount(doc);
    expect(host.textContent).toContain("Postgres");
    expect(host.textContent).toContain("INSERT user");
    const schemaBtn = [...host.querySelectorAll("button")].find((b) => b.textContent?.includes("schema ↗"));
    await act(async () => schemaBtn!.click());
    expect(events.at(-1)).toMatchObject({ type: "OpenFile", params: { path: "db/schema.sql", line: 1 } });
  });

  it("FlowTour renders ELK graph, steps through captions and emits OpenFile on node ref", async () => {
    const doc = `root = Stack([ft])
ft = FlowTour(
  [
    {id: "ui", label: "Canvas", kind: "container", ref: {path: "src/Canvas.tsx", line: 1}},
    {id: "svc", label: "Service", kind: "component"}
  ],
  [{from: "ui", to: "svc", label: "show"}],
  [
    {caption: "Frame arrives", focus: ["ui"], moves: [{from: "ui", to: "svc", label: "show"}]},
    {caption: "Rendered", focus: ["svc"]}
  ],
  null,
  null,
  "right",
  "Canvas Pipeline"
)`;
    const { host, events } = await mount(doc);
    expect(host.textContent).toContain("Canvas Pipeline");
    expect(host.textContent).toContain("Frame arrives");
    const nextBtn = [...host.querySelectorAll("button")].find((b) => b.getAttribute("title") === "Next step");
    await act(async () => nextBtn!.click());
    expect(host.textContent).toContain("Rendered");
    const nodeEl = host.querySelector<SVGGElement>(".myair-ft-node");
    await act(async () => nodeEl!.dispatchEvent(new MouseEvent("click", { bubbles: true })));
    expect(events.at(-1)).toMatchObject({ type: "OpenFile", params: { path: "src/Canvas.tsx", line: 1 } });
  });

  it("FlowTour wraps long labels, suppresses colliding static edge labels and supports zoom controls", async () => {
    expect(wrapNodeLabel("Modale tokenów (McpRestrictionPicker)")).toEqual([
      "Modale tokenów",
      "(McpRestrictionPicker)",
    ]);
    const doc = `root = Stack([ft])
ft = FlowTour(
  [
    {id: "a", label: "ApiTokenValidationService", kind: "component"},
    {id: "b", label: "McpToolSettings (katalog)", kind: "component"}
  ],
  [{from: "a", to: "b", label: "SelectionError"}],
  [
    {caption: "Validate selection", focus: ["a", "b"], moves: [{from: "a", to: "b", label: "selekcja"}]},
    {caption: "Idle", focus: ["b"]}
  ],
  null,
  null,
  "right",
  "Zoomable Tour"
)`;
    const { host } = await mount(doc);
    // Full wrapped label is present without 20-char truncation.
    expect(host.textContent).toContain("ApiTokenValidation");
    expect(host.textContent).toContain("Service");
    // Step 1 has an active move label ("selekcja"), so colliding static edge label ("SelectionError") is hidden.
    expect(host.textContent).toContain("selekcja");
    expect(host.textContent).not.toContain("SelectionError");
    // Step 2 has no active move, so static edge label reappears.
    const nextBtn = [...host.querySelectorAll("button")].find((b) => b.getAttribute("title") === "Next step");
    await act(async () => nextBtn!.click());
    expect(host.textContent).toContain("SelectionError");

    // Zoom controls update zoom percentage and SVG dimensions.
    const zoomIn = host.querySelector<HTMLButtonElement>('button[aria-label="Zoom in"]');
    const zoomPct = host.querySelector<HTMLButtonElement>(".myair-flowtour-zoom-pct");
    expect(zoomPct?.textContent).toBe("100%");
    const svg = host.querySelector<SVGSVGElement>(".myair-flowtour-svg")!;
    const initialW = Number(svg.getAttribute("width"));
    await act(async () => zoomIn!.click());
    expect(zoomPct?.textContent).toBe("118%");
    expect(Number(svg.getAttribute("width"))).toBeGreaterThan(initialW);
    await act(async () => zoomPct!.click());
    expect(zoomPct?.textContent).toBe("100%");
  });
});
