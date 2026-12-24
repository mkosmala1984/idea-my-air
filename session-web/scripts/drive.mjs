// Drives the built page in a headless Chrome of its own (a throwaway profile): checks what only a browser can show and
// writes screenshots. Usage: npm run drive -- <directory for the screenshots>
import { mkdirSync, writeFileSync } from "node:fs";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { chromium } from "playwright-core";

const out = resolve(process.argv[2] ?? (() => { throw new Error("name the directory for the screenshots"); })());
mkdirSync(out, { recursive: true });
const PAGE = pathToFileURL(resolve(import.meta.dirname, "../../src/main/resources/session/index.html")).href;
const results = {};
let failed = 0;

function check(name, ok, detail) {
  results[name] = { ok, detail };
  if (!ok) failed++;
  console.log(`${ok ? "ok  " : "FAIL"} ${name}${detail === undefined ? "" : `: ${JSON.stringify(detail)}`}`);
}

const browser = await chromium.launch({ channel: "chrome", headless: true });

async function open(hash, viewport = { width: 1200, height: 900 }) {
  const context = await browser.newContext({ viewport });
  const page = await context.newPage();
  const requests = [];
  const errors = [];
  page.on("request", (r) => requests.push(r.url()));
  page.on("pageerror", (e) => errors.push(e.message));
  page.on("console", (m) => m.type() === "error" && errors.push(m.text()));
  await page.addInitScript(() => {
    window.posted = [];
    window.mySessionPost = (json) => window.posted.push(JSON.parse(json));
    window.frame = () => new Promise((done) => requestAnimationFrame(() => setTimeout(done)));
    window.scroller = () => document.querySelector(".scroller");
    window.left = () => scroller().scrollHeight - scroller().scrollTop - scroller().clientHeight;
    const time = new Date().toISOString();
    window.live = (markdown, streaming = true) => ({
      id: "x", prompt: { text: "Go on", images: 0, time }, state: streaming ? "working" : "done", started: time, ended: streaming ? null : time,
      items: [
        { kind: "tool", id: "r", name: "Read", summary: "a.kt", state: "done", input: { file_path: "a.kt" }, result: "text", truncated: false, patch: null },
        { kind: "text", id: "a", markdown, streaming },
      ],
    });
    window.send = (message) => mySession.apply(JSON.stringify(message));
  });
  await page.goto(`${PAGE}#${hash}`);
  await page.waitForSelector(".turn");
  return { page, requests, errors, close: () => context.close() };
}

const shot = (page, name) => page.screenshot({ path: resolve(out, `${name}.png`) });

async function looks() {
  for (const theme of ["light", "dark"]) for (const [size, width] of [["wide", 1200], ["narrow", 500]]) {
    const { page, errors, close } = await open(`t=${theme}&stream=0`, { width, height: 3400 });
    await page.evaluate(() => scroller().scrollTo(0, 0));
    await page.waitForTimeout(100);
    await shot(page, `${theme}-${size}-top`);
    await page.setViewportSize({ width, height: 1500 });
    await page.evaluate(async () => { scroller().scrollTo(0, 1e9); await frame(); });
    await shot(page, `${theme}-${size}-end`);
    await page.evaluate(async () => { scroller().scrollTo(0, 0); await frame(); });
    await page.locator(".work .fold").first().click();
    await page.locator(".steps .fold").nth(2).click();
    await shot(page, `${theme}-${size}-steps`);
    const wide = await page.evaluate(() => scroller().scrollWidth - scroller().clientWidth);
    check(`${theme} ${size}: no sideways scroll of the thread, no errors`, wide === 0 && errors.length === 0, { wide, errors });
    await close();
  }
}

