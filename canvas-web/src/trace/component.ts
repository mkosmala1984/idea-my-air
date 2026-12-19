// OpenUI component definition for TraceQuote.
import { createElement } from "react";
import { z } from "zod/v4";
import { defineComponent } from "@openuidev/react-lang";
import { TraceQuoteView } from "./TraceQuote";

export const TraceQuote = defineComponent({
  name: "TraceQuote",
  props: z.object({
    session: z.string(),
    event: z.number().int().min(0),
    quote: z.string(),
    label: z.string().optional(),
  }),
  description:
    "Verified verbatim quote from a local Claude Code session transcript (read event indices via my_air_trace_read). " +
    "My Air verifies the quote against the local JSONL transcript on write; clicking opens a Trace Peek drawer showing the enclosing turn, " +
    "tool summary and an Open Session button.",
  component: ({ props }) => createElement(TraceQuoteView, { props }),
});
