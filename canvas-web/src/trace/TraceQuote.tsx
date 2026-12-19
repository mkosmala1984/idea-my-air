// TraceQuote component view: verified verbatim quote from a local Claude Code transcript with an expandable Trace Peek Drawer.
import { createContext, useContext, useState } from "react";
import { useTriggerAction } from "@openuidev/react-lang";
import type { WireTraceSnippet } from "../protocol";

/** Resolved trace quotes pushed by the plugin in `ShowCall.traces`, keyed by `<session>#<event>`. */
export const TraceSnippetsContext = createContext<Record<string, WireTraceSnippet>>({});

export interface TraceQuoteProps {
  session: string;
  event: number;
  quote: string;
  label?: string;
}

/** Lookup key matching Kotlin `traceAnchorKey(session, event)`. */
export function traceAnchorKey(session: string, event: number): string {
  return `${session}#${event}`;
}

/** Splits [text] into [before, match, after] around [quote] using whitespace-normalized matching; null if absent. */
export function highlightQuoteSpan(text: string, quote: string): [string, string, string] | null {
  const needle = quote.trim().replace(/\s+/g, " ");
  if (!needle) return null;
  const words = needle.split(" ").map((w) => w.replace(/[.*+?^${}()|[\]\\]/g, "\\$&"));
  const re = new RegExp(words.join("\\s+"));
  const m = re.exec(text);
  if (!m) return null;
  return [text.slice(0, m.index), m[0], text.slice(m.index + m[0].length)];
}

export function TraceQuoteView({ props }: { props: TraceQuoteProps }) {
  const trigger = useTriggerAction();
  const traces = useContext(TraceSnippetsContext);
  const key = traceAnchorKey(props.session, props.event);
  const snippet = traces[key];
  const [open, setOpen] = useState(false);

  const openSession = () => {
    trigger("", undefined, { steps: [{ type: "custom_action", name: "OpenSession", params: { session: props.session } }] });
  };

  const failed = snippet?.error != null;
  const shortSession = props.session.slice(0, 8);
  const displayQuote = props.label ?? props.quote;

  return (
    <div className="myair-tracequote">
      <button
        type="button"
        className={`myair-tracequote-trigger${failed ? " myair-tracequote-failed" : ""}`}
        aria-expanded={open}
        onClick={() => setOpen((o) => !o)}
        title={failed ? snippet.error! : `Session ${shortSession} · event #${props.event} (click to inspect turn)`}
      >
        <span className="myair-tracequote-mark" aria-hidden="true">“</span>
        <span className="myair-tracequote-text">{displayQuote}</span>
        <span className="myair-tracequote-mark" aria-hidden="true">”</span>
        <span className="myair-tracequote-meta">
          {snippet?.turnIndex != null ? `turn ${snippet.turnIndex}` : `#${props.event}`}
          {failed ? " · unverified" : ""}
        </span>
      </button>

      {open ? (
        <div className="myair-trace-drawer">
          <div className="myair-trace-drawer-head">
            <strong>{snippet?.sessionTitle ?? `Session ${shortSession}`}</strong>
            <span className="myair-diag-meta">
              {shortSession} · event #{props.event}{snippet?.turnIndex != null ? ` · turn ${snippet.turnIndex}` : ""}
            </span>
            <span className="myair-tour-spacer" />
            <button type="button" className="myair-tour-btn myair-tour-btn-active" onClick={openSession}>
              Open Session ↗
            </button>
            <button type="button" className="myair-tour-btn" onClick={() => setOpen(false)} aria-label="Close">×</button>
          </div>

          {!snippet ? (
            <div className="myair-codepeek-notice">Transcript preview unavailable (open in a My Air canvas tab to load locally).</div>
          ) : snippet.error ? (
            <div className="myair-codepeek-notice myair-codepeek-error">{snippet.error}</div>
          ) : (
            <div className="myair-trace-drawer-body">
              {snippet.userPrompt ? (
                <div className="myair-trace-bubble myair-trace-user">
                  <div className="myair-trace-role">User</div>
                  <div className="myair-trace-content">
                    <HighlightedText text={snippet.userPrompt} quote={snippet.citedKind === "user" ? props.quote : null} />
                  </div>
                </div>
              ) : null}

              {snippet.workSummary && snippet.workSteps.length > 0 ? (
                <details className="myair-trace-work" open={snippet.citedKind === "tool"}>
                  <summary>{snippet.workSummary}</summary>
                  <ul>
                    {snippet.workSteps.map((step, i) => (
                      <li key={i}>
                        <HighlightedText text={step} quote={snippet.citedKind === "tool" ? props.quote : null} />
                      </li>
                    ))}
                  </ul>
                </details>
              ) : null}

              {snippet.replyText ? (
                <div className="myair-trace-bubble myair-trace-assistant">
                  <div className="myair-trace-role">Assistant</div>
                  <div className="myair-trace-content">
                    <HighlightedText text={snippet.replyText} quote={snippet.citedKind === "assistant" ? props.quote : null} />
                  </div>
                </div>
              ) : snippet.citedText && snippet.citedKind !== "user" ? (
                <div className="myair-trace-bubble">
                  <div className="myair-trace-role">{snippet.citedKind ?? "Event"}</div>
                  <div className="myair-trace-content">
                    <HighlightedText text={snippet.citedText} quote={props.quote} />
                  </div>
                </div>
              ) : null}
            </div>
          )}
        </div>
      ) : null}
    </div>
  );
}

function HighlightedText({ text, quote }: { text: string; quote: string | null }) {
  if (!quote) return <>{text}</>;
  const span = highlightQuoteSpan(text, quote);
  if (!span) return <>{text}</>;
  return (
    <>
      {span[0]}
      <mark className="myair-trace-highlight">{span[1]}</mark>
      {span[2]}
    </>
  );
}