async function streaming() {
  for (const [theme, width] of [["light", 1200], ["dark", 500]]) {
    const { page, errors, close } = await open(`t=${theme}`, { width, height: 800 });
    await page.waitForFunction(() => document.querySelector(".turn:last-child .diff") && document.querySelector(".turn:last-child table"));
    check(`${theme}: follows the end while there`, (await page.evaluate(() => left())) <= 2);
    await shot(page, `${theme}-streaming`);
    await page.mouse.move(width / 2, 300);
    await page.mouse.wheel(0, -500);
    await page.waitForTimeout(150);
    const place = await page.evaluate(async () => {
      const mark = [...document.querySelectorAll("p, .prompt, .diff, td")].find((e) => e.getBoundingClientRect().top > 60);
      const tops = [];
      const before = scroller().scrollHeight;
      for (let i = 0; i < 90; i++) { await frame(); tops.push(mark.getBoundingClientRect().top); }
      return { moved: Math.max(...tops) - Math.min(...tops), grew: scroller().scrollHeight - before };
    });
    check(`${theme}: a reader above the end keeps the place while the answer grows`, place.moved < 1 && place.grew > 0, place);
    await shot(page, `${theme}-streaming-jump-button`);
    await page.getByRole("button", { name: "Jump to latest" }).click();
    await page.waitForTimeout(200);
    check(`${theme}: the button returns to the end and goes away`, (await page.evaluate(() => left() <= 2 && !document.querySelector(".jump"))));
    check(`${theme}: no errors while streaming`, errors.length === 0, errors);
    await close();
  }
}

async function survival() {
  const { page, close } = await open("t=light&stream=0", { width: 1000, height: 700 });
  await page.evaluate(async () => { send({ type: "turn", turn: live("First words of the answer") }); await frame(); await frame(); });
  await page.locator(".turn:last-child .work .fold").click();
  const box = await page.locator(".turn:last-child .md p").boundingBox();
  await page.mouse.move(box.x + 2, box.y + 10);
  await page.mouse.down();
  await page.mouse.move(box.x + 60, box.y + 10, { steps: 4 });
  const dragged = await page.evaluate(async () => {
    for (let i = 0; i < 40; i++) { send({ type: "delta", turn: "x", item: "a", text: i % 10 ? " more words" : "\n\nA new **paragraph**" }); await frame(); }
    return getSelection().toString();
  });
  await page.mouse.move(box.x + 100, box.y + 10, { steps: 4 });
  const extended = await page.evaluate(() => getSelection().toString());
  await page.mouse.up();
  const after = await page.evaluate(async () => {
    for (let i = 0; i < 40; i++) { send({ type: "delta", turn: "x", item: "a", text: " more" }); await frame(); }
    send({ type: "turn", turn: live("First words of the answer, whole", false) });
    await frame(); await frame();
    return { selection: getSelection().toString(), steps: document.querySelectorAll(".turn:last-child .steps .step").length };
  });
  check("a selection being dragged survives the answer growing, and can be dragged on", dragged.length > 3 && extended.startsWith(dragged) && extended.length > dragged.length, { dragged, extended });
  check("selection and open fold survive to the end of the turn", after.selection === extended && after.steps === 1, after);
  await close();
}

async function hostile() {
  const { page, requests, errors, close } = await open("t=light&stream=0");
  const start = requests.length;
  await page.evaluate(async () => {
    const markdown = `<img src="https://evil.example/a.png" onerror="window.hacked=1"> <script>window.hacked=1</script>

<iframe src="https://evil.example"></iframe><style>@import "https://evil.example/x.css";</style>

![p](https://evil.example/b.png) [click me](https://evil.example/c) [script](javascript:window.hacked=1) [share](//evil.example/x)

\`\`\`html
<img src="https://evil.example/d.png" onerror="window.hacked=1">
\`\`\``;
    const turn = live(markdown, false);
    turn.prompt.text = turn.items[0].result = turn.items[0].summary = markdown;
    turn.items.push({ kind: "notice", id: "n", level: "error", text: markdown });
    send({ type: "turn", turn });
    await frame(); await frame();
  });
  const link = page.locator(".turn:last-child").getByRole("link", { name: "click me" });
  await link.click();
  await link.click({ button: "middle" });
  await link.click({ modifiers: ["Control"] });
  await page.waitForTimeout(300);
  const seen = await page.evaluate(() => ({ hacked: window.hacked, opened: posted.filter((m) => m.type === "openUrl").map((m) => m.url), live: document.querySelectorAll("#root img, #root iframe, #root script, #root style, [href], [src]").length }));
  check("hostile content runs nothing and asks the network for nothing", !seen.hacked && seen.live === 0 && requests.length === start && page.context().pages().length === 1 && errors.length === 0,
    { ...seen, requests: requests.length - start, errors });
  // The policy itself, should the page ever slip.
  const blocked = await page.evaluate(() => new Promise((done) => {
    document.addEventListener("securitypolicyviolation", (e) => done(e.violatedDirective), { once: true });
    new Image().src = "https://evil.example/e.png";
    setTimeout(() => done(null), 1000);
  }));
  check("the page's policy blocks an image request", blocked !== null, blocked);
  await close();
}

