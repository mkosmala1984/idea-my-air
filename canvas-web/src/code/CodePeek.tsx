// CodePeek component view: live syntax-highlighted repository excerpt with Open-in-IDE, stale detection, Copy, and per-line comments.
import { createContext, Fragment, useContext, useState } from "react";
import { useTriggerAction } from "@openuidev/react-lang";
import type { WireSnippet } from "../protocol";
import { formatSourceRef, openFileParams, sourceAnchorKey, type SourceRef } from "./anchor";
import { tokenizeLine } from "./highlight";

/** Resolved snippets pushed by the plugin in `ShowCall.snippets`, keyed by `sourceAnchorKey`. */
export const CodeSnippetsContext = createContext<Record<string, WireSnippet>>({});

export interface CodePeekProps {
  path: string;
  startLine?: number;
  endLine?: number;
  side?: "head" | "base";
  title?: string;
  symbol?: string;
}

/** The message and context a CodePeek line comment sends (`@ToAssistant`). */
export function codePeekCommentAction(path: string, lineNumber: number, code: string, side: "head" | "base", comment: string) {
  return {
    message: `${path}:${lineNumber} ${comment}`,
    context: { file: path, line: lineNumber, side, code, comment },
  };
}

export function CodePeekView({ props }: { props: CodePeekProps }) {
  const trigger = useTriggerAction();
  const snippets = useContext(CodeSnippetsContext);
  const side = props.side ?? "head";
  const key = sourceAnchorKey(props.path, props.startLine, props.endLine, side, props.symbol);
  const snippet = snippets[key];
  const [collapsed, setCollapsed] = useState(false);
  const [commentLine, setCommentLine] = useState<{ num: number; text: string } | null>(null);

  const ref: SourceRef = {
    path: props.path,
    line: snippet?.startLine ?? props.startLine,
    endLine: snippet?.endLine ?? props.endLine,
    side,
    symbol: props.symbol,
  };
  const displayRef = formatSourceRef(ref);

  const open = (lineOverride?: number) => {
    const target: SourceRef = lineOverride != null
      ? { path: props.path, line: lineOverride, side }
      : ref;
    trigger("", undefined, { steps: [{ type: "custom_action", name: "OpenFile", params: openFileParams(target) }] });
  };

  const copyCode = () => {
    if (!snippet?.lines) return;
    trigger("", undefined, { steps: [{ type: "custom_action", name: "CopyToClipboard", params: { text: snippet.lines.join("\n") } }] });
  };

  const startLine = snippet?.startLine ?? props.startLine ?? 1;

  return (
    <div
      className="myair-codepeek"
      data-canvas-section={props.title ? `${props.title} (${displayRef})` : displayRef}
      data-codepeek-path={props.path}
      data-codepeek-start={startLine}
      data-codepeek-side={side}
    >
      <div className="myair-codepeek-header">
        <button type="button" className="myair-codepeek-toggle" aria-expanded={!collapsed} onClick={() => setCollapsed((c) => !c)}
          title={collapsed ? "Expand code excerpt" : "Collapse code excerpt"}>
          {collapsed ? "▸" : "▾"}
        </button>
        <button type="button" className="myair-fileref myair-codepeek-path" title={`Open ${displayRef} in the IDE`} onClick={() => open()}>
          {displayRef}
        </button>
        {props.title ? <span className="myair-codepeek-title">{props.title}</span> : null}
        {side === "base" ? <span className="myair-codepeek-badge myair-codepeek-badge-base">base</span> : null}
        {snippet?.stale ? (
          <span className="myair-codepeek-badge myair-codepeek-badge-stale" title="This source range changed on disk since the frame was created">
            Changed since frame
          </span>
        ) : null}
        <span className="myair-codepeek-spacer" />
        {snippet?.lines ? (
          <button type="button" className="myair-codepeek-btn" onClick={copyCode} title="Copy excerpt">Copy</button>
        ) : null}
        <button type="button" className="myair-codepeek-btn" onClick={() => open()} title="Open in IDE editor">Open</button>
      </div>

      {collapsed ? null : !snippet ? (
        <div className="myair-codepeek-notice">Code excerpt unavailable (open in a My Air canvas tab to load from the repository).</div>
      ) : snippet.error ? (
        <div className="myair-codepeek-notice myair-codepeek-error">{snippet.error}</div>
      ) : (
        <div className="myair-codepeek-body">
          <table className="myair-codepeek-table">
            <colgroup>
              <col className="myair-codepeek-col-num" />
              <col />
            </colgroup>
            <tbody>
              {(snippet.lines ?? []).map((lineText, idx) => {
                const lineNum = startLine + idx;
                const tokens = tokenizeLine(lineText, props.path);
                return (
                  <Fragment key={lineNum}>
                    <tr data-codepeek-line={lineNum}>
                      <td className="myair-codepeek-num">
                        <button type="button" className="myair-codepeek-comment-btn" title="Comment on this line"
                          aria-label={`Comment on line ${lineNum}`} onClick={() => setCommentLine({ num: lineNum, text: lineText })}>+</button>
                        <button type="button" className="myair-codepeek-num-btn" title={`Open line ${lineNum} in IDE`}
                          onClick={() => open(lineNum)}>{lineNum}</button>
                      </td>
                      <td className="myair-codepeek-code">
                        {tokens.length === 0 ? "\u00a0" : tokens.map((tok, t) =>
                          tok.kind === "plain" ? tok.text : <span key={t} className={`myair-tok-${tok.kind}`}>{tok.text}</span>
                        )}
                      </td>
                    </tr>
                    {commentLine?.num === lineNum ? (
                      <tr className="myair-diff-comment-row">
                        <td colSpan={2}>
                          <PeekCommentBox path={props.path} lineNum={lineNum} code={lineText} side={side}
                            trigger={trigger} onDone={() => setCommentLine(null)} />
                        </td>
                      </tr>
                    ) : null}
                  </Fragment>
                );
              })}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
}

function PeekCommentBox(p: {
  path: string; lineNum: number; code: string; side: "head" | "base";
  trigger: ReturnType<typeof useTriggerAction>; onDone: () => void;
}) {
  const [text, setText] = useState("");
  const send = () => {
    if (!text.trim()) return;
    const { message, context } = codePeekCommentAction(p.path, p.lineNum, p.code, p.side, text.trim());
    p.trigger(message, undefined, { steps: [{ type: "continue_conversation", message, context }] });
    p.onDone();
  };
  return (
    <div className="myair-diff-comment">
      <div className="myair-diff-comment-where">{p.path}:{p.lineNum}{p.side === "base" ? " (base)" : ""}</div>
      <textarea autoFocus rows={3} value={text} placeholder="Comment for the agent; Ctrl+Enter sends"
        onChange={(e) => setText(e.target.value)}
        onKeyDown={(e) => {
          if (e.key === "Enter" && (e.ctrlKey || e.metaKey)) send();
          if (e.key === "Escape") p.onDone();
        }} />
      <div className="myair-diff-comment-buttons">
        <button type="button" className="myair-diff-send" disabled={!text.trim()} onClick={send}>Send to agent</button>
        <button type="button" onClick={p.onDone}>Cancel</button>
      </div>
    </div>
  );
}
