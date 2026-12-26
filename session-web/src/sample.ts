// The thread a plain browser shows: every kind of item in every state, and an answer that is written while you watch.
// The address picks a variant: #t=dark, #turns=500 (a long thread), #stream=0 (nothing moves), #size=16.
import type { Item, Look, PluginMessage, ToolItem, Turn } from "./protocol";
import { PLAIN_LOOK } from "./store";

const MINUTE = 60_000;
const START = new Date(Date.now() - 40 * MINUTE).getTime();
const at = (ms: number) => new Date(START + ms).toISOString();

function tool(id: string, name: string, summary: string, input: Record<string, unknown>, rest: Partial<ToolItem> = {}): ToolItem {
  return { kind: "tool", id, name, summary, state: "done", input, result: "", truncated: false, patch: null, images: [], ...rest };
}

const text = (id: string, markdown: string): Item => ({ kind: "text", id, markdown, streaming: false });

const PATH = "E:/dev/projects/my-air/src/main/kotlin/dev/myair/claude/ClaudeSessionScanner.kt";

const ANSWER = `Almost all of it is the **first scan** of the transcripts. The cache is read only *after* it, so it does not help at start-up.

## Where the time goes

| Stage | Time, ms | Files | Note |
|:------|--------:|------:|------|
| Transcript scan | 4200 | 1312 | reads every \`.jsonl\` whole |
| Live registry | 310 | 9 | \`sessions/<pid>.json\` |
| Cache | 180 | 1 | read too late |

1. The panel opens and asks for the list.
2. The scanner starts:
   - it lists the directories,
   - it reads every file, see [the scanner](src/main/kotlin/dev/myair/claude/ClaudeSessionScanner.kt:42);
     - even one that did not change.
3. Only then is the cache used.

- [x] Measured with a cold cache
- [ ] Measured on a network drive

> The cache holds the same rows the scan produces, so showing it first is safe.

\`\`\`kotlin
/** Publishes the cached list at once and the scanned one when it is ready. */
fun start() {
    publish(readCache())
    scope.launch { publish(scanAll(limit = 500)) } // off the EDT
}
\`\`\`

A diagram and a chart:

\`\`\`mermaid
flowchart LR
  A[IDE starts] --> B{Cache there?}
  B -->|yes| C[Show cached list]
  B -->|no| D[Scan transcripts]
  C --> D
  D --> E[(Write cache)]
\`\`\`

\`\`\`chart
{"type": "bar", "title": "Start-up time", "unit": "ms", "data": [["Transcript scan", 4200], ["Live registry", 310], ["Cache", 180]]}
\`\`\`

What is not drawn: <b onclick="alert(1)">raw HTML</b>, ![a remote picture](https://example.com/pixel.png), [a script link](javascript:alert(1)). A web link: <https://code.claude.com/docs>.`;

const FIGURES = `The last runs in numbers:

\`\`\`chart
{"type": "stat", "title": "Test run", "data": [["Passed", 412], ["Failed", 3], ["Duration", 48.2, "s"], ["Coverage", 81.5, "%"]]}
\`\`\`

\`\`\`chart
{"type": "line", "title": "Start-up by build", "unit": "ms", "series": ["Cold", "Warm"], "data": [["#101", 4700, 4650], ["#102", 4720, 4600], ["#103", 4690, 1900], ["#104", 4100, 420], ["#105", 3900, 210], ["#106", 3950, null], ["#107", 3870, 190]]}
\`\`\`

\`\`\`chart
{"type": "bar", "title": "Change of heap use since the last release", "unit": "MB", "series": ["Panel", "Editor tabs"], "data": [["First start after an update", 38, 12.5], ["Normal start", -14, 3], ["After an hour of work with many sessions", 22, -31]]}
\`\`\`

How a permission is asked for, and a diagram wider than the page:

\`\`\`mermaid
sequenceDiagram
  participant P as Plugin
  participant C as claude
  P->>C: user message
  C-->>P: can_use_tool
  Note over P,C: The turn waits
  P->>C: allow or deny
\`\`\`

\`\`\`mermaid
flowchart LR
  A[Transcript file] --> B[File watcher] --> C[Incremental scanner] --> D[Session list] --> E[Tool window panel] --> F[Session tab] --> G[Thread page] --> H[Diagram on the page]
  style D fill:#fff3cd
\`\`\`

Two blocks that are wrong:

\`\`\`mermaid
flowchart LR
  A[Scan (all files)] --> B
\`\`\`

\`\`\`chart
{"type": "pie", "data": [["Scan", 4200]]}
\`\`\``;

const PATCH = {
  file: PATH,
  hunks: [
    { oldStart: 40, newStart: 40, lines: ["   /** Starts the scanner. */", "   fun start() {", "-    publish(scanAll())", "+    publish(readCache())", "+    scope.launch { publish(scanAll()) }", "   }"] },
    { oldStart: 118, newStart: 119, lines: ["   private fun readCache(): List<ClaudeSession> =", "-    cache.read().orEmpty()", "+    cache.read()"] },
  ],
};

