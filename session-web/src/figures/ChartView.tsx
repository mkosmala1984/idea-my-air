import { useEffect, useLayoutEffect, useMemo, useRef, useState, type CSSProperties, type KeyboardEvent, type PointerEvent } from "react";
import { useActions } from "../actions";
import { CodeBlock, type Fence } from "../markdown/fences";
import { CopyButton } from "../thread/CopyButton";
import { useFold } from "../thread/folds";
import { ChartError, parseChart, type Chart, type Plot, type Stat } from "./chart";
import { exactly, labelled, shortly, ticks, withUnit } from "./scale";
import { Undrawable } from "./Undrawable";

export function ChartView(fence: Fence) {
  const { code, closed, at } = fence;
  const chart = useMemo(() => (closed ? read(code) : null), [code, closed]);
  if (!chart) return <CodeBlock {...fence} />;
  if (chart instanceof ChartError) return <Undrawable kind="chart" code={code} at={at} error={chart.message} />;
  return chart.type === "stat" ? <StatFigure stat={chart} code={code} at={at} /> : <PlotFigure plot={chart} code={code} at={at} />;
}

function read(code: string): Chart | ChartError {
  try {
    return parseChart(code);
  } catch (error) {
    if (error instanceof ChartError) return error;
    throw error;
  }
}

const tableFold = (code: string) => `table of ${code}`;
const headOf = (series: string | null, { unit }: Plot) => `${series ?? "Value"}${unit ? `, ${unit}` : ""}`;

/** The words of a chart in their order, those of [cells] in its table where [fold] opens one; null for a block that is no chart. */
export function chartWords(code: string): { title: string; cells: string[]; fold: string | null } | null {
  const chart = read(code);
  if (chart instanceof ChartError) return null;
  if (chart.type === "stat") return { title: chart.title ?? "", cells: chart.tiles.flatMap((tile) => [tile.label, withUnit(exactly(tile.value), tile.unit)]), fold: null };
  const rows = chart.rows.flatMap((row) => [row.label, ...row.values.map((value) => (value === null ? "–" : exactly(value)))]);
  return { title: chart.title ?? NAMES[chart.type], cells: [...chart.series.map((name) => headOf(name, chart)), ...rows], fold: tableFold(code) };
}

const NAMES = { bar: "Bar chart", line: "Line chart", stat: "Figures" };

const color = (series: number): CSSProperties => ({ "--series": `var(--series-${series + 1})` }) as CSSProperties;

function StatFigure({ stat, code, at }: { stat: Stat; code: string; at: number }) {
  return (
    <figure className="fig chart" data-at={at} aria-label={stat.title ?? NAMES.stat}>
      <figcaption className="fig-head">{stat.title ? <b>{stat.title}</b> : <span>{NAMES.stat}</span>}<span className="gap" /><CopyButton text={code} /></figcaption>
      <dl className="tiles">
        {stat.tiles.map((tile, i) => <div key={i}><dt>{tile.label}</dt><dd>{withUnit(exactly(tile.value), tile.unit)}</dd></div>)}
      </dl>
    </figure>
  );
}

function PlotFigure({ plot, code, at }: { plot: Plot; code: string; at: number }) {
  const [table, toggle] = useFold(tableFold(code));
  const name = plot.title ?? NAMES[plot.type];
  return (
    <figure className="fig chart" data-at={at} aria-label={name}>
      <figcaption className="fig-head">
        <b>{name}</b>
        {plot.unit && <span>{plot.unit}</span>}
        <span className="gap" />
        <button type="button" aria-pressed={table} onClick={toggle}>{table ? "Chart" : "Table"}</button>
        <CopyButton text={code} />
      </figcaption>
      {table ? <PlotTable plot={plot} /> : (
        <>
          {plot.series.length > 1 && <ul className={plot.type === "line" ? "legend strokes" : "legend"}>{plot.series.map((s, i) => <li key={i} style={color(i)}>{s}</li>)}</ul>}
          <Interactive plot={plot} />
        </>
      )}
    </figure>
  );
}

function PlotTable({ plot }: { plot: Plot }) {
  return (
    <div className="table">
      <table>
        <thead><tr><td /><>{plot.series.map((name, i) => <th key={i} scope="col">{headOf(name, plot)}</th>)}</></tr></thead>
        <tbody>{plot.rows.map((row, r) => <tr key={r}><th scope="row">{row.label}</th>{row.values.map((v, i) => <td key={i}>{v === null ? "–" : exactly(v)}</td>)}</tr>)}</tbody>
      </table>
    </div>
  );
}

