# Figures

` ```mermaid ` and ` ```chart ` blocks of an answer. `index.ts` registers both renderers in `fenceRenderers`. Until its
fence closes a block is shown as code; a wrong one stays code, with a short error above it (`Undrawable`).

| File | What it holds |
|------|---------------|
| `chart.ts` | the chart format and its strict parser |
| `ChartView.tsx`, `scale.ts` | bar, line and stat; tooltip, arrow keys, table |
| `DiagramView.tsx` | a diagram with its source, copy and enlarge |
| `diagrams.ts` | Mermaid's configuration, the queue that draws one diagram at a time, and the drawings kept (200) |
| `safeSvg.ts` | what of a drawing may enter the page |
| `contrast.ts` | repaints text that cannot be read on a colour the model chose |

Claude learns both blocks from `src/main/resources/session/figures-prompt.txt`; `prompt.test.ts` checks that its examples
are accepted. Change it together with the format.

## The chart format

One JSON object. Anything not listed here is an error.

| Key | Value |
|-----|-------|
| `type` | `"bar"`, `"line"` or `"stat"` |
| `data` | the rows. bar, line: `["Label", 12, 7.5]`, as many values in each row, `null` for a missing one. stat: `["Label", 12]` or `["Label", 12, "ms"]` |
| `series` | bar, line: a name for each value of a row; needed for two or more, at most 8 |
| `title`, `unit` | optional text |

A label is text, also when it is a year. A value is a finite number, not text. At most 50 rows in a bar chart, 1000 in a
line, 12 in a stat. Points of a line stand at equal distances, whatever their labels say.

## Mermaid

`mermaid-source.ts` (beside `vite.config.ts`) bundles Mermaid into a string that the page runs at the first diagram. The elk
layout and KaTeX are left out: 1.7 MB. A drawing holds its colours, so each theme has its own. It is laid out in the
document, where Mermaid looks for its elements, and shown in a shadow tree, where the page's styles do not reach it.
