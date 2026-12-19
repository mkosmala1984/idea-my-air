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
});
