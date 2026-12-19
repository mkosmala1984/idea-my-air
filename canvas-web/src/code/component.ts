// OpenUI component definition for CodePeek.
import { createElement } from "react";
import { z } from "zod/v4";
import { defineComponent } from "@openuidev/react-lang";
import { CodePeekView } from "./CodePeek";

export const CodePeek = defineComponent({
  name: "CodePeek",
  props: z.object({
    path: z.string(),
    startLine: z.number().int().positive().optional(),
    endLine: z.number().int().positive().optional(),
    side: z.enum(["head", "base"]).optional(),
    title: z.string().optional(),
    symbol: z.string().optional(),
  }),
  description:
    "Live syntax-highlighted source code excerpt loaded from the repository by My Air (up to 120 lines; default 40 lines when only startLine is given). " +
    "Shows line numbers that open the file in the IDE, per-line comment buttons (+), and a warning badge if the file changed since the frame was shown. " +
    "Use side 'base' to show the branch's merge-base revision. Prefer CodePeek over pasting static code blocks when referencing real repository code.",
  component: ({ props }) => createElement(CodePeekView, { props }),
});