async function longThread() {
  const { page, errors, close } = await open("t=light&stream=0&turns=500", { width: 1200, height: 900 });
  await page.waitForTimeout(300);
  const opened = await page.evaluate(async () => {
    const text = "word ".repeat(120);
    const time = new Date().toISOString();
    const thread = Array.from({ length: 500 }, (_, i) => ({ id: `m${i}`, prompt: { text: `Prompt ${i + 1}`, images: 0, time }, state: "done", started: time, ended: time,
      items: [{ kind: "text", id: "a", streaming: false, markdown: `${text}\n\n${"- item\n".repeat(i % 30)}\n\`\`\`kotlin\n${"val a = 1\n".repeat((i * 7) % 40)}\`\`\`\n\n${text}` }] }));
    const json = JSON.stringify({ type: "reset", turns: thread, dark: false, fontSize: 14 });
    const from = performance.now();
    mySession.apply(json);
    await frame(); await frame();
    return { ms: Math.round(performance.now() - from), kB: Math.round(json.length / 1024), left: left(), turnsInPage: document.querySelectorAll(".turn").length, elements: document.querySelectorAll("#root *").length };
  });
  check("500 turns open at the end", opened.left <= 2 && opened.turnsInPage < 20 && opened.ms < 500, opened);

  // Up through the whole thread, every turn drawn for the first time; what is on screen must move by the scroll alone.
  const run = (step, count) => page.evaluate(async ([step, count]) => {
    const el = scroller();
    const visible = () => [...document.querySelectorAll(".turn")].find((t) => { const r = t.getBoundingClientRect(); return r.bottom > 200 && r.top < 700; });
    const middle = () => document.elementsFromPoint(600, 450).some((e) => e.matches(".turn"));
    const frames = [];
    let worst = 0, blank = 0, most = 0, steps = 0;
    let last = performance.now();
    while (steps < count && (step < 0 ? el.scrollTop > 0 : left() > 1)) {
      const mark = visible();
      const top = mark.getBoundingClientRect().top;
      const room = step < 0 ? -Math.min(-step, el.scrollTop) : Math.min(step, left());
      el.scrollTop += room;
      await frame();
      if (mark.isConnected) worst = Math.max(worst, Math.abs(mark.getBoundingClientRect().top - (top - room)));
      if (!middle()) blank++;
      most = Math.max(most, document.querySelectorAll(".turn").length);
      const now = performance.now();
      frames.push(now - last);
      last = now;
      steps++;
    }
    frames.sort((a, b) => a - b);
    const at = (q) => Math.round(frames[Math.floor((frames.length - 1) * q)] * 10) / 10;
    return { steps, worstJumpPx: Math.round(worst * 10) / 10, blankFrames: blank, mostTurnsInPage: most, frameMs: { median: at(0.5), p95: at(0.95), max: at(1) } };
  }, [step, count]);
  const smooth = (r) => r.worstJumpPx <= 1.5 && r.blankFrames === 0 && r.mostTurnsInPage < 25 && r.frameMs.p95 < 34;
  const up = await run(-250, 1200);
  check("500 turns: scrolling up through turns never drawn before", smooth(up), up);
  const fast = await run(-600, 2000);
  check("500 turns: on to the top, fast", fast.worstJumpPx <= 1.5 && fast.blankFrames === 0, fast);
  const down = await run(600, 3000);
  check("500 turns: and down again", down.worstJumpPx <= 1.5 && down.blankFrames === 0, down);

  const far = await page.evaluate(async () => {
    const el = scroller();
    let blank = 0;
    for (const part of [0.1, 0.9, 0.35, 0.6, 0.02]) {
      el.scrollTop = el.scrollHeight * part;
      await frame();
      if (!document.elementsFromPoint(600, 450).some((e) => e.matches(".turn"))) blank++;
    }
    return blank;
  });
  check("500 turns: a jump of the scrollbar lands on drawn turns", far === 0, { blankFrames: far });
  await page.evaluate(async () => { scroller().scrollTop = scroller().scrollHeight * 0.5; await frame(); await frame(); });
  await shot(page, "500-turns-middle");

  const write = (kind) => page.evaluate(async (kind) => {
    scroller().scrollTop = scroller().scrollHeight;
    await frame();
    send({ type: "turn", turn: live(kind === "code" ? "```kotlin\n" : "") });
    await frame();
    const cost = [];
    let ends = 0;
    for (let i = 0; i < 400; i++) {
      const from = performance.now();
      send({ type: "delta", turn: "x", item: "a", text: kind === "code" ? "    val x = listOf(1, 2, 3) // a comment\n".repeat(4) : i % 12 === 11 ? "\n\n" : "some **bold** words and `code` " });
      await new Promise((done) => requestAnimationFrame(done));
      const drawn = performance.now();
      scroller().getBoundingClientRect();
      await new Promise((done) => setTimeout(done));
      cost.push(performance.now() - from);
      if (left() <= 2) ends++;
    }
    cost.sort((a, b) => a - b);
    const at = (q) => Math.round(cost[Math.floor((cost.length - 1) * q)] * 10) / 10;
    return { frameMs: { median: at(0.5), p95: at(0.95), max: at(1) }, atEnd: `${ends}/400` };
  }, kind);
  const prose = await write("prose");
  check("500 turns: an answer of 400 deltas is written at the end", prose.atEnd === "400/400" && prose.frameMs.p95 < 34, prose);
  await shot(page, "500-turns-streaming");
  const code = await write("code");
  check("500 turns: a code block grows to 1600 lines", code.atEnd === "400/400" && code.frameMs.p95 < 100, code);
  check("500 turns: no errors", errors.length === 0, errors);
  await close();
}

