// The canvas's component library: OpenUI's prebuilt openuiLibrary (root Stack) plus My Air's own components and actions.
// The bundle renders with it and scripts/prompt.ts writes its system prompt, so the two cannot drift apart.
import { createElement } from "react";
import { z } from "zod/v4";
import { defineAction, defineComponent, generatePrompt, useTriggerAction } from "@openuidev/react-lang";
import { openuiLibrary, openuiPromptOptions } from "@openuidev/react-ui/genui-lib";
import { Board, Edge, Frame, Note, Shape } from "./board/components";
import { formatSourceRef, openFileParams, SourceSideSchema } from "./code/anchor";
import { CodePeek } from "./code/component";
import { CallStackDiff, DatabaseLens, FlowTour, SequenceDiagram } from "./diagrams/components";
import { Diff } from "./diff/component";
import { TraceQuote } from "./trace/component";

/** `@OpenFile(path, line?, endLine?, side?, symbol?)`: the plugin opens the file in the IDE's editor (`CanvasCommand.OpenFile`). */
export const OpenFile = defineAction({
  name: "OpenFile",
  description:
    "Opens a file in the IDE's editor, at the given 1-based line (or line..endLine range, highlighted) when set. " +
    "side: 'head' (default), 'base' (merge-base revision), or 'diff' (branch diff against base). " +
    "symbol: optional class/function name resolved via IntelliJ PSI. " +
    "The path is relative to the canvas's working directory, or absolute; files outside the project are refused.",
  params: z.object({
    path: z.string(),
    line: z.number().int().positive().optional(),
    endLine: z.number().int().positive().optional(),
    side: SourceSideSchema.optional(),
    symbol: z.string().optional(),
  }),
});

/** `@CopyToClipboard(text)`: the plugin copies the text to the system clipboard (`CanvasCommand.Copy`). */
export const CopyToClipboard = defineAction({
  name: "CopyToClipboard",
  description: "Copies the given text to the user's clipboard, e.g. a command, a path or a snippet the user may want to paste.",
  params: z.object({ text: z.string() }),
});

/** `@OpenSession(session)`: the plugin opens or focuses the Claude Code session tab in My Air (`CanvasCommand.OpenSession`). */
export const OpenSession = defineAction({
  name: "OpenSession",
  description: "Opens or focuses a Claude Code session in My Air by its session id (full or unique prefix).",
  params: z.object({ session: z.string() }),
});

const FileRefProps = z.object({
  path: z.string(),
  line: z.number().int().positive().optional(),
  label: z.string().optional(),
  endLine: z.number().int().positive().optional(),
  side: SourceSideSchema.optional(),
  symbol: z.string().optional(),
});

/** What a FileRef shows: its label, else `path:line-endLine` (and side/symbol), else the path. */
export function fileRefText(props: z.infer<typeof FileRefProps>): string {
  return formatSourceRef(
    { path: props.path, line: props.line, endLine: props.endLine, side: props.side, symbol: props.symbol },
    props.label,
  );
}

/** `FileRef(path, line?, label?, endLine?, side?, symbol?)`: a link to a file of the project; a click opens it through the OpenFile action. */
export const FileRef = defineComponent({
  name: "FileRef",
  props: FileRefProps,
  description:
    "A link to a file of the project, shown as the label or as path:line(-endLine); a click opens the file in the IDE at that line/range " +
    "(same as @OpenFile; supports side 'head'|'base'|'diff' and PSI symbol). Use it wherever a finding points at code.",
  component: ({ props }) => {
    const triggerAction = useTriggerAction();
    const ref = { path: props.path, line: props.line, endLine: props.endLine, side: props.side, symbol: props.symbol };
    const params = openFileParams(ref);
    return createElement(
      "button",
      {
        type: "button",
        className: "myair-fileref",
        title: formatSourceRef(ref),
        // An ActionPlan step: triggerAction ignores a library action passed as a bare {type, params}.
        onClick: () => triggerAction("", undefined, { steps: [{ type: "custom_action", name: "OpenFile", params }] }),
      },
      fileRefText(props),
    );
  },
});

/** The library the canvas renders with; created at module scope, as parsers memoize by library identity. */
export const canvasLibrary = openuiLibrary.extend({
  // Stack's children take any component; Card's children are a union, which FileRef, CodePeek, Diff and the diagram components join.
  components: {
    add: [
      { component: FileRef, slots: ["Card.children"] },
      { component: CodePeek, slots: ["Card.children", "TabItem.content", "AccordionItem.content"] },
      { component: TraceQuote, slots: ["Card.children", "TabItem.content", "AccordionItem.content"] },
      { component: Diff, slots: ["Card.children", "TabItem.content", "AccordionItem.content"] },
      { component: SequenceDiagram, slots: ["Card.children", "TabItem.content", "AccordionItem.content"] },
      { component: CallStackDiff, slots: ["Card.children", "TabItem.content", "AccordionItem.content"] },
      { component: DatabaseLens, slots: ["Card.children", "TabItem.content", "AccordionItem.content"] },
      { component: FlowTour, slots: ["Card.children", "TabItem.content", "AccordionItem.content"] },
      Board,
      Shape,
      Note,
      Frame,
      Edge,
    ],
  },
  actions: { add: [OpenFile, CopyToClipboard, OpenSession] },
});

/** The OpenUI system prompt of canvasLibrary, shipped as `src/main/resources/canvas/system-prompt.txt`. */
export function systemPrompt(): string {
  const spec = canvasLibrary.toSpec();
  return generatePrompt({
    ...spec,
    ...openuiPromptOptions,
    componentGroups: [
      ...(spec.componentGroups ?? []),
      {
        name: "Diagrams",
        components: ["SequenceDiagram", "CallStackDiff", "DatabaseLens", "FlowTour"],
      },
    ],
  });
}
