import { CopyButton } from "../thread/CopyButton";

/** A block that is wrong: what is wrong with it, and its source as it was written. */
export function Undrawable({ kind, code, at, error }: { kind: "chart" | "diagram"; code: string; at: number; error: string }) {
  return (
    <figure className="fig" aria-label={`A ${kind} that could not be drawn`}>
      <figcaption className="fig-head"><span>{kind}</span><span className="gap" /><CopyButton text={code} /></figcaption>
      <div className="fig-error"><b>Not drawn:</b> {error}</div>
      <pre className="code" data-at={at}><code>{code}</code></pre>
    </figure>
  );
}