/** The plot with its tooltip: the pointer picks the nearest row, and so do the arrow keys. */
function Interactive({ plot }: { plot: Plot }) {
  const { announce } = useActions();
  const [picked, setPicked] = useState<{ row: number; x: number; y: number } | null>(null);
  const area = useRef<HTMLDivElement>(null);
  const last = plot.rows.length - 1;

  const point = (event: PointerEvent) => {
    const row = rowAt(plot, area.current!, event);
    setPicked(row === null ? null : { row, x: event.clientX, y: event.clientY });
  };
  const onKeyDown = (event: KeyboardEvent) => {
    const step = { ArrowRight: 1, ArrowDown: 1, ArrowLeft: -1, ArrowUp: -1 }[event.key];
    if (event.key === "Escape" && picked) setPicked(null);
    else if (step) {
      const row = picked ? Math.min(last, Math.max(0, picked.row + step)) : step > 0 ? 0 : last;
      setPicked({ row, ...placeOf(plot, area.current!, row) });
      announce(`${plot.rows[row].label}: ${readings(plot, row).map((r) => (r.name ? `${r.name} ${r.value}` : r.value)).join(", ")}`);
    } else return;
    event.preventDefault();
  };
  useEffect(() => {
    if (!picked) return;
    const hide = () => setPicked(null);
    addEventListener("scroll", hide, { capture: true, once: true });
    return () => removeEventListener("scroll", hide, { capture: true });
  }, [picked]);

  const Shape = plot.type === "bar" ? Bars : Lines;
  return (
    <div
      ref={area} className="plot" tabIndex={0} role="group" aria-label={`${NAMES[plot.type]}. The arrow keys read its values.`}
      onPointerMove={point} onPointerDown={point} onPointerLeave={() => setPicked(null)} onBlur={() => setPicked(null)} onKeyDown={onKeyDown}
    >
      <Shape plot={plot} picked={picked?.row ?? null} />
      {picked && <Tooltip x={picked.x} y={picked.y} title={plot.rows[picked.row].label} rows={readings(plot, picked.row)} />}
    </div>
  );
}

interface Reading { series: number; name: string | null; value: string }

const readings = (plot: Plot, row: number): Reading[] =>
  plot.series.map((name, series) => {
    const value = plot.rows[row].values[series];
    return { series, name, value: value === null ? "no value" : withUnit(exactly(value), plot.unit) };
  });

const field = (area: Element) => area.querySelector(".field")!.getBoundingClientRect();

function rowAt(plot: Plot, area: HTMLElement, { target, clientX }: PointerEvent): number | null {
  if (plot.type === "bar") {
    const row = (target as Element).closest<HTMLElement>("[data-row]")?.dataset.row;
    return row === undefined ? null : Number(row);
  }
  const { left, width } = field(area);
  return Math.round(Math.min(1, Math.max(0, (clientX - left) / width)) * (plot.rows.length - 1));
}

function placeOf(plot: Plot, area: HTMLElement, row: number): { x: number; y: number } {
  if (plot.type === "bar") {
    const box = area.querySelector(`[data-row="${row}"]`)!.getBoundingClientRect();
    return { x: box.left + box.width / 2, y: box.top };
  }
  const box = field(area);
  return { x: box.left + box.width * across(plot, row), y: box.top + box.height / 2 };
}

/** Fixed to the window, so it takes no room in the thread, whose end the page follows. */
function Tooltip({ x, y, title, rows }: { x: number; y: number; title: string; rows: Reading[] }) {
  const ref = useRef<HTMLDivElement>(null);
  useLayoutEffect(() => {
    const el = ref.current!;
    const { width, height } = el.getBoundingClientRect();
    const right = x + 14;
    el.style.left = `${Math.max(4, right + width > innerWidth - 4 ? x - 14 - width : right)}px`;
    el.style.top = `${y - height - 10 < 4 ? y + 18 : y - height - 10}px`;
  });
  return (
    <div ref={ref} className="tip" aria-hidden="true">
      <div>{title}</div>
      {rows.map((row) => <div key={row.series} className="reading" style={color(row.series)}>{rows.length > 1 && <i />}<b>{row.value}</b>{row.name && <span>{row.name}</span>}</div>)}
    </div>
  );
}