const LONG_PATCH = {
  file: "E:/dev/projects/my-air/src/test/kotlin/dev/myair/claude/ClaudeSessionScannerTest.kt",
  hunks: [{ oldStart: 0, newStart: 1, lines: Array.from({ length: 48 }, (_, i) => `+    // line ${i + 1} of a new test file${i === 20 ? ", which is long enough to need its own horizontal scrolling in a narrow window, as here" : ""}`) }],
};

/** The turns that have ended. */
export function sampleTurns(): Turn[] {
  return [
    {
      id: "t1", prompt: { text: "Why does the session list take so long to load after the IDE starts?\nIt was fast a week ago.", images: [null, null], time: at(0), pastes: [] },
      state: "done", started: at(0), ended: at(48_000),
      items: [
        text("t1a", "I'll look at the scanner first."),
        tool("t1b", "Read", "ClaudeSessionScanner.kt", { file_path: PATH, offset: 30, limit: 120 }, { result: "30\tclass ClaudeSessionScanner(\n31\t    private val home: Path,\n32\t)" }),
        tool("t1c", "Grep", "forEachCompleteLine", { pattern: "forEachCompleteLine", glob: "**/*.kt", "-n": true }, { result: "src/main/kotlin/dev/myair/claude/Lines.kt:12" }),
        tool("t1d", "Bash", "./gradlew test --tests '*ScannerTest'", { command: "./gradlew test --tests '*ScannerTest'", description: "Run the scanner's tests" },
          { result: Array.from({ length: 60 }, (_, i) => `> Task :step${i + 1} UP-TO-DATE`).join("\n"), truncated: true }),
        tool("t1e", "mcp__idea__search_symbol", "ScanCache", { q: "ScanCache", limit: 5 }, { result: "[]" }),
        tool("t1g", "mcp__browser__take_screenshot", "", { fullPage: true }, { result: "Took two screenshots.\n[image]\nThe second is of the panel alone.\n[image]", images: [22, 64] }),
        text("t1f", ANSWER),
      ],
      changes: null,
    },
    {
      id: "t2", prompt: { text: "Fix it: the cache first, then the scan in the background.", images: [], time: at(4 * MINUTE), pastes: [] },
      state: "done", started: at(4 * MINUTE), ended: at(4 * MINUTE + 185_000),
      items: [
        tool("t2a", "Edit", "ClaudeSessionScanner.kt", { file_path: PATH, old_string: "publish(scanAll())", new_string: "publish(readCache())\nscope.launch { publish(scanAll()) }" }, { result: "The file has been updated.", patch: PATCH }),
        tool("t2b", "Bash", "./gradlew test", { command: "./gradlew test" }, { state: "error", result: "Exit code 1\n\nClaudeSessionScannerTest > shows the cached list first FAILED\n    expected: <2> but was: <0>\n        at ClaudeSessionScannerTest.kt:61" }),
        text("t2c", "The test expects the cache file, which the fixture never wrote. I'll add it."),
        tool("t2d", "Write", "ClaudeSessionScannerTest.kt", { file_path: LONG_PATCH.file, content: "// …" }, { result: "File created.", patch: LONG_PATCH }),
        tool("t2e", "Bash", "git push", { command: "git push" }, { state: "denied", result: "The user does not want to push yet." }),
        { kind: "notice", id: "t2f", level: "compact", text: "Conversation compacted", short: null },
        text("t2g", "The list now shows **at once** from the cache, and the scan fills it in the background."),
      ],
      changes: {
        files: [
          { path: PATH, shown: "src/main/kotlin/dev/myair/claude/ClaudeSessionScanner.kt", state: "changed", added: 3, removed: 2 },
          { path: LONG_PATCH.file, shown: "src/test/kotlin/dev/myair/claude/ClaudeSessionScannerTest.kt", state: "created", added: 48, removed: 0 },
          { path: "E:/dev/projects/my-air/notes.md", shown: "notes.md", state: "deleted", added: null, removed: null },
        ],
        partial: true,
      },
    },
    {
      id: "t3", prompt: { text: "Run the whole test suite.", images: [], time: at(9 * MINUTE), pastes: [] }, state: "interrupted", started: at(9 * MINUTE), ended: at(9 * MINUTE + 12_000),
      items: [text("t3a", "Running all of them now, it takes about")], changes: null,
    },
    {
      id: "t4", prompt: { text: `Here is the log:\n${Array.from({ length: 30 }, (_, i) => `2026-12-24 14:0${i % 10}:11 INFO  scanned directory ${i + 1}`).join("\n")}`, images: [null], time: at(12 * MINUTE), pastes: [] },
      state: "failed", started: at(12 * MINUTE), ended: at(12 * MINUTE + 3000),
      items: [{ kind: "notice", id: "t4a", level: "error", text: "API error 529: overloaded. Try again in a moment.", short: null }], changes: null,
    },
    {
      id: "t5", prompt: null, state: "done", started: at(14 * MINUTE), ended: at(14 * MINUTE + 7000),
      items: [text("t5a", "The background task has finished: **412 tests passed**.")], changes: null,
    },
    { id: "t6", prompt: { text: "Show me the runs as charts.", images: [], time: at(16 * MINUTE), pastes: [] }, state: "done", started: at(16 * MINUTE), ended: at(16 * MINUTE + 9000), items: [text("t6a", FIGURES)], changes: null },
  ];
}

