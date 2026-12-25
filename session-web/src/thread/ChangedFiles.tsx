import type { ReactNode } from "react";
import type { ChangedFile, Turn } from "../protocol";
import { useActions } from "../actions";
import { FileIcon } from "../markdown/FileIcon";
import { useFold } from "./folds";
import "./changed-files.css";

/** A list longer than this shows its beginning until asked for the rest. */
const SHORT_LIST = 10;

const PARTIAL = "Commands, subagents or other tools ran too. Files only they changed may be missing.";

/** The files a turn that has ended changed, as one line that opens to the list; [given] stands at the end of that line. */
export function ChangedFiles({ turn, given }: { turn: Turn; given: ReactNode }) {
  const { post } = useActions();
  const [open, toggle] = useFold(`${turn.id}/files`);
  const [all, toggleAll] = useFold(`${turn.id}/files/all`);
  if (turn.changes === null) return null;
  const { files, partial } = turn.changes;
  const long = files.length > SHORT_LIST + 2;
  const counted = files.every((file) => file.added !== null);
  const sum = (side: "added" | "removed") => files.reduce((n, file) => n + file[side]!, 0);
  return (
    <section className="changes" aria-label="Files changed in this turn">
      <div className="line">
        <button type="button" className="fold" aria-expanded={open} onClick={toggle} title={partial ? PARTIAL : "Files Claude changed in this turn"}>
          <span className="arrow" aria-hidden="true" />
          <span>{files.length === 1 ? "1 file changed" : `${files.length} files changed`}</span>
          {counted && <Counts added={sum("added")} removed={sum("removed")} />}
        </button>
        <button type="button" className="quiet" title="Show what this turn changed, in the IDE" onClick={() => post({ type: "openTurnDiff", turn: turn.id, path: null })}>{files.length === 1 ? "Open diff" : "Open all diffs"}</button>
        {given}
      </div>
      {open && (
        <div className="changed">
          <ul>{(long && !all ? files.slice(0, SHORT_LIST) : files).map((file) => <Row key={file.path} turn={turn.id} file={file} />)}</ul>
          {long && <button type="button" className="more" aria-expanded={all} onClick={toggleAll}>{all ? "Show fewer files" : `Show all ${files.length} files`}</button>}
          {partial && <p>{PARTIAL}</p>}
        </div>
      )}
    </section>
  );
}

function Row({ turn, file }: { turn: string; file: ChangedFile }) {
  const { post } = useActions();
  const name = file.shown.lastIndexOf("/") + 1;
  return (
    <li>
      <button type="button" className="changed-file" title={`${file.path}\nShow what this turn changed`} onClick={() => post({ type: "openTurnDiff", turn, path: file.path })}>
        <FileIcon path={file.path} />
        {name > 0 && <span className="dir"><bdi>{file.shown.slice(0, name)}</bdi></span>}
        <span className="name">{file.shown.slice(name)}</span>
      </button>
      {file.state !== "changed" && <span className="state">{file.state === "created" ? "new" : "deleted"}</span>}
      {file.added !== null && <Counts added={file.added} removed={file.removed!} />}
      {file.state !== "deleted" && <button type="button" className="quiet" aria-label={`Open file ${file.shown}`} onClick={() => post({ type: "openFile", path: file.path, line: null })}>Open file</button>}
    </li>
  );
}

function Counts({ added, removed }: { added: number; removed: number }) {
  return (
    <span className="counts">
      <span className="added" title="Lines added">+{added}</span>{" "}
      <span className="removed" title="Lines removed">−{removed}</span>
    </span>
  );
}