function Bars({ plot, picked }: { plot: Plot; picked: number | null }) {
  const values = plot.rows.flatMap((row) => row.values).filter((v) => v !== null);
  // Divided first: the span of two huge numbers is no number.
  const size = Math.max(...values.map(Math.abs)) || 1;
  const low = Math.min(0, ...values) / size;
  const high = Math.max(0, ...values) / size;
  const place = (v: number) => ((v / size - low) / (high - low || 1)) * 100;
  const zero = place(0);
  return (
    <div className={low < 0 ? "bars below" : "bars"}>
      {plot.rows.map((row, r) => (
        <div key={r} className={r === picked ? "bar-row picked" : "bar-row"} data-row={r}>
          <div className="bar-label">{row.label}</div>
          <div className="track">
            <div className="field" style={{ "--zero": `${zero}%` } as CSSProperties}>
              {row.values.map((v, s) => (
                <div key={s} className="bar-line" style={color(s)}>
                  {v !== null && v !== 0 && <div className={v < 0 ? "bar minus" : "bar"} style={{ left: `${Math.min(place(v), zero)}%`, width: `${Math.abs(place(v) - zero)}%` }} />}
                  <span className="bar-value" style={v !== null && v < 0 ? { right: `${100 - place(v)}%` } : { left: `${place(v ?? 0)}%` }}>{v === null ? "–" : shortly(v)}</span>
                </div>
              ))}
            </div>
          </div>
        </div>
      ))}
    </div>
  );
}

/** Where a row stands on the x axis, 0 to 1. */
const across = (plot: Plot, row: number) => (plot.rows.length === 1 ? 0.5 : row / (plot.rows.length - 1));

/** Ends nearer to each other than this share of the height would print their values over each other. */
const APART = 9;

function Lines({ plot, picked }: { plot: Plot; picked: number | null }) {
  const { marks, lines, y } = useMemo(() => {
    const values = plot.rows.flatMap((row) => row.values).filter((v) => v !== null);
    const marks = ticks(values.reduce((a, b) => Math.min(a, b)), values.reduce((a, b) => Math.max(a, b)));
    const [low, high] = [marks[0], marks.at(-1)!];
    const y = (v: number) => 100 - ((v - low) / (high - low)) * 100;
    const x = (row: number) => across(plot, row) * 100;
    const lines = plot.series.map((_, s) => {
      let path = "";
      const alone: number[] = [];
      let end = -1;
      plot.rows.forEach((row, r) => {
        const v = row.values[s];
        if (v === null) return;
        const joined = r > 0 && plot.rows[r - 1].values[s] !== null;
        path += `${joined ? "L" : "M"}${x(r)} ${y(v)}`;
        if (!joined && (plot.rows[r + 1]?.values[s] ?? null) === null) alone.push(r);
        end = r;
      });
      return { path, dots: alone.includes(end) ? alone : [...alone, end], end };
    });
    return { marks, lines, y };
  }, [plot]);
  const x = (row: number) => across(plot, row) * 100;
  const valueOf = (row: number, s: number) => plot.rows[row].values[s];
  const ends = lines.map((line, s) => y(valueOf(line.end, s)!)).sort((a, b) => a - b);
  const endValues = plot.series.length <= 4 && ends.every((e, i) => i === 0 || e - ends[i - 1] >= APART);
  const names = marks.map(shortly);
  const longest = plot.rows.reduce((n, row) => Math.max(n, row.label.length), 0);
  const count = plot.rows.length;
  return (
    <div className="lines">
      <div className="y-axis" aria-hidden="true">
        <span className="widest">{names.reduce((a, b) => (b.length > a.length ? b : a))}</span>
        {marks.map((mark, i) => <span key={mark} style={{ top: `${y(mark)}%` }}>{names[i]}</span>)}
      </div>
      <div className="field">
        {marks.map((mark) => <div key={mark} className={mark === 0 ? "grid zero" : "grid"} style={{ top: `${y(mark)}%` }} />)}
        {picked !== null && <div className="crosshair" style={{ left: `${x(picked)}%` }} />}
        <svg viewBox="0 0 100 100" preserveAspectRatio="none" aria-hidden="true">{lines.map((line, s) => <path key={s} d={line.path} style={color(s)} />)}</svg>
        {lines.map((line, s) => [...new Set(picked !== null && valueOf(picked, s) !== null ? [...line.dots, picked] : line.dots)].map((r) => (
          <i key={`${s} ${r}`} className="dot" style={{ ...color(s), left: `${x(r)}%`, top: `${y(valueOf(r, s)!)}%` }} />
        )))}
      </div>
      <div className="ends" aria-hidden="true">
        {endValues && lines.map((line, s) => line.end === count - 1 && <span key={s} style={{ top: `${y(valueOf(line.end, s)!)}%` }}>{shortly(valueOf(line.end, s)!)}</span>)}
      </div>
      <div className="x-axis">
        {labelled(count, Math.floor(46 / (Math.min(longest, 18) + 2))).map((r) => (
          <span key={r} className={count === 1 ? "" : r === 0 ? "first" : r === count - 1 ? "last" : ""} style={{ left: `${x(r)}%` }}>{plot.rows[r].label}</span>
        ))}
      </div>
    </div>
  );
}