/** A thread of [count] turns, of the lengths a real one has. */
export function longThread(count: number): Turn[] {
  const base = sampleTurns();
  return Array.from({ length: count }, (_, i) => {
    const turn = base[i % base.length];
    return {
      ...turn,
      id: `n${i}`,
      prompt: turn.prompt && { ...turn.prompt, text: `${i + 1}. ${turn.prompt.text}` },
      items: turn.items.map((item) => ({ ...item, id: `n${i}-${item.id}` })),
    };
  });
}

const STREAMED = [
  "I'll check how the panel takes the ",
  `The panel already redraws on every \`publish\`, so **nothing else has to change**. Two things to know:

1. The cached rows may be a few seconds old.
   - A session that ended meanwhile disappears with the first scan.
2. A damaged cache now **fails loudly** instead of showing an empty list.

| Start | Before | After |
|-------|-------:|------:|
| Cold | 4.7 s | 4.7 s |
| Warm | 4.7 s | 0.2 s |

\`\`\`kotlin
class CachedList(private val cache: ScanCache) {
    /** The rows of the last scan, or an empty list before the first one. */
    fun rows(): List<ClaudeSession> = cache.read()
}
\`\`\`

See [the docs](https://code.claude.com/docs) for the transcript format.`,
];

/** Sends a turn as the plugin would while Claude writes it. */
export async function streamTurn(apply: (message: PluginMessage) => void, id = "live", stepMs = 30): Promise<void> {
  const pause = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));
  const now = () => new Date().toISOString();
  let turn: Turn = { id, prompt: { text: "Does the panel need a change too?", images: [], time: now(), pastes: [] }, state: "working", started: now(), ended: null, items: [], changes: null };
  const put = (change: Partial<Turn>) => apply({ type: "turn", turn: (turn = { ...turn, ...change }) });
  const item = (next: Item) => put({ items: [...turn.items.filter((i) => i.id !== next.id), next] });
  const write = async (itemId: string, markdown: string) => {
    item({ kind: "text", id: itemId, markdown: "", streaming: true });
    for (let i = 0; i < markdown.length; i += 7) {
      apply({ type: "delta", turn: id, item: itemId, text: markdown.slice(i, i + 7) });
      await pause(stepMs);
    }
    item(text(itemId, markdown) as Item);
  };
  const run = async (done: ToolItem) => {
    item({ ...done, state: "running", result: null, patch: null });
    await pause(stepMs * 40);
    item(done);
  };
  put({});
  await pause(stepMs * 20);
  await write("s1", STREAMED[0] + "list.");
  await run(tool("s2", "Read", "SessionsPanel.kt", { file_path: "E:/dev/projects/my-air/src/main/kotlin/dev/myair/toolwindow/SessionsPanel.kt" }, { result: "class SessionsPanel" }));
  await run(tool("s3", "Edit", "ClaudeSessionScanner.kt", { file_path: PATH }, { result: "The file has been updated.", patch: PATCH }));
  await write("s4", STREAMED[1]);
  put({ state: "done", ended: now(), changes: { files: [{ path: PATH, shown: "src/main/kotlin/dev/myair/claude/ClaudeSessionScanner.kt", state: "changed", added: 3, removed: 2 }], partial: false } });
}

export function showSample(win: Window) {
  const options = new URLSearchParams(win.location.hash.slice(1));
  const count = Number(options.get("turns") ?? 0);
  const apply = (message: PluginMessage) => win.mySession.apply(JSON.stringify(message));
  const theme = options.get("t");
  const dark = theme ? theme === "dark" : win.matchMedia("(prefers-color-scheme: dark)").matches;
  win.mySessionPost ??= (json) => console.info("page to plugin:", json);
  const fontSize = Number(options.get("size") ?? 14);
  const look: Look = { ...PLAIN_LOOK, fontSize, width: fontSize * 58, promptStyle: (options.get("prompt") ?? "block") as Look["promptStyle"], promptMarkdown: options.get("markdown") === "1" };
  apply({ type: "reset", turns: count > 0 ? longThread(count) : sampleTurns(), dark, look });
  apply({ type: "points", rewind: null, newSession: null, compacted: null });
  if (options.get("stream") !== "0") void streamTurn(apply);
}
