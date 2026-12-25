import type { ToolItem } from "../protocol";
import { findsInput, findsSummary, inputPart, inputText, placeOf } from "../find/segments";
import { useActions } from "../actions";
import { CopyButton } from "./CopyButton";
import { DiffView } from "./DiffView";
import { useFold } from "./folds";
import { CutImages, ResultText, StepImages } from "./PromptImages";
import { showsInThread } from "./work";

const STATE_WORDS = { running: "running", done: null, error: "failed", denied: "denied" } as const;

/** One tool call: a line that opens to its input and result. */
export function Step({ turn, tool }: { turn: string; tool: ToolItem }) {
  const [open, toggle] = useFold(`${turn}/${tool.id}`);
  const state = STATE_WORDS[tool.state];
  return (
    <div className={`step ${tool.state}`}>
      <div className="line">
        <button type="button" className="fold" aria-expanded={open} onClick={toggle}>
          <span className="arrow" aria-hidden="true" />
          <b title={tool.name}>{tool.name}</b>
          <span className="mono summary" data-find={findsSummary(tool) ? placeOf(`step ${tool.id}`, "summary") : undefined}>{tool.summary}</span>
          {state && <span className="mark">{state}</span>}
        </button>
        <StepImages turn={turn} tool={tool} />
      </div>
      {open && <StepBody turn={turn} tool={tool} />}
    </div>
  );
}

function StepBody({ turn, tool }: { turn: string; tool: ToolItem }) {
  const { post } = useActions();
  const path = tool.input.file_path;
  const line = tool.input.offset;
  const place = (part: string) => placeOf(`step ${tool.id}`, part);
  return (
    <div className="step-body">
      {typeof path === "string" && path !== "" && (
        <button type="button" onClick={() => post({ type: "openFile", path, line: typeof line === "number" ? line : null })}>Open file</button>
      )}
      <div className="label">Input</div>
      <dl>
        {Object.entries(tool.input).map(([name, value]) => (
          <div key={name}><dt>{name}</dt><dd className="mono" data-find={findsInput(tool, name) ? place(inputPart(name)) : undefined}>{inputText(value)}</dd></div>
        ))}
      </dl>
      {tool.patch && <DiffView turn={turn} item={tool.id} patch={tool.patch} find={showsInThread(tool) ? undefined : place("patch")} />}
      {tool.result !== null && (
        <>
          <div className="label">Result <CopyButton text={tool.result} label="Copy result" /></div>
          <pre className="result" data-find={tool.result === "" ? undefined : place("result")}>{tool.result === "" ? "(empty)" : <ResultText turn={turn} tool={tool} />}</pre>
          {tool.truncated && <div className="label">Cut: the rest of the result is not shown <CutImages turn={turn} tool={tool} /></div>}
        </>
      )}
    </div>
  );
}
