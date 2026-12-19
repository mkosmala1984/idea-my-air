// OpenUI component definitions for Phase 2 architecture & code-linked diagrams.
import { createElement } from "react";
import { z } from "zod/v4";
import { defineComponent } from "@openuidev/react-lang";
import { SourceRefSchema } from "../code/anchor";
import { SequenceDiagramView } from "./SequenceDiagram";
import { CallStackDiffView } from "./CallStackDiff";
import { DatabaseLensView } from "./DatabaseLens";
import { FlowTourView } from "./FlowTour";

export const SequenceDiagram = defineComponent({
  name: "SequenceDiagram",
  props: z.object({
    actors: z.array(
      z.object({
        id: z.string(),
        label: z.string(),
        kind: z.enum(["person", "service", "database", "queue", "external"]).optional(),
      }),
    ),
    steps: z.array(
      z.object({
        from: z.string(),
        to: z.string(),
        label: z.string(),
        kind: z.enum(["call", "return", "async"]).optional(),
        note: z.string().optional(),
        ref: SourceRefSchema.optional(),
      }),
    ),
    title: z.string().optional(),
  }),
  description:
    "Interactive sequence diagram with actor lifelines and message arrows. Clicking any step opens a synchronized Guided Tour panel " +
    "showing its note and live CodePeek excerpt (when ref is set) with Prev/Next stepping and Open-in-IDE.",
  component: ({ props }) => createElement(SequenceDiagramView, { props }),
});

export const CallStackDiff = defineComponent({
  name: "CallStackDiff",
  props: z.object({
    frames: z.array(
      z.object({
        id: z.string(),
        name: z.string(),
        parent: z.string().optional(),
        status: z.enum(["unchanged", "added", "removed", "modified"]).optional(),
        via: z.enum(["call", "async", "callback", "rpc", "event"]).optional(),
        detail: z.string().optional(),
        ref: SourceRefSchema.optional(),
        callSite: SourceRefSchema.optional(),
      }),
    ),
    title: z.string().optional(),
  }),
  description:
    "Indented call-tree diff comparing base vs head call stacks with status markers (added/removed/modified), clickable call-site via badges " +
    "(callSite) and clickable function definitions (ref), plus a Changed-only filter.",
  component: ({ props }) => createElement(CallStackDiffView, { props }),
});

export const DatabaseLens = defineComponent({
  name: "DatabaseLens",
  props: z.object({
    stores: z.array(
      z.object({
        id: z.string(),
        name: z.string(),
        kind: z.enum(["relational", "document", "kv"]).optional(),
        collections: z.array(
          z.object({
            id: z.string(),
            name: z.string(),
            fields: z.array(
              z.object({
                name: z.string(),
                type: z.string().optional(),
                key: z.enum(["pk", "fk"]).optional(),
                fkTarget: z.string().optional(),
                example: z.string().optional(),
              }),
            ),
            ref: SourceRefSchema.optional(),
          }),
        ),
      }),
    ),
    actors: z.array(z.object({ id: z.string(), name: z.string() })).optional(),
    cases: z.array(
      z.object({
        id: z.string(),
        name: z.string(),
        description: z.string().optional(),
        operations: z.array(
          z.object({
            actor: z.string(),
            target: z.string(),
            op: z.enum(["read", "write", "delete"]),
            label: z.string().optional(),
            ref: SourceRefSchema.optional(),
          }),
        ),
      }),
    ).optional(),
    title: z.string().optional(),
  }),
  description:
    "ERD and data-flow lens for relational, document or KV stores: renders tables/collections with PK/FK badges, toggleable example values, " +
    "schema code links (ref), and a use-case switcher highlighting actor read/write/delete operations.",
  component: ({ props }) => createElement(DatabaseLensView, { props }),
});

export const FlowTour = defineComponent({
  name: "FlowTour",
  props: z.object({
    nodes: z.array(
      z.object({
        id: z.string(),
        label: z.string(),
        kind: z.enum(["person", "system", "container", "component", "database", "queue", "external"]).optional(),
        tag: z.string().optional(),
        group: z.string().optional(),
        ref: SourceRefSchema.optional(),
      }),
    ),
    edges: z.array(
      z.object({
        id: z.string().optional(),
        from: z.string(),
        to: z.string(),
        label: z.string().optional(),
        dashed: z.boolean().optional(),
        ref: SourceRefSchema.optional(),
      }),
    ),
    steps: z.array(
      z.object({
        caption: z.string(),
        focus: z.array(z.string()).optional(),
        moves: z.array(
          z.object({
            from: z.string(),
            to: z.string(),
            label: z.string().optional(),
            reply: z.boolean().optional(),
            failed: z.boolean().optional(),
          }),
        ).optional(),
        ref: SourceRefSchema.optional(),
        scenario: z.string().optional(),
      }),
    ),
    groups: z.array(
      z.object({
        id: z.string(),
        label: z.string(),
        color: z.enum(["blue", "green", "amber", "purple", "gray"]).optional(),
      }),
    ).optional(),
    scenarios: z.array(z.object({ id: z.string(), label: z.string() })).optional(),
    direction: z.enum(["right", "down"]).optional(),
    title: z.string().optional(),
  }),
  description:
    "Stepped architecture and data-flow diagram automatically laid out with ELK: supports C4 node kinds, dashed groups, scenarios, " +
    "Play/Pause/Prev/Next controls, animated token moves (call/reply/failed), focus dimming, and synchronized CodePeek per step.",
  component: ({ props }) => createElement(FlowTourView, { props }),
});