async function keyboard() {
  const { page, close } = await open("t=dark&stream=0", { width: 1000, height: 800 });
  await page.evaluate(async () => { scroller().scrollTo(0, 0); await frame(); });
  await page.keyboard.press("Tab");
  const first = await page.evaluate(() => document.activeElement.className);
  await page.keyboard.press("Tab");
  await page.keyboard.press("Enter");
  const opened = await page.evaluate(() => document.activeElement.getAttribute("aria-expanded"));
  await shot(page, "dark-keyboard-focus");
  const names = [];
  for (let i = 0; i < 30; i++) {
    await page.keyboard.press("Tab");
    names.push(await page.evaluate(() => {
      const e = document.activeElement;
      const r = e.getBoundingClientRect();
      return { name: (e.textContent || e.getAttribute("aria-label") || "").trim().slice(0, 30), seen: e === document.body || (r.bottom > 0 && r.top < innerHeight) };
    }));
  }
  check("Tab reaches the thread, then its folds and buttons, each on screen", first === "scroller" && opened === "true" && names.every((n) => n.seen && n.name),
    names.every((n) => n.seen && n.name) ? names.length : names);
  await page.evaluate(() => scroller().focus());
  await page.keyboard.press("End");
  await page.waitForTimeout(600);
  const end = await page.evaluate(() => left());
  check("End goes to the end", end <= 2, end);
  writeFileSync(resolve(out, "accessibility.txt"), await page.locator("#root").ariaSnapshot());
  await close();
}

const parts = { looks, streaming, survival, hostile, longThread, keyboard };
const only = process.argv.slice(3);
for (const [name, part] of Object.entries(parts)) {
  if (only.length && !only.includes(name)) continue;
  try {
    await part();
  } catch (error) {
    check(name, false, error.message);
  }
}
await browser.close();
writeFileSync(resolve(out, "results.json"), JSON.stringify(results, null, 2));
process.exit(failed ? 1 : 0);
