import { CopyButton } from "../thread/CopyButton";

/** A block that is wrong: what is wrong with it, and its source as it was written. */
export function Undrawable({ kind, code, error }: { kind: "chart" | "diagram"; code: string; error: string }) {
  return (
    <figure className="fig" aria-label={`A ${kind} that could not be drawn`}>
      <figcaption className="fig-head"><span>{kind}</span><span className="gap" /><CopyButton text={code} /></figcaption>
      <div className="fig-error"><b>Not drawn:</b> {error}</div>
      <pre className="code"><code>{code}</code></pre>
    </figure>
  );
}
