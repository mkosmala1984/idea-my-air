import type { Patch } from "../protocol";
import { useActions } from "../actions";
import { useFold } from "./folds";

/** A diff longer than this shows its beginning until asked for the rest. */
export const SHORT_LINES = 18;
export const isLongDiff = (rows: number) => rows > SHORT_LINES + 4;

interface Row { sign: string; text: string; number: number | null }

/** The patch's lines, numbered as in the file they are in (a removed line in the old one), hunks parted by a null. */
export function rowsOf(patch: Patch): (Row | null)[] {
  return patch.hunks.flatMap((hunk, i) => {
    let oldLine = hunk.oldStart;
    let newLine = hunk.newStart;
    const rows = hunk.lines.map((line): Row => {
      const sign = line[0];
      const number = sign === "-" ? oldLine : newLine;
      if (sign !== "+") oldLine++;
      if (sign !== "-") newLine++;
      return { sign, text: line.slice(1), number };
    });
    return i === 0 ? rows : [null, ...rows];
  });
}

/** [find] is the place the search knows it by; the same diff in a step is not searched again. */
export function DiffView({ turn, item, patch, find }: { turn: string; item: string; patch: Patch; find?: string }) {
  const { post } = useActions();
  const rows = rowsOf(patch);
  const long = isLongDiff(rows.length);
  const [all, toggle] = useFold(`${turn}/${item}/diff`);
  const count = (sign: string) => rows.filter((row) => row?.sign === sign).length;
  const name = patch.file.split(/[\\/]/).at(-1)!;
  return (
    <figure className="fig" aria-label={`Edit of ${name}`}>
      <figcaption className="fig-head">
        <b className="mono" title={patch.file}>{name}</b>
        <span className="added" title="Lines added">+{count("+")}</span>
        <span className="removed" title="Lines removed">−{count("-")}</span>
        <span className="gap" />
        <button type="button" onClick={() => post({ type: "openDiff", turn, item })}>Open diff</button>
      </figcaption>
      <div className="diff mono" data-find={find}>
        <div>
          {(long && !all ? rows.slice(0, SHORT_LINES) : rows).map((row, i) =>
            row === null
              ? <div key={i} className="hunk" role="separator">⋯</div>
              : <div key={i} className={row.sign === "+" ? "add" : row.sign === "-" ? "del" : undefined}><span className="number" data-n={row.number} />{row.sign}{row.text}</div>)}
        </div>
      </div>
      {long && <button type="button" className="more" aria-expanded={all} onClick={toggle}>{all ? "Show fewer lines" : `Show all ${rows.length} lines`}</button>}
    </figure>
  );
}
