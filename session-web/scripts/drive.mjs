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

const browser = await chromium.launch({ channel: "chrome", headless: true, ignoreDefaultArgs: ["--hide-scrollbars"] });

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
      id: "x", prompt: { text: "Go on", images: [], time, pastes: [] }, state: streaming ? "working" : "done", started: time, ended: streaming ? null : time,
      items: [
        { kind: "tool", id: "r", name: "Read", summary: "a.kt", state: "done", input: { file_path: "a.kt" }, result: "text", truncated: false, patch: null, images: [] },
        { kind: "text", id: "a", markdown, streaming },
      ],
    });
    // A block on its way to being a diagram is still a code block.
    window.drawn = async () => { while (document.querySelector('[aria-label="Code, mermaid"]')) await frame(); await frame(); };
    // A diagram is in a shadow tree of its own.
    window.drawings = (within = document) => [...within.querySelectorAll(".picture")].map((e) => e.shadowRoot.querySelector("svg"));
    window.look = (changes) => ({ fontFamily: null, fontSize: 14, textColor: null, codeFamily: null, codeColor: null, promptStyle: "block", promptColor: null, promptBold: false, promptMarkdown: false, width: 812, copySelection: true, showWork: true, ...changes });
    const whole = (turn) => ({ changes: null, ...turn });
    window.send = (message) => mySession.apply(JSON.stringify({ ...message, ...(message.turns && { turns: message.turns.map(whole) }), ...(message.type === "turn" && { turn: whole(message.turn) }) }));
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
    await page.evaluate(() => drawn());
    await shot(page, `${theme}-${size}-top`);
    // The message field below is centred in the tab and has no scrollbar.
    const sides = await page.evaluate(() => { const box = document.querySelector(".prompt").getBoundingClientRect(); return [box.left, innerWidth - box.right, scroller().offsetWidth - scroller().clientWidth]; });
    check(`${theme} ${size}: the column is centred in the page, beside a scrollbar too`, sides[2] > 0 && Math.abs(sides[0] - sides[1]) < 0.1, { sides });
    await page.setViewportSize({ width, height: 3000 });
    await page.evaluate(async () => { scroller().scrollTo(0, 1e9); await frame(); await drawn(); scroller().scrollTo(0, 1e9); await frame(); });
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
  const { page, close } = await open("t=light&stream=0", { width: 1000, height: 700 });
  const moving = await page.evaluate(async () => {
    send({ type: "turn", turn: live("First words of the answer") });
    await frame(); await frame();
    const endless = document.getAnimations().filter((a) => a.effect.getTiming().iterations === Infinity).map((a) => a.effect.target.className);
    const dot = getComputedStyle(document.querySelector(".pulse")), seen = [], end = performance.now() + 3200;
    while (performance.now() < end) { await frame(); if (dot.opacity !== seen.at(-1)) seen.push(dot.opacity); }
    return { endless, changes: seen.length };
  });
  check("all that moves through a turn is the dot, a few times a second", moving.endless.join() === "pulse" && moving.changes > 6 && moving.changes <= 16, moving);
  await close();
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
    turn.items.push({ kind: "notice", id: "n", level: "error", text: markdown, short: null });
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

async function figures() {
  const inThread = (page, list) => page.evaluate(async (list) => {
    const time = new Date().toISOString();
    send({ type: "reset", dark: document.documentElement.dataset.theme === "dark", look: look(), turns: list.map((markdown, i) => ({ id: `f${i}`, prompt: null, state: "done", started: time, ended: time, items: [{ kind: "text", id: "a", streaming: false, markdown }] })) });
    await frame(); await frame(); await drawn();
  }, list);
  const mermaid = (code) => `\`\`\`mermaid\n${code}\n\`\`\``;

  {
    const { page, errors, requests, close } = await open("t=light&stream=0", { width: 1100, height: 900 });
    const start = requests.length;
    // As it is written: the source until the fence closes, then the figure, and an error only of a closed block.
    const seen = await page.evaluate(async () => {
      const text = "Look:\n\n```mermaid\nflowchart LR\n  A[One] --> B[Two]\n```\n\nand\n\n```chart\n{\"type\": \"bar\", \"data\": [[\"a\", 1], [\"b\", 2]]}\n```\n\nand\n\n```chart\n{\"type\": \"bar\"}\n```\n\nEnd.";
      send({ type: "turn", turn: live("") });
      await frame();
      let early = 0, away = 0;
      for (let i = 0; i < text.length; i += 3) {
        send({ type: "delta", turn: "x", item: "a", text: text.slice(i, i + 3) });
        await frame();
        const errors = document.querySelectorAll(".turn:last-child .fig-error").length;
        if (errors > (text.slice(0, i + 3).includes("bar\"}\n``") ? 1 : 0)) early++;
        if (left() > 2) away++;
      }
      send({ type: "turn", turn: live(text, false) });
      await frame(); await drawn();
      const last = document.querySelector(".turn:last-child");
      return { early, away, diagrams: drawings(last).length, plots: last.querySelectorAll(".plot").length, errors: last.querySelectorAll(".fig-error").length, left: left() };
    });
    check("a figure written live shows its source until its fence closes, and the end is followed", seen.early === 0 && seen.away === 0 && seen.diagrams === 1 && seen.plots === 1 && seen.errors === 1 && seen.left <= 2, seen);

    // Hostile diagrams.
    await inThread(page, [
      mermaid('flowchart LR\n  A["<img src=https://evil.example/a onerror=window.hacked=1>"] --> B["<script>window.hacked=1</script>"]\n  click A "https://evil.example/x" _blank\n  click B call alert(1)'),
      mermaid('%%{init: {"securityLevel": "loose", "htmlLabels": true, "themeCSS": "} body { display: none !important } .x {", "fontFamily": "x; } body { display: none"}}%%\nflowchart LR\n  A[<b>x</b>] --> B\n  style A fill:url(https://evil.example/f)'),
      mermaid('flowchart LR\n  A@{ img: "https://evil.example/i.png", label: "x", w: 60, h: 60 } --> B'),
      mermaid('sequenceDiagram\n  participant A\n  link A: Go @ https://evil.example/s\n  A->>A: <iframe src="https://evil.example/t"></iframe>'),
    ]);
    for (const node of await page.locator(".diagram .node").all()) await node.click();
    const hostile = await page.evaluate(() => ({
      hacked: window.hacked, shown: getComputedStyle(document.body).display, figures: document.querySelectorAll(".fig").length,
      live: drawings().flatMap((svg) => [...svg.querySelectorAll("img, iframe, script, image, foreignObject, a, [onclick]")]).length + document.querySelectorAll("#root img, #root iframe, #root script").length,
      links: drawings().flatMap((svg) => [svg, ...svg.querySelectorAll("*")]).filter((e) => [...e.attributes].some((a) => /evil/.test(a.value) && a.name !== "aria-label")).length,
    }));
    const reached = requests.slice(start).filter((url) => !/^(data|blob):/.test(url));
    const answered = await page.evaluate(() => performance.getEntriesByType("resource").filter((e) => e.responseStatus > 0).length);
    check("a hostile diagram runs nothing, links nowhere and leaves the page's style alone", !hostile.hacked && hostile.shown === "block" && hostile.figures === 4 && hostile.live === 0 && hostile.links === 0, hostile);
    check("no request of a hostile diagram leaves the page", answered === 0 && page.context().pages().length === 1, { blockedByPolicy: reached, answered });
    check("light: figures, no errors but the policy's", errors.every((e) => /Content Security Policy/.test(e)), errors);
    await close();
  }

  for (const [theme, width] of [["light", 1100], ["dark", 500]]) {
    const { page, errors, close } = await open(`t=${theme}&stream=0`, { width, height: 800 });
    const words = "Some words to read here. ".repeat(30);
    const wide = `flowchart LR\n  ${Array.from({ length: 12 }, (_, i) => `N${i}[Step number ${i}]`).join(" --> ")}`;
    await inThread(page, [mermaid(wide)]);
    const legible = await page.evaluate(() => {
      const box = document.querySelector(".diagram");
      return { textPx: Math.round(drawings()[0].querySelector(".node text").getBoundingClientRect().height), scrolls: box.scrollWidth > box.clientWidth, thread: scroller().scrollWidth - scroller().clientWidth };
    });
    check(`${theme} ${width}: a wide diagram scrolls in its own box and stays legible`, legible.textPx >= 10 && legible.scrolls && legible.thread === 0, legible);

    // The enlarged view.
    const enlarge = page.getByRole("button", { name: "Enlarge" });
    await inThread(page, [words, words, words, mermaid("flowchart TD\n  A[One] --> B{Two?}\n  B --> C[Three]\n  B --> D[Four]"), words, words, words]);
    await enlarge.scrollIntoViewIfNeeded();
    const before = await page.evaluate(() => scroller().scrollTop);
    await enlarge.focus();
    await page.keyboard.press("Enter");
    await page.locator("dialog[open] svg").waitFor();
    const big = await page.evaluate(() => {
      const [small, large] = drawings().map((e) => e.getBoundingClientRect());
      return { times: Math.round((large.width / small.width) * 10) / 10, inside: large.left >= 0 && large.right <= innerWidth && large.bottom <= innerHeight, focusIn: !!document.activeElement.closest("dialog") };
    });
    await shot(page, `${theme}-${width}-enlarged`);
    await page.evaluate(() => void (window.posted.length = 0));
    await page.keyboard.press("Escape");
    await page.waitForFunction(() => !document.querySelector("dialog"));
    const back = await page.evaluate(() => ({ focus: document.activeElement.textContent, top: scroller().scrollTop }));
    check(`${theme} ${width}: a diagram enlarges, Escape closes it, focus and place come back`, big.times > 1 && big.inside && big.focusIn && back.focus === "Enlarge" && Math.abs(back.top - before) < 1, { ...big, ...back, before });
    await page.keyboard.press("Escape");
    await enlarge.click();
    await page.evaluate(() => window.mySession.apply('{"type":"closeEnlarged"}'));
    await page.waitForFunction(() => !document.querySelector("dialog"));
    const told = await page.evaluate(() => window.posted.map((m) => m.type + (m.open ?? "")).join(" "));
    check(`${theme} ${width}: Escape belongs to an enlarged diagram, then interrupts; the plugin can close one`, told === "enlargedfalse interrupt enlargedtrue enlargedfalse", { told });

    // At the end of the thread the enlarged diagram, opened, walked by key and closed, is no reason to stop following.
    await inThread(page, [words, words, words, words, mermaid("flowchart LR\n  A[One] --> B[Two]")]);
    await page.evaluate(async () => { scroller().scrollTo(0, 1e9); await frame(); await frame(); });
    await enlarge.click();
    await page.keyboard.press("Tab");
    await page.keyboard.press("Shift+Tab");
    await page.keyboard.press("Escape");
    await page.waitForFunction(() => !document.querySelector("dialog"));
    const after = (turn) => page.evaluate(async (turn) => { send({ type: "turn", turn }); for (let i = 0; i < 5; i++) await frame(); return left(); }, turn);
    const time = new Date().toISOString();
    const answer = (id, prompt) => ({ id, prompt, state: "working", started: time, ended: null, items: [{ kind: "text", id: "a", streaming: true, markdown: words + "\n\n" + words }] });
    const followed = await after(answer("next", null));
    // The message field below gets lower while the answer grows: the browser moves the text down by itself, not the reader.
    const resized = await page.evaluate(async (turn) => {
      scroller().style.height = "60%"; for (let i = 0; i < 5; i++) await frame();
      scroller().style.height = ""; void scroller().scrollTop; send({ type: "turn", turn });
      for (let i = 0; i < 5; i++) await frame();
      return left();
    }, answer("grown", null));
    await page.evaluate(async () => { scroller().scrollTo(0, 0); await frame(); await frame(); });
    const stayed = await after(answer("other", null));
    const sent = await after(answer("sent", { text: "Go on", images: [], time, pastes: [] }));
    check(`${theme} ${width}: the end is followed after an enlarged diagram, and a lower field, left by a scroll and found again by a new prompt`, followed <= 2 && resized <= 2 && stayed > 2 && sent <= 2, { followed, resized, stayed, sent });

    // Tooltip by pointer and by keyboard, and the table.
    await inThread(page, ['```chart\n{"type":"line","title":"Two","unit":"ms","series":["Before","After"],"data":[["Mon",1200,3],["Tue",800,4],["Wed",950,2]]}\n```\n\n```chart\n{"type":"bar","title":"One","data":[["First",12.5],["Second",7]]}\n```']);
    const field = await page.locator(".lines .field").boundingBox();
    await page.mouse.move(field.x + field.width * 0.55, field.y + 40);
    const line = await page.locator(".tip").innerText();
    await shot(page, `${theme}-${width}-tooltip`);
    const [end, tip] = await page.evaluate(() => [left(), document.querySelector(".tip").getBoundingClientRect().right <= innerWidth]);
    await page.mouse.move(field.x + 20, 2);
    await page.locator(".plot").nth(1).focus();
    await page.keyboard.press("ArrowDown");
    await page.keyboard.press("ArrowDown");
    const bar = await page.locator(".tip").innerText();
    const said = await page.locator("[role=status]").innerText();
    await page.keyboard.press("Escape");
    const gone = await page.locator(".tip").count();
    await page.getByRole("button", { name: "Table" }).first().click();
    const table = await page.locator(".chart table").innerText();
    check(`${theme} ${width}: a chart tells its values by pointer, keyboard and table`, /Tue[\s\S]*800 ms[\s\S]*Before[\s\S]*4 ms[\s\S]*After/.test(line) && tip && end >= 0 && /Second\s+7/.test(bar) && said === "Second: 7" && gone === 0 && /Before, ms/.test(table) && /1,200/.test(table),
      { line, bar, said, gone, table });

    // Scrolling: figures drawn above the reader move nothing, and one that comes back is there in the first frame.
    const list = Array.from({ length: 60 }, (_, i) => (i % 3 === 1 ? mermaid(`flowchart TD\n  A[Figure ${theme} ${i}] --> B[Next]\n  B --> C[Last]\n  C --> D[Really last]`) : words));
    await inThread(page, list);
    const scroll = await page.evaluate(async () => {
      const el = scroller();
      const idIn = (turn) => drawings(turn)[0]?.id;
      let worst = 0, late = 0;
      const drawnOnce = new Map();
      for (let i = 0; i < 40 && el.scrollTop > 0; i++) {
        const mark = [...document.querySelectorAll(".turn")].find((t) => { const r = t.getBoundingClientRect(); return r.bottom > 200 && r.top < 700; });
        const top = mark.getBoundingClientRect().top;
        const room = Math.min(200, el.scrollTop);
        el.scrollTop -= room;
        // Time for the figures above to be drawn and to change their turns' heights.
        for (let f = 0; f < 6; f++) await frame();
        worst = Math.max(worst, Math.abs(mark.getBoundingClientRect().top - top - room));
        document.querySelectorAll(".turn").forEach((t) => { if (idIn(t)) drawnOnce.set(t.dataset.turn, idIn(t)); });
      }
      el.scrollTop = 0;
      await frame(); await drawn();
      el.scrollTop = el.scrollHeight;
      await frame();
      document.querySelectorAll(".turn").forEach((t) => { if (drawnOnce.has(t.dataset.turn) && idIn(t) !== drawnOnce.get(t.dataset.turn)) late++; });
      return { worstJumpPx: Math.round(worst * 10) / 10, seen: drawnOnce.size, inPage: drawings().length, drawnAgain: late };
    });
    check(`${theme} ${width}: diagrams drawn above the reader move nothing, and are kept`, scroll.worstJumpPx <= 1.5 && scroll.seen > 5 && scroll.inPage > 0 && scroll.drawnAgain === 0, scroll);

    // The other theme: redrawn in place, with no moment as source.
    const themed = await page.evaluate(async (dark) => {
      const svg = () => drawings().at(-1);
      const was = svg().id;
      send({ type: "theme", dark, look: look() });
      let source = 0;
      for (let i = 0; i < 200 && svg().id === was; i++) { await frame(); if (document.querySelector('[aria-label="Code, mermaid"]')) source++; }
      return { redrawn: svg().id !== was, source, fill: getComputedStyle(svg().querySelector(".node rect")).fill };
    }, theme === "light");
    check(`${theme} ${width}: the other theme redraws a diagram without showing its source`, themed.redrawn && themed.source === 0, themed);
    check(`${theme} ${width}: figures, no errors`, errors.length === 0, errors);
    await close();
  }
}

/** Switches the theme over and over at several places of a long thread, while the page's size and the text's change too. */
async function themes() {
  const { page, errors, close } = await open("t=light&stream=0", { width: 1100, height: 900 });
  const seen = await page.evaluate(async () => {
    const words = "Some words to read here. ".repeat(60);
    const time = new Date().toISOString();
    const figure = (i) => i % 3 === 0 ? `\n\n\`\`\`mermaid\nflowchart TD\n  A[Figure ${i}] --> B[Next]\n  B --> C[Last]\n\`\`\`` : i % 3 === 1 ? '\n\n```chart\n{"type":"bar","data":[["a",1],["b",2]]}\n```' : "";
    const turns = Array.from({ length: 90 }, (_, i) => ({ id: `t${i}`, prompt: { text: `Prompt ${i}`, images: [], time, pastes: [] }, state: "done", started: time, ended: time, items: [{ kind: "text", id: "a", streaming: false, markdown: words.repeat(1 + (i % 7)) + figure(i) }] }));
    send({ type: "reset", dark: false, look: look(), turns });
    for (let i = 0; i < 5; i++) await frame();
    // What of the viewport no turn covers, but for the space between two and at the ends.
    const uncovered = () => {
      const { top, bottom } = scroller().getBoundingClientRect();
      const boxes = [...document.querySelectorAll('.thread > [role="presentation"]')].map((e) => e.getBoundingClientRect());
      return boxes.reduce((n, r) => n + Math.max(0, Math.min(bottom, r.bottom) - Math.max(top, r.top)), 0);
    };
    const wrong = [];
    let dark = false;
    let looked = 0;
    for (const at of [0, 0.2, 0.5, 0.8, 1]) for (const [what, sizes, heights] of [["theme", [14], [100]], ["size", [22, 9, 14], [100]], ["field", [14], [40, 100]], ["both", [9, 22, 14], [100, 40]]]) {
      scroller().style.height = "";
      send({ type: "theme", dark, look: look() });
      await frame();
      scroller().scrollTop = (scroller().scrollHeight - scroller().clientHeight) * at;
      await frame();
      for (let i = 0; i < 12; i++) {
        dark = !dark;
        scroller().style.height = heights[i % heights.length] === 100 ? "" : `${heights[i % heights.length]}%`;
        send({ type: "theme", dark, look: look({ fontSize: sizes[i % sizes.length], width: sizes[i % sizes.length] * 58 }) });
        for (let f = 0; f < 3; f++) {
          await frame();
          looked++;
          const blank = Math.round(uncovered());
          if (blank > 0) wrong.push({ at, what, i, f, blank });
          const paper = getComputedStyle(document.body).backgroundColor;
          if ((paper === "rgb(255, 255, 255)") === dark) wrong.push({ at, what, i, f, paper });
        }
      }
    }
    return { looked, wrong: wrong.length, first: wrong.slice(0, 5) };
  });
  check("switching the theme, text size and page height leaves nothing blank anywhere in a thread", seen.wrong === 0 && errors.length === 0, { ...seen, errors });
  await close();
}

/** Changes of the look: the line being read stays, the column never leaves the page, and each form of the user's messages. */
async function appearance() {
  const { page, errors, close } = await open("t=light&stream=0&turns=500", { width: 1200, height: 900 });
  const place = await page.evaluate(async () => {
    const text = (i) => Array.from({ length: 140 }, (_, n) => `w${i}x${n}`).join(" ");
    const time = new Date().toISOString();
    send({ type: "reset", dark: false, look: look(), turns: Array.from({ length: 300 }, (_, i) => ({ id: `m${i}`, prompt: { text: `**Prompt** ${i}\nand more`, images: [], time, pastes: [] }, state: "done", started: time, ended: time, items: [{ kind: "text", id: "a", streaming: false, markdown: `${text(i)}\n\n${"- item\n".repeat(i % 20)}` }] })) });
    await frame(); await frame();
    scroller().scrollTop = scroller().scrollHeight * 0.5;
    for (let i = 0; i < 5; i++) await frame();
    // In the middle of a paragraph, three lines down.
    const mid = [...document.querySelectorAll(".md p")].find((p) => p.getBoundingClientRect().top > 0);
    scroller().scrollTop += mid.getBoundingClientRect().top + 60;
    for (let i = 0; i < 5; i++) await frame();
    const caret = document.caretPositionFromPoint(400, 12);
    const top = () => { const r = document.createRange(); r.setStart(caret.offsetNode, caret.offset); r.setEnd(caret.offsetNode, caret.offset + 1); return r.getBoundingClientRect().top; };
    const start = top();
    const moved = {};
    const steps = { larger: { fontSize: 17 }, largest: { fontSize: 24 }, wide: { fontSize: 24, width: null }, narrow: { fontSize: 14, width: 616 }, bubble: { width: 616, promptStyle: "bubble", promptBold: true }, markdown: { width: 616, promptMarkdown: true }, serif: { fontFamily: "Georgia" }, back: {} };
    for (const [name, change] of Object.entries(steps)) {
      send({ type: "theme", dark: false, look: look(change) });
      let worst = 0;
      for (let i = 0; i < 12; i++) { await frame(); worst = caret.offsetNode.isConnected ? Math.max(worst, Math.abs(top() - start)) : 9999; }
      moved[name] = Math.round(worst * 10) / 10;
    }
    return { start, moved };
  });
  check("a change of size, width, font or prompt keeps the line being read", Object.values(place.moved).every((px) => px <= 2), place);

  const steps = await page.evaluate(async () => {
    const line = () => { const c = document.caretPositionFromPoint(400, 12); return [c.offsetNode.data?.slice(0, 8), c.offset]; };
    const before = line();
    for (const size of [15, 16, 17, 18, 19, 20, 19, 18, 17, 16, 15, 14]) { send({ type: "theme", dark: false, look: look({ fontSize: size }) }); for (let i = 0; i < 4; i++) await frame(); }
    return { before, after: line() };
  });
  check("sizes up and down again end at the same line", JSON.stringify(steps.before) === JSON.stringify(steps.after), steps);

  const end = await page.evaluate(async () => {
    scroller().scrollTop = scroller().scrollHeight; await frame(); await frame();
    const lefts = [];
    for (const change of [{ fontSize: 22 }, { width: null }, {}]) { send({ type: "theme", dark: false, look: look(change) }); for (let i = 0; i < 5; i++) await frame(); lefts.push(left()); }
    return lefts;
  });
  check("a reader at the end stays at the end through a change", end.every((px) => px <= 2), end);

  for (const width of [1200, 500]) {
    await page.setViewportSize({ width, height: 900 });
    const columns = await page.evaluate(async () => {
      const out = {};
      for (const [name, wide] of [["616", 616], ["812", 812], ["4000", 4000], ["whole", null]]) {
        send({ type: "theme", dark: false, look: look({ width: wide }) });
        await frame(); await frame();
        const box = document.querySelector(".turn").getBoundingClientRect();
        out[name] = { width: Math.round(box.width + 42), even: Math.abs(box.left - (innerWidth - box.right)) < 0.2, sideways: scroller().scrollWidth - scroller().clientWidth };
      }
      return out;
    });
    const wanted = { 616: 616, 812: 812, 4000: 4000, whole: 4000 };
    check(`${width}: the column is as wide as set, centred and never wider than the page`, Object.entries(columns).every(([name, c]) => c.width === Math.min(wanted[name], width) && c.even && c.sideways === 0), columns);
  }
  await page.setViewportSize({ width: 1000, height: 700 });
  for (const [theme, dark, own] of [["light", false, "#fff2cc"], ["dark", true, "#4a3b12"]]) for (const style of ["block", "bubble", "plain"]) {
    await page.evaluate(async ([dark, style, own]) => { send({ type: "theme", dark, look: look({ promptStyle: style, promptMarkdown: true, promptColor: own, fontFamily: "Georgia", fontSize: 16 }) }); await frame(); scroller().scrollTop = 0; await frame(); }, [dark, style, own]);
    await shot(page, `appearance-${theme}-${style}`);
  }
  check("appearance: no errors", errors.length === 0, errors);
  await close();
}

/** Steps of the work line and the user's message, where a long text beside them or a small room could break them. */
async function lines() {
  const { page, errors, close } = await open("t=light&stream=0", { width: 1200, height: 900 });
  const fonts = [["default", {}], ["mono", { fontFamily: "JetBrains Mono", fontSize: 16, width: 928 }], ["large", { fontSize: 36, width: 2088 }]];
  for (const width of [1200, 500]) for (const [font, change] of fonts) {
    await page.setViewportSize({ width, height: 900 });
    const steps = await page.evaluate(async (change) => {
      const time = new Date().toISOString();
      const long = "R=E:/dev/projects/personal/my-air git -C $R status --short; git -C $R log --oneline -20 ".repeat(4);
      const tool = (id, name, state, summary = long, patch = null) => ({ kind: "tool", id, name, summary, state, input: { command: long }, result: "x", truncated: false, patch, images: [] });
      const patch = { file: `C:/a/${"VeryLongNameOfAClass".repeat(8)}.kt`, hunks: [{ oldStart: 1, newStart: 1, lines: Array.from({ length: 12 }, () => "+a") }] };
      const items = [tool("a", "Bash", "done"), tool("b", "Bash", "denied"), tool("c", "mcp__idea__my_air_set_brief", "running"), tool("d", "mcp__server__" + "a_very_long_name_".repeat(12), "denied"),
        tool("e", "Bash", "error"), tool("f", "Edit", "done", "short", patch)];
      send({ type: "reset", dark: false, look: look(change), turns: [{ id: "s", prompt: null, state: "done", started: time, ended: time, items }] });
      await frame(); await frame();
      document.querySelector(".work .fold").click();
      await frame(); await frame();
      const oneLine = (e) => { const r = document.createRange(); r.selectNodeContents(e); return new Set([...r.getClientRects()].map((c) => Math.round(c.top))).size === 1; };
      const row = document.querySelector(".work .step .fold").clientWidth;
      const steps = [...document.querySelectorAll(".step")].map((step) => {
        const fold = step.querySelector(".fold"), name = step.querySelector("b"), mark = step.querySelector(".mark"), summary = step.querySelector(".summary");
        const cut = name.scrollWidth > name.clientWidth;
        const inside = (e) => e.getBoundingClientRect().right <= fold.getBoundingClientRect().right + 0.5;
        const ok = oneLine(name) && oneLine(summary) && fold.getBoundingClientRect().height < parseFloat(getComputedStyle(fold).lineHeight) * 1.5 &&
          inside(summary) && (!mark || inside(mark) && mark.scrollWidth <= mark.clientWidth && oneLine(mark)) && (!cut || name.clientWidth >= row * 0.4) && name.title === name.textContent;
        return { name: name.textContent.slice(0, 27), ok, cut, width: name.clientWidth };
      });
      const counts = [...document.querySelectorAll(".fig-head .added, .fig-head .removed")].every(oneLine);
      return { steps, counts, sideways: scroller().scrollWidth - scroller().clientWidth };
    }, change);
    check(`${width} ${font}: a step is one line, its name whole up to half of it, its state in sight`,
      steps.steps.length === 6 && steps.steps.every((s) => s.ok) && !steps.steps[0].cut && steps.steps[3].cut && steps.counts && steps.sideways === 0, steps);
    if (font === "mono") await shot(page, `lines-steps-${width}`);
  }

  for (const width of [1200, 320]) for (const [font, change] of [...fonts, ["small", { fontSize: 8, width: 464 }]]) for (const promptStyle of ["block", "bubble", "plain"]) {
    await page.setViewportSize({ width, height: 900 });
    const prompts = await page.evaluate(async ([change, promptStyle]) => {
      const time = new Date().toISOString();
      const turn = (id, text, markdown, images = 0) => ({ id, prompt: { text, images: Array(images).fill(null), time, pastes: [] }, state: "done", started: time, ended: time, items: [{ kind: "text", id: "a", markdown, streaming: false }] });
      const words = "words that fill the line up to its very end ".repeat(6);
      send({ type: "reset", dark: false, look: look({ promptColor: "#223344", ...change, promptStyle }), turns: [turn("a", "tak", words, 12), turn("b", "tak", `${words}\n\n\`\`\`\n${words}\n\`\`\``, 12), turn("c", "tak", "end")] });
      await frame(); await frame();
      scroller().scrollTop = 0;
      await frame();
      const rem = parseFloat(getComputedStyle(document.documentElement).fontSize);
      const turns = [...document.querySelectorAll(".turn")];
      return turns.map((turn, i) => {
        const box = turn.querySelector(".prompt").getBoundingClientRect(), time = turn.querySelector("time");
        const meta = time.parentElement.getBoundingClientRect();
        const before = i ? Math.max(...[...turns[i - 1].children].map((e) => e.getBoundingClientRect().bottom)) : scroller().getBoundingClientRect().top + scroller().scrollTop * -1;
        return {
          lines: (box.height - (turn.querySelector(".prompt-text").getBoundingClientRect().height)) / rem, text: turn.querySelector(".prompt-text").getBoundingClientRect().height / rem,
          above: meta.bottom <= box.top, clear: meta.top - before, right: Math.abs(meta.right - box.right), left: meta.left,
          between: i ? (box.top - turns[i - 1].getBoundingClientRect().bottom) / rem : 0, color: getComputedStyle(time).color,
        };
      });
    }, [change, promptStyle]);
    check(`${width} ${font} ${promptStyle}: a word is a block of one line, its time above it in the room between turns`,
      prompts.length === 3 && prompts.every((p, i) => Math.abs(p.text - 1.6) < 0.05 && Math.abs(p.lines - (promptStyle === "plain" ? 0 : 1.2)) < 0.05 && p.above && p.clear > 0 && p.right < 1 && p.left >= 0 && Math.abs(p.between - (i ? 2.25 : 0)) < 0.05 && p.color === "rgb(100, 104, 116)"),
      prompts.map((p) => Object.fromEntries(Object.entries(p).map(([k, v]) => [k, typeof v === "number" ? Math.round(v * 100) / 100 : v]))));
  }

  await page.setViewportSize({ width: 1600, height: 900 });
  const cut = await page.evaluate(async () => {
    const time = new Date().toISOString();
    const state = () => { const text = document.querySelector(".prompt-text"), more = document.querySelector(".prompt .more"); return { cut: text.scrollHeight > text.clientHeight + 1, more: more?.textContent ?? null, under: !more || more.getBoundingClientRect().top >= text.getBoundingClientRect().bottom, faded: getComputedStyle(text).maskImage !== "none" }; };
    send({ type: "reset", dark: false, look: look({ width: null }), turns: [{ id: "l", prompt: { text: "word ".repeat(300), images: [], time, pastes: [] }, state: "done", started: time, ended: time, items: [] }] });
    await frame(); await frame();
    const wide = state();
    send({ type: "theme", dark: false, look: look({ width: 400 }) });
    await frame(); await frame();
    const narrow = state();
    document.querySelector(".prompt .more")?.click();
    await frame(); await frame();
    return { wide, narrow, opened: state() };
  });
  const is = (s, cut, more) => s.cut === cut && s.more === more && s.under && s.faded === cut;
  check("Show all stands under a message that is cut, and only there", is(cut.wide, false, null) && is(cut.narrow, true, "Show all") && is(cut.opened, false, "Show less"), cut);

  await page.setViewportSize({ width: 1000, height: 620 });
  for (const [theme, dark] of [["light", false], ["dark", true]]) for (const promptStyle of ["block", "bubble", "plain"]) {
    await page.evaluate(async ([dark, promptStyle]) => {
      const time = new Date().toISOString();
      const turn = (id, text, images, markdown) => ({ id, prompt: { text, images: Array(images).fill(null), time, pastes: [] }, state: "done", started: time, ended: time, items: [{ kind: "text", id: "a", markdown, streaming: false }] });
      send({ type: "reset", dark, look: look({ promptStyle, fontFamily: "JetBrains Mono", fontSize: 16, width: 928 }), turns: [turn("a", "Why is the list slow?", 2, "It reads every transcript first, which takes four seconds on a cold cache, and only then shows what it kept from the last run, right up to the end of the line."), turn("b", "tak", 0, "Done:\n\n```kotlin\nval cached = readCache()\n```"), turn("c", "push", 0, "Pushed.")] });
      await frame(); await frame(); scroller().scrollTop = 0; await frame();
    }, [dark, promptStyle]);
    await shot(page, `lines-prompt-${theme}-${promptStyle}`);
  }
  check("lines: no errors", errors.length === 0, errors);
  await close();
}

/** Code, links and lists within the text, and the code font the page brings. */
async function prose() {
  const answer = `2. **Interaktywna mapa przepływu SVG (\`Impact Flow Map\`)** — [flowGraph.ts](src/flowGraph.ts), [ImpactFlowGraph.tsx](src/ImpactFlowGraph.tsx), [ImpactView.tsx](src/ImpactView.tsx:12), [view.css](src/view.css):
   - 3-kolumnowy graf skierowany: **\`ENTRY POINTS\` → \`CHANGED IN PR\` → \`EFFECTS & CALLEES\`** z płynnymi krzywymi Béziera i strzałkami (bez żadnych zewnętrznych bibliotek wykresowych, w pełni zgodny z wszystkimi 4 motywami i trybem light/dark).
   - **Hover focus**: najechanie na dowolny węzeł podświetla całą powiązaną ścieżkę upstream + downstream i przygasza resztę grafu.
   - **Kliknięcie węzła**: skacze prosto do pliku i linii w \`DiffViewer\` (dla plików w PR) albo otwiera linię w Bitbuckecie (dla plików spoza PR).
   - **Filtr \`Full flow | Risks & effects\`**: pozwala jednym kliknięciem zawęzić mapę wyłącznie do ryzyk bezpieczeństwa i efektów ubocznych.
3. **Weryfikacja:**
   - **Build + Vitest**: \`npm run build\` oraz \`npm test\` — **24 pliki testowe / 183 testy na zielono** (w tym nowy [wasmAuditAndFlow.test.ts](src/wasmAuditAndFlow.test.ts) uruchamiany na prawdziwych gramatykach \`.wasm\`).
   - **E2E w przeglądarce (\`http://localhost:5173/view.html\`)**: zweryfikowano 3-kolumnową mapę SVG (12 węzłów, 9 krawędzi bez nachodzenia tekstów), podświetlanie ścieżki na hover (\`WorkflowService.canMerge\`), filtrowanie \`Risks & effects\`, oraz kliknięcie węzła przenoszące do \`WorkflowService.java\` w diffie — 0 błędów w konsoli.
     - trzeci poziom, zażółć gęślą jaźń
     - i drugi punkt`;
  const icons = `${["a.ts", "App.tsx", "a.js", "Main.kt", "Main.java", "a.css", "a.html", "package.json", "README.md", "pom.xml", "run.sh", "a.sql", "a.png", "Makefile"].map((f) => `[${f}](${f})`).join(" ")} and [a web link](https://x.dev)\n\n\`\`\`ts\nconst a = b => c !== d; // zażółć ├── │\n\`\`\``;
  for (const theme of ["light", "dark"]) {
    const { page, errors, requests, close } = await open(`t=${theme}&stream=0`, { width: 900, height: 860 });
    const show = (markdown, change) => page.evaluate(async ([markdown, change]) => {
      const time = new Date().toISOString();
      send({ type: "reset", dark: document.documentElement.dataset.theme === "dark", look: look(change), turns: [{ id: "a", prompt: null, state: "done", started: time, ended: time, items: [{ kind: "text", id: "a", streaming: false, markdown }] }] });
      const heights = [];
      for (let i = 0; i < 20; i++) { await frame(); heights.push(document.querySelector(".md").getBoundingClientRect().height); }
      scroller().scrollTop = 0;
      await frame();
      return heights;
    }, [markdown, change]);

    const heights = await show(answer, {});
    const font = await page.evaluate(() => {
      const wide = (weight, family) => { const c = document.createElement("canvas").getContext("2d"); c.font = `${weight} 100px ${family}`; return c.measureText("ąół→│").width; };
      return { loaded: [...document.fonts].map((f) => `${f.family} ${f.weight} ${f.status}`), widths: [400, 700].map((w) => Math.round(wide(w, '"JetBrains Mono"'))), policy: document.querySelector("meta[http-equiv]").content };
    });
    check(`${theme}: code stands in the page's own font from the first frame`, font.loaded.length === 2 && font.loaded.every((f) => f.endsWith(" loaded")) && font.widths.every((w) => w === 300) && heights.every((h) => h === heights.at(-1)) &&
      requests.every((r) => r.startsWith("file:") || r.startsWith("data:")) && /font-src data:;/.test(font.policy) && !/img-src|connect-src|https?:/.test(font.policy), { ...font, heights: heights.slice(0, 3) });

    await show(`${answer}\n\n${icons}\n\n| [t.ts](t.ts) |\n|---|\n| \`x\` |`, {});
    const contrasts = await page.evaluate(() => {
      const c = document.createElement("canvas").getContext("2d", { willReadFrequently: true });
      const rgb = (color) => { c.fillStyle = color; c.fillRect(0, 0, 1, 1); return [...c.getImageData(0, 0, 1, 1).data].slice(0, 3); };
      const lum = (color) => rgb(color).map((v) => v / 255).map((v) => (v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4)).reduce((sum, v, i) => sum + v * [0.2126, 0.7152, 0.0722][i], 0);
      const ratio = (a, b) => { const [low, high] = [lum(a), lum(b)].sort((x, y) => x - y); return Math.round((high + 0.05) / (low + 0.05) * 100) / 100; };
      const root = getComputedStyle(document.documentElement), code = getComputedStyle(document.querySelector(".md li code")), link = getComputedStyle(document.querySelector(".md a")).color;
      const on = (name) => root.getPropertyValue(name);
      return { code: ratio(code.color, code.backgroundColor), links: ["--bg", "--side", "--soft", "--code"].map((g) => ratio(link, on(g))), icons: Math.min(...[...document.querySelectorAll(".file-icon")].map((i) => ratio(getComputedStyle(i).stroke, on("--bg")))) };
    });
    check(`${theme}: code and links are readable on every ground they stand on`, contrasts.code >= 4.5 && contrasts.links.every((c) => c >= 4.5) && contrasts.icons >= 3, contrasts);

    const file = page.locator(".md a.file").first(), web = page.locator(".md a:not(.file)").first();
    const line = (link) => link.evaluate((e) => getComputedStyle(e).textDecorationLine);
    await page.mouse.move(890, 5);
    const rest = await line(file), webRest = await line(web);
    await file.hover();
    const hover = await line(file);
    await page.mouse.move(890, 5);
    await page.keyboard.press("Tab");
    await file.focus();
    const focus = await line(file);
    check(`${theme}: a link to a file is underlined under the pointer and with the focus only, a web link always`, rest === "none" && hover === "underline" && focus === "underline" && webRest === "underline", { rest, hover, focus, webRest });

    // Every width moves the breaks to other places.
    const parted = [], cut = [];
    let broken = 0;
    await show(`${answer}\n\n${"word [aVeryLongNameOfAFile.ts](x.ts) ".repeat(6)}\n\n${icons}`, {});
    for (let width = 260; width <= 900; width += 16) {
      await page.setViewportSize({ width, height: 860 });
      const at = await page.evaluate(async () => {
        await frame();
        const apart = [...document.querySelectorAll(".md a.file")].filter((a) => {
          const icon = a.querySelector("svg").getBoundingClientRect(), r = document.createRange();
          r.setStart(a.lastChild, 0); r.setEnd(a.lastChild, 1);
          const first = r.getBoundingClientRect();
          return !(first.left - icon.right >= 0 && first.left - icon.right < icon.width && icon.top >= first.top - 1 && icon.bottom <= first.bottom + 1);
        }).map((a) => a.textContent);
        // Text to the edge of a part's ground, for code on more than one line.
        const bare = [], split = [...document.querySelectorAll(".md li code")].filter((c) => c.getClientRects().length > 1);
        for (const c of split) {
          const r = document.createRange(); r.selectNodeContents(c);
          const texts = [...r.getClientRects()], pad = parseFloat(getComputedStyle(c).paddingLeft);
          [...c.getClientRects()].forEach((part, i) => { if (texts[i].left - part.left < pad - 0.5 || part.right - texts[i].right < pad - 0.5) bare.push(c.textContent); });
        }
        return { apart, bare, split: split.length, sideways: scroller().scrollWidth - scroller().clientWidth };
      });
      if (at.apart.length || at.sideways) parted.push([width, at.apart, at.sideways]);
      if (at.bare.length) cut.push([width, at.bare]);
      broken += at.split;
    }
    check(`${theme}: an icon stays with the first letter at every break, and each part of broken code has its ground`, parted.length === 0 && cut.length === 0 && broken > 20, { parted, cut, broken });

    for (const width of [900, 280]) {
      await page.setViewportSize({ width, height: 860 });
      const lists = await page.evaluate(async () => {
        await frame();
        const rem = parseFloat(getComputedStyle(document.documentElement).fontSize);
        const at = (selector) => { const r = document.createRange(); r.selectNodeContents(document.querySelector(selector)); return r.getClientRects()[0].left / rem; };
        const top = (e) => e.getBoundingClientRect();
        const items = [...document.querySelectorAll(".md > ol > li:first-child > ul > li")];
        return {
          steps: [at(".md > ol > li") - top(document.querySelector(".md")).left / rem, at(".md ol > li > ul > li") - at(".md > ol > li"), at(".md li li li") - at(".md ol > li > ul > li")],
          between: (top(items[1]).top - top(items[0]).bottom) / rem, room: top(document.querySelector(".md li li li")).width / rem,
        };
      });
      const wanted = width === 900 ? 2.75 : 1.5;
      check(`${theme} ${width}: each level of a list steps in alike, items follow without a gap`, lists.steps.every((s) => Math.abs(s - wanted) < 0.35) && lists.between === 0 && lists.room > 8, lists);
      await shot(page, `prose-${theme}-${width}`);
    }

    await page.setViewportSize({ width: 960, height: 860 });
    await show(`${answer}\n\n${icons}`, { fontFamily: "Google Sans", fontSize: 15, width: 870 });
    await shot(page, `prose-${theme}-google-sans`);
    const own = await page.evaluate(async () => {
      send({ type: "theme", dark: document.documentElement.dataset.theme === "dark", look: look({ codeFamily: "Courier New", codeColor: "#123456" }) });
      await frame(); await frame();
      const of = (selector) => { const s = getComputedStyle(document.querySelector(selector)); return [s.fontFamily.split(",")[0], s.color]; };
      return { inline: of(".md li code"), block: of(".code code"), keyword: of(".hljs-keyword") };
    });
    check(`${theme}: the code font set is that of all code, the colour that of code within the text`, own.inline[0] === '"Courier New"' && own.block[0] === '"Courier New"' && own.inline[1] === "rgb(18, 52, 86)" && own.block[1] !== own.inline[1] && own.keyword[1] !== own.inline[1], own);
    check(`${theme}: prose, no errors`, errors.length === 0, errors);
    await close();
  }
}

/** Selected text goes to the plugin by itself. The page only posts it, so nothing here comes near a clipboard. */
async function selecting() {
  const { page, errors, close } = await open("t=light&stream=0", { width: 1000, height: 1200 });
  // Not the time of the day: at 22 it would be found where the table's 22 is looked for.
  const time = new Date(2026, 0, 1, 14, 5).toISOString();
  const answer = "First words of the answer.\n\nSecond paragraph here.\n\n```kotlin\nfun a() {\n    b()\n}\n```\n\n| Name | Size |\n|---|---|\n| one | 11 |\n| two | 22 |\n\nLast line of it.";
  const patch = { file: "C:/a/Some.kt", hunks: [{ oldStart: 41, newStart: 41, lines: [" same", "-old", "+new"] }] };
  const tool = { kind: "tool", id: "e", name: "Edit", summary: "Some.kt", state: "done", input: { file_path: "C:/a/Some.kt" }, result: "result one\n  result two", truncated: false, patch, images: [] };
  const turns = [
    { id: "a", prompt: { text: "A question", images: [null, null], time, pastes: [] }, state: "done", started: time, ended: time, items: [{ kind: "text", id: "t", streaming: false, markdown: answer }] },
    { id: "b", prompt: { text: "Another question", images: [], time, pastes: [] }, state: "interrupted", started: time, ended: time, items: [tool, { kind: "text", id: "u", streaming: false, markdown: "Closing words." }] },
  ];
  const reset = (change = {}) => page.evaluate(async ([turns, change]) => { send({ type: "reset", dark: false, look: look(change), turns }); await frame(); await frame(); scroller().scrollTop = 0; await frame(); posted.length = 0; }, [turns, change]);
  const copies = async (wait = 150) => { await page.waitForTimeout(wait); return page.evaluate(() => posted.splice(0).filter((m) => m.type === "copy").map((m) => m.text)); };
  /** The place of [text], at its first letter or past its last. */
  const at = (text, end = false, nth = 0) => page.evaluate(([text, end, nth]) => {
    const walk = document.createTreeWalker(document.querySelector(".thread"), NodeFilter.SHOW_TEXT);
    for (let node; (node = walk.nextNode());) {
      const i = node.data.indexOf(text);
      if (i < 0 || node.parentElement.closest(".sr-only") || nth-- > 0) continue;
      const r = document.createRange(); r.setStart(node, end ? i + text.length - 1 : i); r.setEnd(node, end ? i + text.length : i + 1);
      const b = r.getBoundingClientRect();
      return [end ? b.right - 0.5 : b.left + 0.5, b.top + b.height / 2];
    }
    throw new Error(`no text ${text}`);
  }, [text, end, nth]);
  const drag = async (from, to, during = async () => {}) => {
    // A press on selected text would drag that text away.
    await page.evaluate(() => getSelection().removeAllRanges());
    await page.mouse.move(...from); await page.mouse.down(); await page.mouse.move(to[0], to[1], { steps: 8 });
    await during();
    await page.mouse.up();
  };
  const ctrlC = () => page.evaluate(() => getSelection().toString());

  await reset();
  let during;
  await drag(await at("words of"), await at("the answer", true), async () => { during = await copies(); });
  const dragged = await copies(), kept = await ctrlC();
  const sign = await page.evaluate(() => { const s = document.querySelector(".sign"); return s && [s.textContent, scroller().scrollHeight]; });
  await shot(page, "selecting-copied");
  check("a dragged selection is copied once the button is let go, and stays", during.length === 0 && dragged.join("|") === "words of the answer" && kept === dragged[0], { during, dragged, kept });
  await page.waitForTimeout(1400);
  const gone = await page.evaluate(() => [document.querySelector(".sign") === null, scroller().scrollHeight]);
  check("a sign says so for a moment and moves nothing", sign?.[0] === "Copied" && gone[0] && gone[1] === sign[1], { sign, gone });

  await page.mouse.click(700, 1150);
  const cleared = await copies();
  const word = await at("Second");
  await page.mouse.dblclick(...word);
  const double = await copies();
  await page.mouse.click(...word);
  await copies();
  await page.waitForTimeout(600);
  await page.mouse.click(...word, { clickCount: 3 });
  const triple = await copies();
  check("a click that clears copies nothing, a double click a word, a triple click a paragraph", cleared.length === 0 && double.at(-1)?.trim() === "Second" && double.length === 1 && triple.at(-1)?.trim() === "Second paragraph here.", { cleared, double, triple });

  await page.waitForTimeout(600);
  await page.mouse.click(...await at("Last line"));
  await page.waitForTimeout(600);
  await page.mouse.click(...await at("Second"));
  await page.keyboard.down("Shift"); await page.mouse.click(...await at("here", true)); await page.keyboard.up("Shift");
  const shift = await copies();
  await page.keyboard.down("Shift"); await page.mouse.click(...await at("here", true)); await page.keyboard.up("Shift");
  const again = await copies();
  await page.mouse.click(500, 700, { button: "right" });
  const right = await copies();
  check("a Shift+click copies, the same selection again does not, nor does the right button", shift.join("|") === "Second paragraph here" && again.length + right.length === 0, { shift, again, right });

  await page.keyboard.press("Shift+ArrowLeft"); await page.keyboard.press("Shift+ArrowLeft");
  const early = await copies(100), settled = await copies(700), later = await copies(700);
  check("a selection by keys is copied when they have rested", early.length === 0 && settled.join("|") === "Second paragraph he" && later.length === 0, { early, settled, later });

  await page.evaluate(async () => {
    send({ type: "theme", dark: false, look: look({ fontSize: 17 }) }); await frame();
    for (let i = 1; i < 20; i++) { send({ type: "turn", turn: live("word ".repeat(i)) }); await frame(); }
    send({ type: "theme", dark: true, look: look() }); await frame();
  });
  const passive = await copies(600), still = await ctrlC();
  check("an answer being written and another look copy nothing", passive.length === 0 && still === "Second paragraph he", { passive, still });

  await reset();
  await drag(await at("A question"), await at("Closing words.", true));
  const across = (await copies())[0] ?? "";
  const words = /Copy|Prompt|images|Interrupted|Open diff|kotlin|Edit|\d\d:\d\d|\+1|−1|41/;
  check("over two turns the text has its breaks, the code its indentation, and no word of the page's own",
    /^A question\n+First words of the answer\.\n+Second paragraph here\.\n+fun a\(\) \{\n    b\(\)\n\}\n+Name\tSize\n+one\t11\n+two\t22\n+Last line of it\.\n+Another question\n+Some\.kt\n+ same\n-old\n\+new\n+Closing words\.$/.test(across) && !words.test(across) && across === await ctrlC(), { across });

  await page.locator(".work .fold").first().click();
  await page.locator(".steps .fold").first().click();
  await copies();
  await drag(await at("result one"), await at("result two", true));
  const result = await copies();
  await drag(await at("one"), await at("22", true));
  const table = await copies();
  check("a step's result and a table are copied as they stand", result.join("|") === "result one\n  result two" && /^one\t11\n+two\t22$/.test(table.join("|")), { result, table });
  await page.getByRole("button", { name: "Copy result" }).click();
  const button = await copies();
  check("a Copy button copies its own text only", button.join("|") === "result one\n  result two", button);

  await page.evaluate(async () => { send({ type: "reset", dark: false, look: look(), turns: [live("```mermaid\nflowchart TD\n  A[Alphabet] --> B[Beta]\n```", false)] }); await frame(); await frame(); await drawn(); });
  await page.getByRole("button", { name: "Enlarge" }).click();
  await page.waitForTimeout(200);
  await copies();
  const label = await page.evaluate(() => { const e = [...drawings(document.querySelector("dialog"))[0].querySelectorAll("text, span")].find((t) => t.textContent.trim() === "Alphabet").getBoundingClientRect(); return [e.left + e.width / 2, e.top + e.height / 2]; });
  await page.mouse.dblclick(...label);
  const enlarged = await copies();
  await shot(page, "selecting-enlarged");
  const above = await page.evaluate(() => document.querySelector(".sign")?.matches(":popover-open"));
  check("a label in the enlarged diagram is copied, with the sign above it", enlarged.at(-1)?.trim() === "Alphabet" && above, { enlarged, above });
  await page.keyboard.press("Escape");

  await reset({ copySelection: false });
  await drag(await at("words of"), await at("the answer", true));
  const off = await copies();
  await page.evaluate(async () => { send({ type: "theme", dark: false, look: look() }); await frame(); });
  const on = await copies();
  await drag(await at("Second"), await at("paragraph", true));
  check("switched off it copies nothing, and switched on only what is selected from then on", off.length + on.length === 0 && (await copies()).join("|") === "Second paragraph", { off, on });

  // A long way, with the button held, through turns that come into the page and would leave it again.
  await page.evaluate(async () => {
    const time = new Date().toISOString();
    send({ type: "reset", dark: false, look: look(), turns: Array.from({ length: 200 }, (_, i) => ({ id: `n${i}`, prompt: null, state: "done", started: time, ended: time, items: [{ kind: "text", id: "a", streaming: false, markdown: `Mark${i}. ${"some words of it ".repeat(40)}` }] })) });
    await frame(); await frame(); scroller().scrollTop = 0; await frame(); await frame(); posted.length = 0;
  });
  const ofMarks = (text) => [...(text ?? "").matchAll(/Mark(\d+)\./g)].map((m) => Number(m[1]));
  await page.mouse.move(...await at("Mark2.")); await page.mouse.down(); await page.mouse.move(500, 600, { steps: 5 });
  for (let i = 0; i < 12; i++) { await page.mouse.wheel(0, 900); await page.waitForTimeout(40); await page.mouse.move(500, 600 + i); }
  await page.mouse.up();
  const long = ofMarks((await copies(400))[0]);
  check("a selection many screens long has every turn in it", long.length > 60 && long[0] === 2 && long.every((n, i) => n === i + 2), { turns: long.length, from: long[0], to: long.at(-1) });

  await page.evaluate(async () => { scroller().scrollTop = scroller().scrollHeight / 2; await frame(); await frame(); });
  await page.mouse.click(500, 600);
  await copies();
  await page.keyboard.press("Control+a");
  const everything = await copies(900);
  const refusal = await page.evaluate(() => [document.querySelector(".sign")?.textContent, document.querySelectorAll("[data-gap]").length]);
  await shot(page, "selecting-hole");
  check("everything selected with turns out of the page is not copied with a hole, and the page says so", everything.length === 0 && /^Not copied/.test(refusal[0]) && refusal[1] > 0, { copied: everything.length, refusal });
  check("selecting: no errors", errors.length === 0, errors);
  await close();
}

/** Pasted text and long messages: all of them can be read, whatever the look, and however the page draws them anew. */
async function messages() {
  const { page, errors, close } = await open("t=light&stream=0", { width: 1000, height: 900 });
  await page.evaluate(() => {
    const time = new Date().toISOString();
    window.log = (n) => Array.from({ length: n }, (_, i) => `line ${i + 1} <b>x</b> **y**`).join("\n");
    /** A prompt of [parts]; a pasted one is [text]. */
    window.prompt_ = (id, parts, rest = {}) => {
      let text = "";
      const pastes = [];
      for (const part of parts) {
        if (text) text += "\n\n";
        const from = text.length;
        text += Array.isArray(part) ? part[0] : part;
        if (Array.isArray(part)) pastes.push({ from, to: text.length });
      }
      return { id, prompt: { text, images: [], time, pastes }, state: "done", started: time, ended: time, items: [{ kind: "text", id: "a", markdown: "Answer.", streaming: false }], ...rest };
    };
    window.settled = async () => { await frame(); await frame(); };
    window.turnOf = (id) => document.querySelector(`[data-turn="${id}"]`);
    window.shown = (id) => ({
      typed: [...turnOf(id).querySelectorAll(".prompt-text")].map((e) => e.innerText.trim()), pasted: [...turnOf(id).querySelectorAll(".pasted-text")].map((e) => e.textContent),
      buttons: [...turnOf(id).querySelectorAll(".prompt button:not(.prompt-action)")].map((e) => e.textContent), markup: turnOf(id).querySelectorAll(".pasted b, .pasted strong").length,
    });
  });
  for (const promptStyle of ["block", "bubble", "plain"]) for (const promptMarkdown of [false, true]) {
    const seen = await page.evaluate(async ([promptStyle, promptMarkdown]) => {
      send({ type: "reset", dark: false, look: look({ promptStyle, promptMarkdown, fontFamily: "Google Sans", fontSize: 19, width: 900 }), turns: [
        prompt_("a", ["See this:", [log(3)], "and this:", [log(200)], "Which one?"]), prompt_("b", [[log(5000)]]), prompt_("c", [["long ".repeat(900)]])] });
      await settled();
      scroller().scrollTop = 0;
      await settled();
      const folded = shown("a");
      turnOf("a").querySelector(".prompt .more").click();
      await settled();
      const opened = shown("a");
      turnOf("a").querySelector(".prompt .more").click();
      await settled();
      const again = shown("a");
      turnOf("b").querySelector(".prompt .more").click();
      await settled();
      const huge = shown("b").pasted[0] === log(5000), wide = turnOf("b").querySelector(".pasted").scrollWidth <= turnOf("b").clientWidth;
      turnOf("b").querySelector(".prompt .more").click();
      await settled();
      return { folded, opened: opened.pasted[1] === log(200) && opened.buttons.join() === "Show less", again: JSON.stringify(again) === JSON.stringify(folded), huge, wide, line: shown("c").buttons.join() };
    }, [promptStyle, promptMarkdown]);
    const f = seen.folded;
    check(`${promptStyle}, ${promptMarkdown ? "Markdown" : "plain text"}: pasted text shows as it is beside the typed words, a long one opens whole and folds again`,
      f.typed.join("|") === "See this:|and this:|Which one?" && f.pasted.length === 2 && f.pasted[0].split("\n").length === 3 && f.pasted[1].split("\n").length === 6 && f.buttons.join() === "Show all 200 lines" && f.markup === 0 &&
      seen.opened && seen.again && seen.huge && seen.wide && seen.line === "Show the whole line", seen);
    await page.evaluate(async () => { scroller().scrollTop = 0; await settled(); });
    if (!promptMarkdown || promptStyle === "block") await shot(page, `messages-${promptStyle}${promptMarkdown ? "-markdown" : ""}`);
  }

  for (const promptStyle of ["block", "bubble", "plain"]) {
    const long = await page.evaluate(async (promptStyle) => {
      const text = Array.from({ length: 5000 }, (_, i) => `typed ${i + 1}`).join("\n");
      const state = () => { const t = turnOf("long").querySelector(".prompt-text"); return [turnOf("long").querySelector(".prompt .more")?.textContent, t.scrollHeight > t.clientHeight + 1, t.textContent === text].join(); };
      const click = async () => { turnOf("long").querySelector(".prompt .more").click(); await settled(); return state(); };
      const go = async (top) => { scroller().scrollTop = top; await settled(); };
      const others = (from) => Array.from({ length: 40 }, (_, i) => prompt_(`o${from + i}`, ["next"]));
      send({ type: "reset", dark: false, look: look({ promptStyle, fontSize: 19 }), turns: [] });
      send({ type: "turn", turn: prompt_("long", [text], { state: "working", ended: null, items: [] }) });
      await settled();
      const seen = { live: state(), opened: await click(), closed: await click() };
      send({ type: "turn", turn: prompt_("long", [text]) });
      await settled();
      seen.done = state();
      others(0).forEach((turn) => send({ type: "turn", turn }));
      await settled();
      seen.away = turnOf("long") === null;
      await go(0);
      seen.back = state();
      seen.openedBack = await click();
      await go(scroller().scrollHeight);
      seen.awayOpen = turnOf("long") === null;
      await go(0);
      seen.stillOpen = state();
      send({ type: "theme", dark: true, look: look({ promptStyle, fontSize: 14, width: 500 }) });
      await settled();
      seen.otherLook = state();
      send({ type: "reset", dark: false, look: look({ promptStyle }), turns: [prompt_("long", [text]), ...others(0)] });
      await settled();
      await go(0);
      return { ...seen, read: state(), openedRead: await click() };
    }, promptStyle);
    const cut = "Show all,true,true", whole = "Show less,false,true";
    check(`${promptStyle}: a long message opens and folds, live, after its turn, drawn again and in another look`,
      [long.live, long.closed, long.done, long.back, long.read].every((s) => s === cut) && [long.opened, long.openedBack, long.stillOpen, long.otherLook, long.openedRead].every((s) => s === whole) && long.away && long.awayOpen, long);
  }
  check("messages: no errors", errors.length === 0, errors);
  await close();
}

/** Turns nobody prompted go on with the talk: close to what was said before, their reason on one line. */
async function continuing() {
  const { page, errors, close } = await open("t=light&stream=0", { width: 1000, height: 900 });
  for (const [name, change] of [["14px", {}], ["Google Sans 19px", { fontFamily: "Google Sans", fontSize: 19, width: 900 }]]) for (const width of [1000, 420]) {
    await page.setViewportSize({ width, height: 900 });
    const seen = await page.evaluate(async (change) => {
      const time = new Date().toISOString();
      const text = (markdown) => ({ kind: "text", id: "a", markdown, streaming: false });
      const tool = { kind: "tool", id: "t", name: "Bash", summary: "ls", state: "done", input: {}, result: "x", truncated: false, patch: null, images: [] };
      const wake = { kind: "notice", id: "w", level: "task", text: `Background task finished: ${"env -u A ./gradlew compileKotlin --rerun ".repeat(9)}`, short: null };
      const turn = (id, items, prompt = null) => ({ id, prompt, state: "done", started: time, ended: time, items });
      const ends = ["A paragraph.", "- a\n- list", "1. a\n\n2. loose list", "```\ncode\n```", "| a |\n|---|\n| 1 |", "> quote"];
      const turns = [turn("first", [text("Go")], { text: "Do it", images: [], time, pastes: [] })];
      ends.forEach((end, i) => turns.push(turn(`p${i}`, [text(`Words.\n\n${end}`)]), turn(`w${i}`, i % 2 ? [wake, tool] : [wake, text("Next.")])));
      turns.push(turn("work", [tool]), turn("plain", [text("Goes on.")]), turn("asked", [text("Yes")], { text: "And?", images: [], time, pastes: [] }));
      send({ type: "reset", dark: false, look: look(change), turns });
      await frame(); await frame();
      const rem = parseFloat(getComputedStyle(document.documentElement).fontSize);
      const drawn = [...document.querySelectorAll(".turn")];
      const solid = (turn) => [...turn.querySelectorAll("p, li, .fig, .table, blockquote, .work, .wake, .prompt")].map((e) => e.getBoundingClientRect());
      const gaps = drawn.slice(1).map((turn, i) => [turn.dataset.turn, (Math.min(...solid(turn).map((b) => b.top)) - Math.max(...solid(drawn[i]).map((b) => b.bottom))) / rem]);
      const line = document.querySelector(".wake"), size = () => line.getBoundingClientRect().height / parseFloat(getComputedStyle(line).lineHeight);
      const closed = { lines: Math.round(size() * 10) / 10, cut: line.scrollWidth > line.clientWidth, whole: line.title === wake.text && line.textContent === wake.text };
      line.click();
      await frame(); await frame();
      const all = [...document.querySelectorAll(".turn")], sum = all.reduce((n, t) => n + t.getBoundingClientRect().height, 0);
      const same = Math.abs(sum - (all.at(-1).getBoundingClientRect().bottom - all[0].getBoundingClientRect().top)) < 0.5;
      return { gaps, closed, opened: size(), same, count: all.length === turns.length };
    }, change);
    const asked = seen.gaps.pop();
    check(`${name}, ${width} wide: a turn without a prompt begins a paragraph's room below, one with a prompt further down`,
      seen.count && seen.gaps.length === 14 && seen.gaps.every(([, gap]) => gap > 0.85 && gap < 1.15) && asked[1] > 3 && asked[1] < 3.4, { gaps: seen.gaps.map(([id, gap]) => [id, Math.round(gap * 100) / 100]), asked });
    check(`${name}, ${width} wide: what woke claude is one line, whole in its tooltip and when opened, and heights stay all a turn takes`,
      seen.closed.lines === 1 && seen.closed.cut && seen.closed.whole && seen.opened >= 2 && seen.same, seen.closed);
    await page.evaluate(async () => { document.querySelector(".wake").click(); scroller().scrollTop = 0; await frame(); });
    await shot(page, `continuing-${name.split(" ")[0]}-${width}`);
  }
  check("continuing: no errors", errors.length === 0, errors);
  await close();
}

/** Claude's work hidden and shown again: no gaps, the same place, a feed of what shows only. */
async function hiding() {
  const { page, errors, close } = await open("t=light&stream=0", { width: 1000, height: 900 });
  const shown = await page.evaluate(async () => {
    const time = new Date(Date.now() - 60000).toISOString();
    const text = (id, markdown) => ({ kind: "text", id, markdown, streaming: false });
    const tool = (id, rest) => ({ kind: "tool", id, name: "Bash", summary: "ls", state: "done", input: { command: "ls" }, result: "x\n".repeat(40), truncated: false, patch: null, images: [], ...rest });
    const edit = tool("e", { name: "Edit", patch: { file: "a.kt", hunks: [{ oldStart: 1, newStart: 1, lines: ["-a", "+b"] }] } });
    const task = { kind: "notice", id: "w", level: "task", text: "Background task finished: cd E:/dev/a && ./gradlew test", short: "Background task finished: ./gradlew test" };
    const turn = (id, items, prompt = null) => ({ id, prompt: prompt && { text: prompt, images: [], time, pastes: [] }, state: "done", started: time, ended: time, items });
    const words = (i, n) => Array.from({ length: n }, (_, k) => `w${i}x${k}`).join(" ");
    window.talk = Array.from({ length: 60 }, (_, i) => [
      turn(`p${i}`, [text("a", words(i, 90)), tool("t"), tool("u"), text("b", "Then **this**."), edit, text("c", words(`${i}c`, 30))], `Prompt ${i}`),
      turn(`h${i}`, [task, tool("t")]), turn(`i${i}`, [task, tool("t"), tool("u")]),
      turn(`s${i}`, [task, tool("t"), text("a", `Said ${words(`${i}s`, 40)}`)]), turn(`j${i}`, [tool("t")]),
    ]).flat();
    window.work = async (showWork, rest = {}) => { send({ type: "theme", dark: false, look: look({ showWork, ...rest }) }); for (let i = 0; i < 6; i++) await frame(); };
    window.hole = () => [...document.querySelectorAll("[data-gap]")].some((g) => { const b = g.getBoundingClientRect(); return b.bottom > 1 && b.top < innerHeight - 1; });
    send({ type: "reset", dark: false, look: look({ showWork: false }), turns: talk });
    for (let i = 0; i < 6; i++) await frame();
    const drawn = [...document.querySelectorAll(".turn")], rem = parseFloat(getComputedStyle(document.documentElement).fontSize);
    const solid = (turn) => [...turn.querySelectorAll("p, .fig, .prompt")].map((e) => e.getBoundingClientRect());
    const gap = (a, b) => (Math.min(...solid(b).map((r) => r.top)) - Math.max(...solid(a).map((r) => r.bottom))) / rem;
    // Of neighbours only: the end of the thread is drawn too.
    const gaps = drawn.slice(1).filter((t, i) => t.previousElementSibling === drawn[i]).map((t) => [t.dataset.turn[0], gap(t.previousElementSibling, t)]);
    const inside = drawn.filter((t) => t.dataset.turn[0] === "p").map((t) => { const [a, b] = t.querySelectorAll("p"); return (b.getBoundingClientRect().top - a.getBoundingClientRect().bottom) / rem; });
    const feed = drawn.map((t) => [+t.getAttribute("aria-posinset"), +t.getAttribute("aria-setsize")]);
    const heights = drawn.every((t) => t.getBoundingClientRect().height > 20);
    return { gaps, inside, feed: feed.every(([p, n]) => n === 120 && p >= 1 && p <= 120) && feed.at(-1)[0] === 120, heights, work: document.querySelectorAll(".work, .wake").length, end: left(), count: drawn.length };
  });
  check("hidden work leaves no gap: a paragraph's room between answers, a message's before one",
    shown.gaps.length > 4 && shown.gaps.every(([kind, gap]) => kind === "p" ? gap > 3 && gap < 3.4 : gap > 0.85 && gap < 1.15) && shown.inside.every((gap) => gap > 0.7 && gap < 1.1) && shown.work === 0 && shown.heights, shown);
  check("the feed counts what shows, and the page opens at its end", shown.feed && shown.end <= 2, shown);

  const kept = await page.evaluate(async () => {
    await work(true);
    const out = {};
    const at = (node) => node.getBoundingClientRect().top;
    const measure = async (name, node, times) => { const start = at(node); let worst = 0; for (let i = 0; i < times; i++) { await work(i % 2 === 1); worst = Math.max(worst, node.isConnected ? Math.abs(at(node) - start) : 9999, hole() ? 9998 : 0); } out[name] = Math.round(worst * 10) / 10; await work(true); };
    const go = async (selector, id, past) => {
      scroller().scrollTop = scroller().scrollHeight * 0.45; for (let i = 0; i < 6; i++) await frame();
      const node = [...document.querySelectorAll(`[data-turn^="${id}"] ${selector}`)].find((n) => at(n) > 100);
      scroller().scrollTop += at(node) + past; for (let i = 0; i < 6; i++) await frame();
      return node;
    };
    await measure("in a text", await go(".md p", "p", 5), 6);
    await measure("in an answer after hidden turns", await go(".md p", "s", 5), 6);
    // On work itself: what comes after it stays.
    const line = await go(".work", "p", 0);
    await measure("on a work line", line.nextElementSibling.querySelector("p"), 1);
    const alone = await go(".work", "h", 0);
    const next = [...document.querySelectorAll('[data-turn^="s"] .md p')].find((n) => at(n) > at(alone));
    await measure("on a turn that goes", next, 1);
    const open = await go(".work", "h", 0);
    open.querySelector(".fold").click(); await frame();
    open.querySelector(".step .fold").click(); await frame(); await frame();
    scroller().scrollTop += 200; await frame(); await frame();
    const below = [...document.querySelectorAll('[data-turn^="s"] .md p')].find((n) => at(n) > at(open));
    await work(false);
    out.opened = below.isConnected && at(below) > -5 && at(below) < innerHeight && !hole();
    out.top = await (async () => { scroller().scrollTop = 0; await work(true); await work(false); return scroller().scrollTop; })();
    scroller().scrollTop = scroller().scrollHeight; await frame(); await frame();
    out.ends = []; for (const on of [true, false, true, false]) { await work(on); out.ends.push(left()); }
    let holes = 0; for (let y = 0; y < scroller().scrollHeight; y += 700) { scroller().scrollTop = y; await frame(); if (hole()) holes++; }
    out.holes = holes;
    return out;
  });
  check("the place being read stays when claude's work goes and comes",
    ["in a text", "in an answer after hidden turns", "on a work line", "on a turn that goes"].every((name) => kept[name] <= 2) && kept.opened && kept.top === 0 && kept.ends.every((px) => px <= 2) && kept.holes === 0, kept);

  const selected = await page.evaluate(async () => {
    posted.length = 0;
    scroller().scrollTop = 0; await work(false);
    const [a, b] = [document.querySelector('[data-turn="p0"] .md p'), document.querySelector('[data-turn="s0"] .md p')];
    a.dispatchEvent(new PointerEvent("pointerdown", { bubbles: true, button: 0, buttons: 1 }));
    getSelection().setBaseAndExtent(a.firstChild, 0, b.firstChild, 4);
    b.dispatchEvent(new PointerEvent("pointerup", { bubbles: true, button: 0 }));
    for (let i = 0; i < 8; i++) await frame();
    const text = posted.findLast((m) => m.type === "copy")?.text;
    // Hidden again with the ends of the selection on what goes.
    await work(true);
    const [c, d] = [document.querySelector('[data-turn="h0"] .work .fold > span:last-child'), document.querySelector('[data-turn="j0"] .work .fold > span:last-child')];
    getSelection().setBaseAndExtent(c.firstChild, 0, d.firstChild, 3);
    for (let i = 0; i < 4; i++) await frame();
    await work(false); await work(true);
    getSelection().removeAllRanges();
    return { text: text && [text.startsWith("w0x0"), text.endsWith("Said"), /Worked|Background/.test(text)], alive: document.querySelectorAll(".turn").length > 0 };
  });
  check("a selection across hidden turns is copied without them", JSON.stringify(selected.text) === "[true,true,false]" && selected.alive, selected);

  const live = await page.evaluate(async () => {
    await work(false);
    const now = new Date().toISOString(), before = scroller().scrollHeight;
    scroller().scrollTop = scroller().scrollHeight; await frame();
    const running = (state) => ({ id: "live", prompt: null, state, started: now, ended: state === "done" ? now : null, items: [{ kind: "tool", id: "l", name: "Bash", summary: "secret.sh", state: state === "done" ? "done" : "running", input: {}, result: null, truncated: false, patch: null, images: [] }] });
    send({ type: "turn", turn: running("working") }); await frame(); await frame();
    const said = document.querySelector(".now").textContent;
    send({ type: "turn", turn: running("done") }); await frame(); await frame();
    return { said, gone: !document.querySelector('[data-turn="live"]'), same: Math.abs(scroller().scrollHeight - before) <= 1, end: left() };
  });
  check("a turn at work says so without its command, and leaves nothing when that was all", /^Working for \d+ s · Running a command$/.test(live.said) && live.gone && live.same && live.end <= 2, live);
  for (const dark of [false, true]) for (const showWork of [true, false]) {
    await page.evaluate(async ([dark, showWork]) => { scroller().scrollTop = 0; send({ type: "theme", dark, look: look({ showWork }) }); await frame(); await frame(); }, [dark, showWork]);
    await shot(page, `work-${showWork ? "shown" : "hidden"}-${dark ? "dark" : "light"}`);
  }
  check("hiding: no errors", errors.length === 0, errors);
  await close();
}

/** The time of an answer: on its last line where there is room, never over anything, and never higher for it. */
async function times() {
  const { page, errors, close } = await open("t=light&stream=0", { width: 1000, height: 1100 });
  await page.evaluate(() => {
    const time = new Date().toISOString(), before = "2026-11-03T08:05:09.000Z";
    const tool = { kind: "tool", id: "t", name: "Edit", summary: "a.kt", state: "done", input: {}, result: "x", truncated: false, patch: { file: "a.kt", hunks: [{ oldStart: 1, newStart: 1, lines: ["-a", "+b"] }] }, images: [] };
    const words = (n) => "word ".repeat(n).trim();
    window.answers = [];
    // Last lines of every length, so that some are just short enough for the time and some just not.
    for (let n = 1; n < 60; n++) answers.push(["p", [words(n)]]);
    for (const end of ["- a\n- b", `- a\n- ${words(23)}`, `1. ${words(40)}\n\n2. last`, "- [ ] a task", `- a\n  - ${words(21)}`, "```\ncode\n```", "| a | b |\n|---|---|\n| 1 | 2 |", "# Heading", "> a quote", "`code` at the [end](https://example.com)", '```chart\n{"type": "stat", "data": [["a", 1]]}\n```']) answers.push(["other", [`Words.\n\n${end}`]]);
    answers.push(["edit", ["Done.", tool]], ["work", [{ ...tool, patch: null, images: [] }]], ["failed", ["Half"], "failed"]);
    window.turns_ = (ended) => answers.map(([, items, state = "done"], i) => ({
      id: `g${i}`, prompt: i % 3 ? null : { text: "And?", images: [], time, pastes: [] }, state: ended ? state : "working", started: ended === "other day" ? before : time, ended: ended ? ended === "other day" ? before : time : null,
      items: items.map((item, j) => typeof item === "string" ? { kind: "text", id: `a${j}`, markdown: item, streaming: false } : item),
    }));
    window.letters = (root) => {
      const found = [], walk = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
      for (let node; (node = walk.nextNode());) {
        if (node.parentElement.closest(".given, .sr-only")) continue;
        const range = document.createRange(); range.selectNodeContents(node);
        found.push(...range.getClientRects());
      }
      return found;
    };
  });
  for (const [name, change] of [["14px", {}], ["Google Sans 19px", { fontFamily: "Google Sans", fontSize: 19, width: 900 }]]) for (const width of [1000, 420]) for (const day of ["today", "other day"]) {
    await page.setViewportSize({ width, height: 1100 });
    const seen = await page.evaluate(async ([change, day]) => {
      const turns = turns_(day), wrong = [], heights = new Map();
      let onLine = 0, hanging = 0, higher = 0;
      const rem = () => parseFloat(getComputedStyle(document.documentElement).fontSize);
      const all = () => [...document.querySelectorAll(".turn")];
      for (let at = 0; at < turns.length; at += 6) {
        send({ type: "reset", dark: false, look: look(change), turns: turns.slice(at, at + 6) });
        await frame(); await frame();
        for (const [i, turn] of all().entries()) {
          const given = turn.querySelector(".given"), box = given.getBoundingClientRect(), id = turn.dataset.turn;
          const text = document.createRange(); text.selectNodeContents(given.lastChild);
          const ink = text.getBoundingClientRect(), mid = (ink.top + ink.bottom) / 2, half = 0.4 * rem();
          const page = document.querySelector(".thread");
          // The boxes of lines are higher than their letters: a time that hangs below one is apart from it by its middle.
          const over = letters(page).some((r) => r.right > ink.left && r.left < ink.right && r.top + r.height * 0.2 < mid + half && r.bottom - r.height * 0.2 > mid - half);
          const last = letters(turn).reduce((a, r) => (r.bottom > a.bottom ? r : a)), beside = mid > last.top && mid < last.bottom;
          beside ? onLine++ : hanging++;
          const right = Math.abs(ink.right - turn.getBoundingClientRect().right) < 1;
          const inside = box.bottom <= turn.getBoundingClientRect().bottom + 0.1 * rem();
          if (over || !right || !inside) wrong.push({ id, over, right, inside, i });
          const height = turn.getBoundingClientRect().height;
          given.remove();
          if (Math.abs(turn.getBoundingClientRect().height - height) > 0.5) higher++, heights.set(id, height - turn.getBoundingClientRect().height);
        }
      }
      return { turns: turns.length, wrong, onLine, hanging, higher: [...heights] };
    }, [change, day]);
    check(`${name}, ${width} wide, ${day}: the time stands on the last line or hangs below it, covers nothing and makes no turn higher`,
      seen.wrong.length === 0 && seen.onLine > 20 && seen.hanging > 5 && seen.higher.length === 0, seen);
  }

  await page.setViewportSize({ width: 1000, height: 900 });
  const said = await page.evaluate(async () => {
    send({ type: "reset", dark: false, look: look(), turns: [live("Some words")] });
    await frame(); await frame();
    const working = document.querySelectorAll(".given").length, before = document.querySelector(".md p").getBoundingClientRect().top;
    send({ type: "turn", turn: live("Some words", false) });
    await frame(); await frame();
    const range = document.createRange(); range.selectNodeContents(document.querySelector(".md"));
    getSelection().removeAllRanges(); getSelection().addRange(range);
    const given = document.querySelector(".given");
    return { working, after: document.querySelectorAll(".given").length, moved: document.querySelector(".md p").getBoundingClientRect().top - before, selected: getSelection().toString().trim(), text: given.textContent, title: given.title };
  });
  check("the time comes when the turn ends, moves nothing, is not selected and says what it is",
    said.working === 0 && said.after === 1 && said.moved === 0 && said.selected === "Some words" && /^Answered \d\d:\d\d$/.test(said.text) && /^Answered \d+ \w+ \d{4}, \d\d:\d\d:\d\d, after 0 s$/.test(said.title), said);
  for (const [theme, dark] of [["light", false], ["dark", true]]) {
    await page.evaluate(async (dark) => {
      const turns = turns_("today"), pick = [2, 20, 24, 23, 61, 64, 65, 70, 71, 72];
      send({ type: "reset", dark, look: look({ fontFamily: "Google Sans", fontSize: 19, width: 900 }), turns: pick.map((i) => turns[i]) });
      await frame(); await frame(); scroller().scrollTop = 0; await frame();
    }, dark);
    await shot(page, `times-${theme}`);
  }
  check("times: no errors", errors.length === 0, errors);
  await close();
}

/** Images of prompts: their marks and count open them, and neither changes the thread's height or what is copied. */
async function images() {
  const { page, errors, close } = await open("t=light&stream=0", { width: 1000, height: 900 });
  await page.evaluate(() => {
    window.asked = []; const post = window.mySessionPost;
    window.mySessionPost = (json) => { const message = JSON.parse(json); if (message.type === "openImage") asked.push(`${message.turn} ${message.index}`); post?.(json); };
    const time = new Date().toISOString();
    const turn = (id, text, images, pastes = []) => ({ id, prompt: { text, images, time, pastes }, state: "done", started: time, ended: time, items: [{ kind: "text", id: "a", markdown: "Answer.", streaming: false }] });
    window.show = async (known, more, dark = false) => {
      const n = (...numbers) => numbers.map((number) => (known ? number : null));
      send({ type: "reset", dark, look: look(more), turns: [turn("a", "Before.", []), turn("one", "What is on [Image #3] here?", n(3)), turn("two", "Compare [Image #5]\nwith [Image #4], not [Image #9]", n(4, 5)), turn("paste", "Look\nlog [Image #6]", n(6), [{ from: 5, to: 19 }]), turn("many", "All of them", Array(40).fill(null))] });
      await frame(); await frame(); scroller().scrollTop = 0; await frame();
    };
    window.heights = () => [...document.querySelectorAll(".turn")].map((e) => e.getBoundingClientRect().height);
  });
  for (const promptStyle of ["block", "bubble", "plain"]) for (const promptMarkdown of [false, true]) {
    const name = `${promptStyle}${promptMarkdown ? ", Markdown" : ""}`;
    const seen = await page.evaluate(async (change) => {
      await show(false, change); const plain = heights();
      await show(true, change); const linked = heights();
      document.querySelectorAll(".images[aria-expanded]").forEach((e) => e.click()); await frame(); await frame();
      const opened = heights(), left = Math.min(...[...document.querySelectorAll(".prompt-meta")].map((e) => e.getBoundingClientRect().left));
      const range = document.createRange(); range.selectNodeContents(document.querySelector('[data-turn="two"] .prompt'));
      getSelection().removeAllRanges(); getSelection().addRange(range); const copied = getSelection().toString().trim(); getSelection().removeAllRanges();
      return { plain, linked, opened, left, copied, marks: [...document.querySelectorAll(".image-mark")].map((e) => e.textContent) };
    }, { promptStyle, promptMarkdown });
    check(`images, ${name}: marks and an open count take no room, stay in the page and copy as text`,
      String(seen.plain) === String(seen.linked) && String(seen.plain) === String(seen.opened) && seen.left >= 0 && String(seen.marks) === "[Image #3],[Image #5],[Image #4]" && seen.copied === "Compare [Image #5]\nwith [Image #4], not [Image #9]", seen);
  }
  await page.evaluate(() => show(true));
  await page.locator('[data-turn="two"] .image-mark').first().click();
  await page.locator('[data-turn="one"] .images').click();
  await page.locator('[data-turn="two"] .images').focus();
  await page.keyboard.press("Enter");
  await page.keyboard.press("Shift+Tab");
  await page.keyboard.press("Enter");
  await page.locator('[data-turn="one"] .image-mark').focus();
  await page.keyboard.press("Enter");
  const asked = await page.evaluate(() => asked);
  check("images: the mark, the count and the choice ask for the right image, by mouse and keyboard", String(asked) === "two 1,one 0,two 1,one 0", asked);
  const names = await page.getByRole("link", { name: "Open Image #5" }).count() + await page.getByRole("button", { name: "Open image #4", exact: true }).count();
  const drawn = await page.evaluate(() => { const mark = document.querySelector(".image-mark"); return getComputedStyle(mark).color !== getComputedStyle(mark.parentElement).color && getComputedStyle(mark).textDecorationLine === "underline"; });
  check("images: a mark that opens one looks like a link", drawn, drawn);
  check("images: each has a name a screen reader can say", names === 2, names);
  for (const [theme, dark] of [["light", false], ["dark", true]]) {
    await page.evaluate(async (dark) => { await show(true, { fontFamily: "Google Sans", fontSize: 19, width: 900 }, dark); document.querySelector('[data-turn="two"] .images').click(); await frame(); }, dark);
    await shot(page, `images-${theme}`);
  }
  check("images: no errors", errors.length === 0, errors);
  await close();
}

/** Images of tool results: their count at the step and their places in the result open them; the page itself loads none. */
async function resultImages() {
  const { page, requests, errors, close } = await open("t=light&stream=0", { width: 1000, height: 900 });
  await page.evaluate(() => {
    const time = new Date().toISOString();
    const tool = (id, name, summary, result, images, rest) => ({ kind: "tool", id, name, summary, state: "done", input: { path: summary }, result, truncated: false, patch: null, images, ...rest });
    const long = "a-very-long-path-of-a-screenshot/".repeat(8);
    window.show = async (more, dark = false) => {
      send({ type: "reset", dark, look: look(more), turns: [{ id: "t", prompt: { text: "Look at the panel", images: [], time, pastes: [] }, state: "done", started: time, ended: time, items: [
        tool("none", "Read", long, "text", []), tool("one", "Read", long, "[image]", [0]),
        tool("two", "mcp__browser__take_screenshots", "", "Not [image]\n[image]\nand the panel alone:\n[image]", [12, 41]),
        tool("cut", "mcp__browser__batch", long, "log\n".repeat(100) + "[image]", [400, null, null], { truncated: true, state: "error" }), { kind: "text", id: "a", markdown: "Both look right.", streaming: false }] }] });
      await frame(); await frame();
    };
    window.asked = () => posted.filter((m) => m.type === "openImage").map((m) => `${m.item} ${m.index}`);
    window.steps = () => [...document.querySelectorAll(".step")];
  });
  await page.evaluate(() => show());
  await page.locator(".work .fold").first().click();
  const rows = () => page.evaluate(() => steps().map((step) => step.getBoundingClientRect().height));
  const folded = await rows();
  const counts = await page.evaluate(() => steps().map((step) => step.querySelector(".step-images")?.textContent ?? null));
  await page.locator(".step-images button", { hasText: "1 image" }).click();
  await page.locator(".step-images button", { hasText: "2 images" }).click();
  await page.getByRole("button", { name: "Open image 2 of 2" }).click();
  const chosen = await page.evaluate(() => ({ asked: asked(), bodies: document.querySelectorAll(".step-body").length, sideways: scroller().scrollWidth - scroller().clientWidth }));
  const after = await rows();
  check("result images: a folded step counts them on its one line and opens them without unfolding",
    String(counts) === ",1 image,2 images,3 images" && String(chosen.asked) === "one 0,two 1" && chosen.bodies === 0 && chosen.sideways === 0 && new Set(folded).size === 1 && String(folded) === String(after), { counts, chosen, folded, after });
  for (const step of [2, 3]) await page.evaluate(async (i) => { steps()[i].querySelector(".fold").click(); await frame(); }, step);
  const links = page.locator(".step-body .image-mark");
  await links.nth(1).click();
  await links.nth(0).focus();
  await page.keyboard.press("Enter");
  await links.nth(4).click();
  const opened = await page.evaluate(() => {
    const result = steps()[2].querySelector(".result"), range = document.createRange();
    range.selectNodeContents(result); getSelection().removeAllRanges(); getSelection().addRange(range);
    const copied = getSelection().toString(); getSelection().removeAllRanges();
    return { asked: asked().slice(2), copied, links: document.querySelectorAll(".step-body .image-mark").length };
  });
  check("result images: a link stands for each in its place, by mouse and keyboard, behind the cut too, and copies as text",
    String(opened.asked) === "two 1,two 0,cut 2" && opened.links === 5 && opened.copied === "Not [image]\n[image]\nand the panel alone:\n[image]", opened);
  for (const [theme, dark] of [["light", false], ["dark", true]]) for (const width of [1000, 420]) {
    await page.setViewportSize({ width, height: 900 });
    await page.evaluate(async (dark) => { send({ type: "theme", dark, look: look() }); await frame(); await frame(); }, dark);
    await shot(page, `result-images-${theme}-${width}`);
    const sideways = await page.evaluate(() => scroller().scrollWidth - scroller().clientWidth);
    check(`result images, ${theme}, ${width} wide: nothing runs out of the page`, sideways === 0, sideways);
    const name = await page.evaluate(() => { const b = steps()[2].querySelector("b"); return b.scrollWidth - b.clientWidth; });
    check(`result images, ${theme}, ${width} wide: a name without a summary is whole while the line has room`, name === 0, name);
  }
  check("result images: no errors, and nothing is loaded", errors.length === 0 && requests.length === 1, { errors, requests: requests.length });
  await close();
}

/** The scrollbars, seen as what is painted in their strip: the page cannot be asked how they look. */
async function scrollbars() {
  const lab = await browser.newPage();
  // What differs from the strip's own colour, as a box within the clip, and how far the farthest colour is from it.
  const ink = async (page, clip) => lab.evaluate(async (png) => {
    const image = await createImageBitmap(await (await fetch(`data:image/png;base64,${png}`)).blob());
    const canvas = new OffscreenCanvas(image.width, image.height).getContext("2d");
    canvas.drawImage(image, 0, 0);
    const { data } = canvas.getImageData(0, 0, image.width, image.height);
    let x0 = 1e9, x1 = -1, y0 = 1e9, y1 = -1, strong = 0;
    for (let i = 0; i < data.length; i += 4) {
      const off = Math.max(...[0, 1, 2].map((c) => Math.abs(data[i + c] - data[c])));
      if (off < 8) continue;
      const x = (i / 4) % image.width, y = Math.floor(i / 4 / image.width);
      x0 = Math.min(x0, x); x1 = Math.max(x1, x); y0 = Math.min(y0, y); y1 = Math.max(y1, y); strong = Math.max(strong, off);
    }
    return x1 < 0 ? null : { left: x0, top: y0, width: x1 - x0 + 1, height: y1 - y0 + 1, strong };
  }, (await page.screenshot({ clip })).toString("base64"));

  for (const theme of ["light", "dark"]) {
    const { page, errors, close } = await open(`t=${theme}&stream=0&turns=40`, { width: 1000, height: 700 });
    const bar = () => ink(page, { x: 988, y: 0, width: 12, height: 700 });
    const column = () => page.evaluate(() => { const b = document.querySelector(".turn:last-child").getBoundingClientRect(); return [b.left, innerWidth - b.right]; });
    const wait = (ms) => page.waitForTimeout(ms);
    await page.mouse.move(400, 300);
    await wait(1600);
    const rest = await bar(), restColumn = await column();
    check(`${theme}: the scrollbar is not seen at rest`, rest === null, rest);

    await page.mouse.wheel(0, -900);
    await wait(250);
    const wheel = await bar(), wheelColumn = await column();
    await shot(page, `scrollbar-${theme}-scrolling`);
    await wait(1900);
    const after = await bar();
    // The ring around a thread in use by keyboard would lie in the strip.
    await page.evaluate(() => { scroller().style.outline = "none"; });
    await page.mouse.click(40, 300);
    await page.keyboard.press("PageUp");
    await wait(300);
    const key = await bar();
    await wait(1900);
    check(`${theme}: it shows for the wheel and for a key and goes again`, wheel !== null && wheel.width <= 6 && after === null && key !== null && (await bar()) === null, { wheel, after, key });

    await page.mouse.move(994, 690);
    await wait(1700);
    const edge = await bar(), edgeColumn = await column();
    const x = 994, y = edge ? edge.top + edge.height / 2 : 350;
    await page.mouse.move(x, y);
    await wait(250);
    const over = await bar();
    await shot(page, `scrollbar-${theme}-pointer`);
    check(`${theme}: it shows as long as the pointer is at the edge, wider and stronger under it`, edge !== null && over !== null && over.width > edge.width && over.strong > edge.strong && over.width <= 8, { edge, over });

    const from = await page.evaluate(() => scroller().scrollTop);
    // The outermost pixel of the strip takes hold of it too.
    await page.mouse.move(989, y);
    await page.mouse.down();
    await page.mouse.move(989, y - 200, { steps: 5 });
    const to = await page.evaluate(() => scroller().scrollTop);
    await page.mouse.move(900, y - 200);
    await wait(1700);
    const dragged = await bar();
    await page.mouse.up();
    await page.mouse.move(500, 300);
    await wait(1900);
    const free = await bar();
    check(`${theme}: it can be dragged, stays meanwhile and goes after`, to < from - 1000 && dragged !== null && free === null, { from, to, dragged, free });
    check(`${theme}: the column does not move for it and is centred`, [wheelColumn, edgeColumn, await column()].every((c) => JSON.stringify(c) === JSON.stringify(restColumn)) && Math.abs(restColumn[0] - restColumn[1]) < 0.1, { restColumn, wheelColumn, edgeColumn });

    await page.evaluate(async () => {
      const time = new Date().toISOString();
      send({ type: "reset", dark: document.documentElement.dataset.theme === "dark", look: look({ width: null }), turns: [{ id: "b", prompt: { text: "Go", images: [], time, pastes: [] }, state: "done", started: time, ended: time, items: [{ kind: "text", id: "a", streaming: false, markdown: `\`\`\`text\n${"a long line ".repeat(40)}\n\`\`\`` }] }] });
      await frame(); await frame();
    });
    const box = await page.evaluate(() => { const b = document.querySelector(".code").getBoundingClientRect(); return { x: b.left, y: b.bottom - 12, width: b.width, height: 12, top: b.top, across: innerWidth - document.querySelector(".turn").getBoundingClientRect().right }; });
    const clip = { x: box.x + 8, y: box.y, width: box.width - 16, height: 11 };
    await page.mouse.move(500, 650);
    await wait(900);
    const still = await ink(page, clip);
    await page.mouse.move(500, box.top + 10);
    await wait(300);
    const pointed = await ink(page, clip);
    await shot(page, `scrollbar-${theme}-box`);
    await page.mouse.move(500, 650);
    await wait(900);
    const left = await ink(page, clip);
    await page.evaluate(() => { document.querySelector(".code").scrollLeft = 200; });
    await wait(300);
    const moved = await ink(page, clip);
    await wait(1700);
    await page.locator(".code").evaluate((e) => { e.tabIndex = 0; e.focus({ preventScroll: true }); });
    await wait(300);
    const focused = await ink(page, clip);
    check(`${theme}: a box inside shows its scrollbar under the pointer, with the focus and while it scrolls`, still === null && pointed !== null && left === null && moved !== null && focused !== null, { still, pointed, left, moved, focused });

    // From a thread that fits to one that scrolls.
    const fits = await page.evaluate(async () => {
      const place = () => { const b = document.querySelector(".turn").getBoundingClientRect(); return [b.left, innerWidth - b.right]; };
      const before = [place(), left() + scroller().scrollTop];
      send({ type: "turn", turn: live("word\n\n".repeat(80), false) });
      await frame(); await frame();
      return { before, after: [place(), left() + scroller().scrollTop] };
    });
    check(`${theme}: nor does it when the thread grows past the page`, fits.before[1] === 0 && fits.after[1] > 0 && JSON.stringify(fits.before[0]) === JSON.stringify(fits.after[0]) && fits.after[0][0] === fits.after[0][1], fits);
    check(`${theme}: scrollbars, no errors`, errors.length === 0, errors);
    await close();
  }

  const { page, close } = await open("t=light&stream=0&turns=10", { width: 1000, height: 700 });
  await page.mouse.move(400, 300);
  await page.waitForTimeout(1600);
  const start = await page.evaluate(() => {
    window.grow = 0;
    window.growing = setInterval(() => send({ type: "turn", turn: live("line\n\n".repeat(++grow)) }), 30);
    return scroller().scrollTop;
  });
  const seen = [];
  for (let i = 0; i < 12; i++) { await page.waitForTimeout(120); seen.push(await ink(page, { x: 988, y: 0, width: 12, height: 700 })); }
  const followed = await page.evaluate(() => { clearInterval(growing); return [scroller().scrollTop, left()]; });
  check("it does not show while the page follows an answer", seen.every((s) => s === null) && followed[0] > start + 300 && followed[1] <= 2, { start, followed, seen: seen.filter(Boolean) });

  await page.emulateMedia({ reducedMotion: "reduce" });
  const still = await page.evaluate(() => getComputedStyle(scroller()).transitionProperty);
  await page.emulateMedia({ forcedColors: "active" });
  await page.waitForTimeout(300);
  const forced = await ink(page, { x: 988, y: 0, width: 12, height: 700 });
  check("no fading with reduced motion, and the browser's own bar with forced colours", still === "none" && forced !== null, { still, forced });
  await close();
  await lab.close();
}

const longThread = () => long("500 turns", false);
const longThreadWithFigures = () => long("500 turns with figures", true);

async function long(name, figures) {
  const { page, errors, close } = await open("t=light&stream=0&turns=500", { width: 1200, height: 900 });
  await page.waitForTimeout(300);
  const opened = await page.evaluate(async (figures) => {
    // Every other turn has a figure, and each diagram is one the page has not drawn before.
    const figure = (i) => !figures || i % 2 ? "" : i % 4
      ? `\`\`\`chart\n${JSON.stringify({ type: i % 3 ? "line" : "bar", series: ["Before", "After"], data: Array.from({ length: 12 }, (_, r) => [`Row ${r}`, i + r, i * 2 - r]) })}\n\`\`\`\n\n`
      : `\`\`\`mermaid\nflowchart ${i % 8 ? "LR" : "TD"}\n  A[Step ${i}] --> B{Is it ${i}?}\n  B -->|yes| C[Write ${i}]\n  B -->|no| D[(Store)]\n  C --> D\n  D --> E[Done]\n\`\`\`\n\n`;
    const text = "word ".repeat(120);
    const time = new Date().toISOString();
    const thread = Array.from({ length: 500 }, (_, i) => ({ id: `m${i}`, prompt: { text: `Prompt ${i + 1}`, images: [], time, pastes: [] }, state: "done", started: time, ended: time, changes: null,
      items: [{ kind: "text", id: "a", streaming: false, markdown: `${text}\n\n${figure(i)}${"- item\n".repeat(i % 30)}\n\`\`\`kotlin\n${"val a = 1\n".repeat((i * 7) % 40)}\`\`\`\n\n${text}` }] }));
    const json = JSON.stringify({ type: "reset", turns: thread, dark: false, look: look() });
    const from = performance.now();
    mySession.apply(json);
    await frame(); await frame();
    return { ms: Math.round(performance.now() - from), kB: Math.round(json.length / 1024), left: left(), turnsInPage: document.querySelectorAll(".turn").length, elements: document.querySelectorAll("#root *").length };
  }, figures);
  check(name + " open at the end", opened.left <= 2 && opened.turnsInPage < 20 && opened.ms < 500, opened);

  // Up through the whole thread, every turn drawn for the first time; what is on screen must move by the scroll alone.
  const run = (step, count) => page.evaluate(async ([step, count]) => {
    const el = scroller();
    // The first block that starts in sight: what stands above it, also in its own turn, may still change height.
    const visible = () => [...document.querySelectorAll(".turn .prompt, .turn p, .turn ul, .turn .fig")].find((e) => { const r = e.getBoundingClientRect(); return r.top > 0 && r.top < 900; }) ?? document.querySelector(".turn");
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
  check(name + ": scrolling up through turns never drawn before", smooth(up), up);
  const fast = await run(-600, 2000);
  check(name + ": on to the top, fast", fast.worstJumpPx <= 1.5 && fast.blankFrames === 0, fast);
  const down = await run(600, 3000);
  check(name + ": and down again", down.worstJumpPx <= 1.5 && down.blankFrames === 0, down);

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
  check(name + ": a jump of the scrollbar lands on drawn turns", far === 0, { blankFrames: far });
  await page.evaluate(async () => { scroller().scrollTop = scroller().scrollHeight * 0.5; await frame(); await frame(); });
  await shot(page, `500-turns-middle${figures ? "-figures" : ""}`);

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
  check(name + ": an answer of 400 deltas is written at the end", prose.atEnd === "400/400" && prose.frameMs.p95 < 34, prose);
  await shot(page, `500-turns-streaming${figures ? "-figures" : ""}`);
  const code = await write("code");
  check(name + ": a code block grows to 1600 lines", code.atEnd === "400/400" && code.frameMs.p95 < 100, code);
  check(name + ": no errors", errors.length === 0, errors);
  await close();
}

async function keyboard() {
  const { page, close } = await open("t=dark&stream=0", { width: 1000, height: 800 });
  await page.evaluate(async () => { scroller().scrollTo(0, 0); await frame(); });
  await page.keyboard.press("Tab");
  const first = await page.evaluate(() => document.activeElement.className);
  await page.keyboard.press("Tab");
  const actions = [];
  for (; await page.evaluate(() => document.activeElement.matches(".prompt-action")); await page.keyboard.press("Tab")) {
    await page.waitForTimeout(200);
    actions.push(await page.evaluate(() => `${document.activeElement.getAttribute("aria-label")} ${getComputedStyle(document.activeElement.parentElement).opacity}`));
  }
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
  check("Tab reaches the thread, then its folds and buttons, each on screen", first === "scroller" && actions.join() === "Rewind to here 1,New session from here 1" && opened === "true" && names.every((n) => n.seen && n.name),
    names.every((n) => n.seen && n.name) ? { stops: names.length, actions } : names);
  await page.evaluate(() => scroller().focus());
  await page.keyboard.press("End");
  await page.waitForTimeout(600);
  const end = await page.evaluate(() => left());
  check("End goes to the end", end <= 2, end);
  writeFileSync(resolve(out, "accessibility.txt"), await page.locator("#root").ariaSnapshot());
  await close();
}

/** The divider of a folder's tab dragged: the page gets other widths and heights, step by step. */
async function dragging() {
  const { page, errors, close } = await open("t=light&stream=0", { width: 900, height: 800 });
  await page.evaluate(async () => {
    const time = new Date().toISOString();
    const text = (i) => Array.from({ length: 160 }, (_, n) => `w${i}x${n}`).join(" ");
    send({ type: "reset", dark: false, look: look(), turns: Array.from({ length: 200 }, (_, i) => ({ id: `m${i}`, prompt: { text: `Prompt ${i}`, images: [], time, pastes: [] }, state: "done", started: time, ended: time, items: [{ kind: "text", id: "a", streaming: false, markdown: `${text(i)}\n\n${"- item\n".repeat(i % 20)}` }] })) });
    await frame(); await frame();
    scroller().scrollTop = scroller().scrollHeight * 0.5;
    for (let i = 0; i < 5; i++) await frame();
    const mid = [...document.querySelectorAll(".md p")].find((p) => p.getBoundingClientRect().top > 0);
    scroller().scrollTop += mid.getBoundingClientRect().top + 90;
    for (let i = 0; i < 5; i++) await frame();
    // The letter the page itself goes by: another one of the line may come to stand in the line before or after.
    const thread = document.querySelector(".thread").getBoundingClientRect();
    const caret = document.caretPositionFromPoint(thread.left + thread.width / 4, 12);
    window.lineTop = () => { const r = document.createRange(); r.setStart(caret.offsetNode, caret.offset); r.setEnd(caret.offsetNode, caret.offset + 1); return caret.offsetNode.isConnected ? r.getBoundingClientRect().top : 9999; };
    window.lineStart = lineTop();
  });
  const moved = {};
  const drag = async (name, sizes) => {
    let worst = 0;
    for (const [width, height] of sizes) {
      await page.setViewportSize({ width, height });
      worst = Math.max(worst, await page.evaluate(async () => { await frame(); await frame(); return Math.abs(lineTop() - lineStart); }));
    }
    moved[name] = Math.round(worst * 10) / 10;
  };
  await drag("narrower", Array.from({ length: 25 }, (_, i) => [900 - i * 23, 800]));
  await drag("lower", Array.from({ length: 12 }, (_, i) => [348, 800 - i * 60]));
  await drag("back", Array.from({ length: 25 }, (_, i) => [348 + i * 23, 140 + i * 27]));
  await drag("at once", [[360, 800], [900, 300], [420, 800]]);
  check("the line being read stays while the divider beside or above the page is dragged", Object.values(moved).every((px) => px <= 2), moved);

  const end = [];
  await page.evaluate(async () => { scroller().scrollTop = scroller().scrollHeight; await frame(); await frame(); });
  for (const [width, height] of [[380, 800], [380, 120], [900, 700]]) {
    await page.setViewportSize({ width, height });
    end.push(await page.evaluate(async () => { for (let i = 0; i < 4; i++) await frame(); return left(); }));
  }
  // As when a font has just loaded: the text above got lower and the text in sight higher, before the page settled.
  end.push(await page.evaluate(async () => {
    const [above, last] = [...document.querySelectorAll(".turn")].slice(-2);
    above.style.marginTop = "-4px";
    last.style.paddingBottom = "24px";
    scroller().scrollTop -= 2;
    for (let i = 0; i < 6; i++) await frame();
    return left();
  }));
  check("a reader at the end stays there while the divider is dragged or a font loads", end.every((px) => px <= 2) && errors.length === 0, { end, errors });
  await close();
}

/** Threads whose drawn turns are near the edge of what is drawn, at many heights of the page. */
async function measuring() {
  const { page, errors, close } = await open("t=dark&stream=0", { width: 900, height: 700 });
  await page.evaluate(() => {
    const time = new Date().toISOString();
    // Turns that begin with something that has a margin of its own: a text, a notice, a list, a heading, a diff, tool work.
    const starts = ["An answer that begins the turn.", "- a list\n- of points", "# A heading", "> a quote", "```kt\nval a = 1\n```", "| a | b |\n|---|---|\n| 1 | 2 |"];
    const tool = { kind: "tool", id: "t", name: "Edit", summary: "a.kt", state: "done", input: {}, result: "ok", truncated: false, patch: { file: "a.kt", hunks: [{ oldStart: 1, newStart: 1, lines: ["-a", "+b"] }] }, images: [] };
    const items = (i) => i % 8 === 6 ? [tool] : i % 8 === 7 ? [{ kind: "notice", id: "n", level: "info", text: "A notice", short: null }] : [{ kind: "text", id: "a", streaming: false, markdown: `${starts[i % 8]}\n\n${"Words of an answer. ".repeat(i * 7 % 90)}` }];
    window.unprompted = (count) => Array.from({ length: count }, (_, i) => ({ id: `u${i}`, prompt: i % 5 ? null : { text: `Prompt ${i}`, images: [], time, pastes: [] }, state: "done", started: time, ended: time, items: items(i) }));
    send({ type: "reset", dark: true, look: look(), turns: unprompted(8) });
  });
  const room = await page.evaluate(async () => {
    await frame(); await frame();
    const turns = [...document.querySelectorAll(".turn")];
    const { top } = turns[0].getBoundingClientRect();
    return { turns: turns.length, sum: turns.reduce((sum, t) => sum + t.getBoundingClientRect().height, 0), taken: turns.at(-1).getBoundingClientRect().bottom - top };
  });
  check("the turns take as much room together as each measured alone", room.turns === 8 && Math.abs(room.sum - room.taken) < 0.5, room);

  let opened = 0;
  for (let height = 600; height < 1000; height += 9) {
    await page.setViewportSize({ width: 900, height });
    const alive = await page.evaluate(async () => {
      send({ type: "reset", dark: true, look: look({ fontSize: 18 }), turns: unprompted(60) });
      await frame(); await frame();
      for (let y = 0; y < 8 && document.querySelector(".turn"); y++) { scroller().scrollTop -= 1100; await frame(); }
      for (let y = 0; y < 8 && document.querySelector(".turn"); y++) { scroller().scrollTop += 1100; await frame(); }
      return !!document.querySelector(".turn") && left() <= 2;
    });
    if (!alive) break;
    opened++;
  }
  check("a thread with turns without a prompt opens and scrolls at any height of the page", opened === 45 && errors.length === 0, { opened, errors, posted: await page.evaluate(() => posted.filter((m) => m.type === "ended").length) });
  if (opened === 45) {
    // An error no part of the thread catches.
    await page.evaluate(async () => {
      Element.prototype.getBoundingClientRect = () => { throw new Error("made up"); };
      send({ type: "turn", turn: live("More") });
      await frame(); await frame();
    });
    const said = await page.evaluate(() => posted.filter((m) => m.type === "ended").map((m) => m.message.split("\n")[0]));
    check("a page that lost its thread says so once", said.length === 1 && said[0] === "Error: made up", said);
  }
  await close();
}

/** The actions beside the time of a message. */
async function pointing() {
  for (const theme of ["light", "dark"]) for (const promptStyle of ["block", "bubble", "plain"]) {
    const { page, errors, close } = await open(`t=${theme}&stream=0`, { width: 700, height: 600 });
    await page.evaluate(async ([dark, promptStyle]) => {
      const time = new Date().toISOString();
      const turn = (id, text) => ({ id, prompt: { text, images: [null, null], time, pastes: [] }, state: "done", started: time, ended: time, items: [{ kind: "text", id: "a", markdown: "Done.", streaming: false }] });
      send({ type: "reset", dark, look: look({ promptStyle }), turns: [turn("one", "Go"), turn("two", "A message of the user's"), turn("three", "And another")] });
      send({ type: "points", rewind: null, newSession: null, compacted: "one" });
      await frame(); await frame();
    }, [theme === "dark", promptStyle]);
    const state = () => page.evaluate(() => {
      const prompt = document.querySelectorAll(".prompt")[1];
      const actions = prompt.querySelector(".prompt-actions");
      const box = (e) => { const { left, right, top, bottom } = e.getBoundingClientRect(); return { left, right, top, bottom }; };
      return {
        shown: Number(getComputedStyle(actions).opacity), height: document.querySelector(".thread").scrollHeight, actions: box(actions), time: box(prompt.querySelector("time")), block: box(prompt),
        above: Math.max(...[...document.querySelectorAll(".turn")[0].querySelectorAll("*")].filter((e) => !e.closest(".sr-only")).map((e) => e.getBoundingClientRect().bottom)),
      };
    });
    const rest = await state();
    // From the message to the button, over the gap between them.
    await page.mouse.move((rest.block.left + rest.block.right) / 2, (rest.block.top + rest.block.bottom) / 2);
    await page.waitForTimeout(200);
    const over = await state();
    const buttons = page.locator(".prompt").nth(1).locator(".prompt-action");
    await buttons.first().hover();
    await page.waitForTimeout(200);
    const tip = await buttons.first().evaluate((b) => getComputedStyle(b, "::after").content);
    await shot(page, `${theme}-${promptStyle}-actions`);
    await buttons.first().click();
    await page.mouse.click((rest.block.left + rest.block.right) / 2, (rest.block.top + rest.block.bottom) / 2, { button: "right" });
    const asked = await page.evaluate(() => posted.filter((m) => m.type !== "ready").map((m) => `${m.type} ${m.turn}`));
    await page.mouse.move(1, 1);
    await page.evaluate(() => document.activeElement.blur());
    await page.waitForTimeout(200);
    const gone = await state();
    await buttons.nth(1).focus();
    await page.waitForTimeout(200);
    const focused = await state();
    check(`${theme} ${promptStyle}: the actions show under the pointer and with the focus, beside the time, and move and cover nothing`,
      rest.shown === 0 && over.shown === 1 && gone.shown === 0 && focused.shown === 1 && [over, focused].every((s) => s.height === rest.height) && over.actions.right <= over.time.left && over.actions.bottom <= over.block.top && over.actions.top >= over.above,
      { rest, over: over.shown, gone: gone.shown, focused: focused.shown });
    check(`${theme} ${promptStyle}: they name themselves and ask for their message, as the right button does`, tip === '"Rewind to here"' && asked.join() === "rewind two,promptMenu two", { tip, asked });
    const covered = page.locator(".prompt").first().locator(".prompt-action").first();
    await covered.hover();
    await page.waitForTimeout(200);
    const inside = await covered.evaluate((b) => { const box = b.getBoundingClientRect(); return { reason: b.dataset.tip, sideways: document.querySelector(".scroller").scrollWidth - document.querySelector(".scroller").clientWidth, top: box.top }; });
    await shot(page, `${theme}-${promptStyle}-actions-off`);
    check(`${theme} ${promptStyle}: one that is off says why, within the page; no errors`, /compacted/.test(inside.reason) && inside.sideways === 0 && inside.top >= 0 && errors.length === 0, { ...inside, errors });
    await close();
  }
}

/** The match gone to: its text, how far it is from the top, and whether the bar or anything else covers it. */
const matchNow = (page) => page.evaluate(() => {
  const [range] = CSS.highlights.get("find-current") ?? [];
  if (!range) return null;
  const box = range.getBoundingClientRect();
  const on = document.elementFromPoint(box.left + 2, box.top + box.height / 2);
  return { text: range.toString().toLowerCase(), top: Math.round(box.top), turn: range.startContainer.parentElement.closest("[data-turn]").dataset.turn, seen: !!on && (on.contains(range.startContainer) || range.startContainer.parentElement.contains(on)) };
});
const countNow = (page) => page.locator(".find-count").innerText();

async function finding() {
  for (const [theme, width] of [["light", 1200], ["dark", 1200], ["light", 420]]) {
    const { page, errors, close } = await open(`t=${theme}&stream=0`, { width, height: 800 });
    await page.evaluate(() => send({ type: "find", step: 0 }));
    await page.keyboard.type("scan");
    await page.waitForFunction(() => / of /.test(document.querySelector(".find-count").textContent));
    const first = await matchNow(page);
    await shot(page, `${theme}-${width}-find`);
    const fits = await page.evaluate(() => { const box = document.querySelector(".find").getBoundingClientRect(); return box.left >= 0 && box.right <= innerWidth && scroller().scrollWidth === scroller().clientWidth; });
    const total = Number((await countNow(page)).split(" of ")[1]);
    const seen = [];
    for (let i = 0; i < total; i++) {
      await page.keyboard.press("Enter");
      const match = await matchNow(page);
      seen.push(match?.text === "scan" && match.seen);
      if (i === 3) await shot(page, `${theme}-${width}-find-step`);
    }
    const again = await matchNow(page);
    check(`${theme} ${width}: every match gone to is in sight and under nothing, and after the last comes the first`, total > 20 && seen.every(Boolean) && again.turn === first.turn && fits && errors.length === 0, { total, missed: seen.flatMap((ok, i) => (ok ? [] : [i])), fits, errors });
    await close();
  }

  const { page, errors, close } = await open("t=light&turns=500&stream=0", { width: 1000, height: 800 });
  // One word only turn 40 has, in the output of a folded step.
  await page.evaluate(async () => {
    const time = new Date().toISOString();
    send({ type: "turn", turn: { id: "n40", prompt: { text: "Turn forty", images: [], time, pastes: [] }, state: "done", started: time, ended: time, items: [
      { kind: "tool", id: "s1", name: "Bash", summary: "ls", state: "done", input: { command: "ls" }, result: `${"line\n".repeat(200)}zanzibar\nend`, truncated: false, patch: null, images: [] },
      { kind: "text", id: "a", markdown: "Done here.", streaming: false }] } });
    await frame(); await frame();
  });
  const start = await page.evaluate(() => ({ drawn: !!document.querySelector('[data-turn="n40"]'), left: left() }));
  await page.evaluate(() => {
    window.worst = 0;
    window.long = new PerformanceObserver((list) => { for (const e of list.getEntries()) worst = Math.max(worst, e.duration); });
    long.observe({ type: "longtask" });
  });
  await page.keyboard.press("Control+f");
  await page.keyboard.type("zanzibar", { delay: 30 });
  await page.waitForFunction(() => / of /.test(document.querySelector(".find-count").textContent));
  const there = await matchNow(page);
  await shot(page, "find-unloaded-folded");
  check("a match in a folded step of a turn left out of the page is drawn, opened and shown", !start.drawn && there?.turn === "n40" && there.seen && (await countNow(page)) === "1 of 1", { start, there });
  const typing = await page.evaluate(() => worst);
  check("typing does not hold the page up in a thread of 500 turns", typing < 200, { worstTaskMs: typing });

  const steady = await page.evaluate(async () => {
    const [range] = CSS.highlights.get("find-current");
    const top = () => range.getBoundingClientRect().top;
    const before = top();
    send({ type: "turn", turn: live("A zanzibar") });
    for (let i = 0; i < 40; i++) { send({ type: "delta", turn: "x", item: "a", text: i % 4 ? " more" : "\n\nzanzibar" }); await frame(); }
    await new Promise((done) => setTimeout(done, 400));
    return { moved: Math.abs(top() - before), count: document.querySelector(".find-count").textContent };
  });
  check("an answer being written counts on and moves neither the page nor the match", steady.moved < 1 && steady.count === "1 of 12", steady);

  const line = () => page.evaluate(() => { const box = document.querySelector('[data-turn="n40"] .md p')?.getBoundingClientRect(); return box && { top: Math.round(box.top), folds: document.querySelectorAll('[data-turn="n40"] [aria-expanded="true"]').length }; });
  await page.keyboard.press("Escape");
  await page.waitForTimeout(150);
  const closed = await line();
  check("closing puts the folds back and stays at the place", closed?.folds === 0 && closed.top > 0 && closed.top < 800 && (await page.evaluate(() => !document.querySelector(".find") && CSS.highlights.size === 0 && document.activeElement.className === "scroller")), closed);

  await page.evaluate(async () => { scroller().scrollTo(0, 1e9); await frame(); await frame(); });
  await page.keyboard.press("Control+f");
  await page.keyboard.press("Control+a");
  await page.locator(".find input").fill("no such words");
  await page.evaluate(async () => { for (let i = 0; i < 20; i++) { send({ type: "delta", turn: "x", item: "a", text: "\n\nmore" }); await frame(); } });
  const waiting = await page.evaluate(() => left());
  await page.keyboard.press("Escape");
  await page.waitForTimeout(100);
  check("the end is not followed while the search is open, and is again when it moved nowhere", waiting > 300 && (await page.evaluate(() => left())) <= 2, { waiting });

  await page.evaluate(async () => { scroller().scrollTo(0, 0); await frame(); await frame(); worst = 0; });
  await page.keyboard.press("Control+f");
  await page.keyboard.press("Control+a");
  await page.keyboard.type("e");
  await page.waitForFunction(() => / of /.test(document.querySelector(".find-count").textContent));
  const many = await countNow(page);
  for (let i = 0; i < 30; i++) await page.keyboard.press("F3");
  for (let i = 0; i < 3; i++) await page.keyboard.press("Shift+F3");
  await page.waitForTimeout(100);
  const letters = await page.evaluate(() => ({ worstTaskMs: worst, marked: CSS.highlights.get("find").size, posted: posted.filter((m) => m.type === "copy" || m.type === "scriptError").length }));
  check("one letter with matches everywhere stays fast, and nothing is copied", letters.worstTaskMs < 250 && letters.posted === 0 && (await countNow(page)).startsWith("28 of "), { many, after: await countNow(page), ...letters });
  check("finding: no errors", errors.length === 0, errors);
  await close();

  const hidden = await open("t=dark&stream=0", { width: 1000, height: 800 });
  await hidden.page.evaluate(async () => { send({ type: "theme", dark: true, look: look({ showWork: false }) }); await frame(); });
  await hidden.page.evaluate(() => send({ type: "find", step: 0 }));
  await hidden.page.keyboard.type("up-to-date");
  await hidden.page.waitForFunction(() => / of /.test(document.querySelector(".find-count").textContent));
  await shot(hidden.page, "find-hidden-work");
  const revealed = await hidden.page.evaluate(() => [document.querySelectorAll(".revealed .step").length, document.querySelectorAll(".work").length]);
  const match = await matchNow(hidden.page);
  await hidden.page.keyboard.press("Escape");
  const gone = await hidden.page.evaluate(() => document.querySelectorAll(".revealed").length);
  check("of hidden work only the step with the match shows, and goes with the search", revealed.join() === "1,0" && match.seen && gone === 0 && hidden.errors.length === 0, { revealed, match, gone });
  await hidden.close();
}

/** The message gone to: whose it is, how far below the top it stands and how far it could still go up, whether anything covers it and whether it is marked. */
const messageNow = (page, turn) => page.evaluate((turn) => {
  const prompt = document.querySelector(`[data-turn="${turn}"] .prompt`);
  if (!prompt) return null;
  const box = prompt.getBoundingClientRect();
  const time = prompt.querySelector("time").getBoundingClientRect();
  const on = document.elementFromPoint(box.left + 30, box.top + 8);
  return { top: Math.round(box.top), time: Math.round(time.top), left: Math.round(left()), seen: prompt.contains(on), marked: prompt.getAnimations().length === 1 };
}, turn);

async function outlining() {
  const day = 24 * 3600_000;
  for (const [theme, width, height] of [["light", 1200, 800], ["dark", 1200, 800], ["light", 360, 640], ["dark", 360, 640], ["dark", 700, 190]]) {
    const { page, errors, close } = await open(`t=${theme}&stream=0`, { width, height });
    await page.evaluate(async ([dark, day]) => {
      const at = (days, minutes) => new Date(Date.now() - days * day + minutes * 60_000).toISOString();
      const turn = (id, text, time, rest = {}, items = []) => ({ id, prompt: { text, images: [], time, pastes: [], ...rest }, state: "done", started: time, ended: time, items: [{ kind: "text", id: "a", markdown: "An answer of some lines.\n\n".repeat(6), streaming: false }, ...items] });
      const log = "2026-12-24 14:01:11 INFO scanned\n2026-12-24 14:01:12 INFO done";
      const turns = [
        turn("a", "Why does the session list take so long to load after the IDE starts? It was fast a week ago, and nothing in the project has changed since then.", at(2, 0)),
        turn("b", "Fix it: the cache first, then the scan in the background.", at(2, 14), { images: [null] }),
        turn("c", `${log}\n\nWhat does this log say?`, at(1, 0), { pastes: [{ from: 0, to: log.length }] }, [{ kind: "notice", id: "n", level: "compact", text: "Conversation compacted", short: null }]),
        { ...turn("w", "", at(1, 5)), prompt: null },
        turn("d", "", at(1, 9), { images: [null, null, null] }),
        turn("e", "Run the whole test suite.", at(0, 0)),
        ...Array.from({ length: 12 }, (_, i) => turn(`m${i}`, `Next step ${i + 1}`, at(0, i + 1))),
      ];
      send({ type: "reset", dark, look: look({}), turns });
      await frame(); await frame();
    }, [theme === "dark", day]);
    const name = `${theme}-${width}x${height}-outline`;
    const covered = await page.evaluate(async () => {
      // Through the whole thread the button stands over nothing but the page's ground.
      const button = document.querySelector(".outline-button").getBoundingClientRect();
      let over = 0;
      const box = document.querySelector(".thread").getBoundingClientRect();
      for (let top = 0; top < scroller().scrollHeight; top += 150) {
        scroller().scrollTop = top;
        await frame();
        over += [...document.querySelectorAll(".turn *")].filter((e) => !e.closest(".sr-only")).some((e) => { const r = e.getBoundingClientRect(); return r.width > 0 && r.left < button.right - 0.5 && r.right > button.left && r.top < button.bottom && r.bottom > button.top; }) ? 1 : 0;
      }
      return { over, inside: button.left >= 0, width: box.width };
    });
    await page.evaluate(async () => { scroller().scrollTop = 0; await frame(); });
    await shot(page, `${name}-closed`);
    await page.evaluate(async () => { const e = document.querySelector('[data-turn="c"]'); if (e) scroller().scrollTop += e.getBoundingClientRect().top; await frame(); });
    await page.evaluate(() => send({ type: "outline" }));
    const opened = await page.evaluate(() => {
      const [panel, list, reading] = [".outline", ".outline-list", ".outline-row[aria-current]"].map((s) => document.querySelector(s));
      const [p, r] = [panel, reading].map((e) => e.getBoundingClientRect());
      return { rows: document.querySelectorAll(".outline-row").length, days: [...document.querySelectorAll(".outline-day")].length, compacted: document.querySelectorAll(".outline-compaction").length, reading: reading.id, inside: p.left >= 0 && p.right <= innerWidth && p.bottom <= innerHeight && p.top >= 0, seen: r.top >= p.top && r.bottom <= p.bottom, sideways: list.scrollWidth - list.clientWidth, thread: document.querySelector(".thread").getBoundingClientRect().width };
    });
    await shot(page, name);
    check(`${theme} ${width}x${height}: the button covers nothing and takes no width, the list lies within the page and shows the place being read`,
      covered.over === 0 && covered.inside && covered.width === opened.thread && opened.inside && opened.seen && opened.reading === "outline-c" && opened.sideways <= 0 && opened.rows === 17 && opened.days === 3 && opened.compacted === 1, { covered, opened });
    await page.keyboard.type("log");
    await shot(page, `${name}-query`);
    const matches = await page.locator(".outline-row").count();
    await page.keyboard.press("Enter");
    const there = await messageNow(page, "c");
    await shot(page, `${name}-gone`);
    check(`${theme} ${width}x${height}: Enter goes to the message, at the top, in full sight and marked; no errors`, matches === 1 && there.seen && there.marked && there.time >= 0 && there.top < 40 && errors.length === 0, { matches, there, errors });
    await page.waitForTimeout(1700);
    check(`${theme} ${width}x${height}: the mark goes away`, !(await messageNow(page, "c")).marked);
    await close();
  }

  const { page, errors, close } = await open("t=light&turns=2000&stream=0", { width: 1000, height: 800 });
  await page.evaluate(() => {
    window.worst = 0;
    window.long = new PerformanceObserver((list) => { for (const e of list.getEntries()) worst = Math.max(worst, e.duration); });
    long.observe({ type: "longtask" });
  });
  const held = async () => { await page.waitForTimeout(60); return page.evaluate(() => { const was = worst; worst = 0; return Math.round(was); }); };
  await held();
  await page.evaluate(() => send({ type: "outline" }));
  const opening = await held();
  const rows = await page.evaluate(() => ({ rows: document.querySelectorAll(".outline-row").length, drawn: document.querySelectorAll("[data-turn]").length, reading: document.querySelector(".outline-row[aria-current]").id, unloaded: !document.querySelector('[data-turn="n600"]') }));
  await page.keyboard.type("601. ", { delay: 30 });
  const typing = await held();
  await page.keyboard.press("Enter");
  const there = await messageNow(page, "n600");
  const jump = await held();
  await shot(page, "outline-unloaded");
  check("the list has every message of 2000 turns, and goes to one that was not loaded", rows.rows === 1667 && rows.unloaded && rows.drawn < 40 && there?.seen && there.marked && there.top > 10 && there.top < 40, { rows, there });
  check("opening, typing and going there do not hold the page up", Math.max(opening, typing, jump) < 250, { opening, typing, jump });

  await page.evaluate(() => send({ type: "outline" }));
  const again = await page.evaluate(() => document.querySelector(".outline-row[aria-current]").id);
  for (let i = 0; i < 3; i++) await page.keyboard.press("ArrowUp");
  const steady = await page.evaluate(async () => {
    const state = () => ({ place: document.querySelector('[data-turn="n600"] .prompt').getBoundingClientRect().top, list: document.querySelector(".outline-list").scrollTop, active: document.querySelector('[aria-selected="true"]').id });
    const before = state();
    let written = 0;
    const changes = new MutationObserver((list) => (written += list.length));
    send({ type: "turn", turn: live("First") });
    await frame(); await frame();
    changes.observe(document.querySelector(".outline"), { childList: true, subtree: true, attributes: true, characterData: true });
    worst = 0;
    for (let i = 0; i < 60; i++) { send({ type: "delta", turn: "x", item: "a", text: i % 5 ? " more" : "\n\nmore" }); await frame(); }
    changes.disconnect();
    const after = state();
    return { same: before.place === after.place && before.list === after.list && before.active === after.active, written, rows: document.querySelectorAll(".outline-row").length, worst };
  });
  check("an answer being written and a new message leave the list open, its place and that of the page alone, and write nothing in it", again === "outline-n600" && steady.same && steady.written === 0 && steady.rows === 1668 && steady.worst < 250, { again, ...steady });

  // The reader's scroll carries the mark along; the list stays.
  await page.mouse.move(980, 700);
  await page.mouse.wheel(0, 6000);
  await page.waitForTimeout(200);
  const carried = await page.evaluate(() => document.querySelector(".outline-row[aria-current]").id);
  check("scrolling beside the list carries its mark along", carried !== "outline-n600", { carried });
  const place = await page.evaluate(() => scroller().scrollTop);
  await page.mouse.click(900, 600);
  const closed = await page.evaluate(() => ({ gone: !document.querySelector(".outline"), top: scroller().scrollTop, posted: posted.filter((m) => m.type === "outlining").at(-1) }));
  check("a press outside closes it where the page is", closed.gone && Math.abs(closed.top - place) < 1 && closed.posted.open === false && closed.posted.back === false, { place, closed });

  await page.evaluate(async () => { scroller().scrollTo(0, 1e9); await frame(); await frame(); });
  await page.locator(".outline-button").click();
  const end = await page.evaluate(() => document.querySelector(".outline-row[aria-current]").id);
  await page.keyboard.press("Escape");
  await page.evaluate(async () => { for (let i = 0; i < 10; i++) { send({ type: "delta", turn: "x", item: "a", text: "\n\nmore" }); await frame(); } });
  check("closed with Escape at the end it follows the end again", end === "outline-x" && (await page.evaluate(() => left())) <= 2, { end });

  // All over the thread, there and back.
  const missed = await page.evaluate(async () => {
    const ids = Array.from({ length: 40 }, (_, i) => `n${((i * 787) % 333) * 6}`);
    const missed = [];
    for (const id of ids) {
      send({ type: "outline" });
      document.getElementById(`outline-${id}`).click();
      const top = document.querySelector(`[data-turn="${id}"] .prompt`).getBoundingClientRect().top;
      if (!(top > 0 && top < 40)) missed.push([id, top]);
      await frame();
      const after = document.querySelector(`[data-turn="${id}"] .prompt`).getBoundingClientRect().top;
      if (Math.abs(after - top) > 1) missed.push([id, top, after]);
    }
    return missed;
  });
  const said = await page.evaluate(() => posted.filter((m) => m.type === "copy" || m.type === "scriptError" || m.type === "ended").length);
  check("forty messages gone to all over the thread come to the top and stay there; nothing is copied, no errors", missed.length === 0 && said === 0 && errors.length === 0, { missed, said, errors });
  await close();
}

/** The files a turn changed: quiet, below the answer, within a narrow page, in both looks and with the work hidden. */
async function changedFiles() {
  for (const theme of ["light", "dark"]) for (const width of [1000, 420]) {
    const { page, errors, close } = await open(`t=${theme}&stream=0`, { width, height: 760 });
    await page.evaluate(async () => {
      const time = new Date(Date.now() - 60000).toISOString();
      const dirs = "src/main/kotlin/dev/myair/some/rather/long/directory/of/a/package/";
      const file = (i) => ({ path: `E:\\p\\${i}`, shown: `${i % 3 ? dirs : ""}${["Scanner.kt", "page.tsx", "README.md", "a-very-long-name-of-a-file-that-hardly-fits-a-narrow-page.json"][i % 4].replace(".", `${i}.`)}`, state: ["changed", "created", "changed", "deleted"][i % 4], added: i === 5 ? null : i * 3, removed: i === 5 ? null : i });
      const turn = (id, n, partial) => ({ id, prompt: { text: `Change ${n} files`, images: [], time, pastes: [] }, state: "done", started: time, ended: time, items: [{ kind: "text", id: "a", markdown: "The files are changed, and the tests pass.", streaming: false }], changes: { files: Array.from({ length: n }, (_, i) => file(i)), partial } });
      send({ type: "reset", dark: document.documentElement.dataset.theme === "dark", look: look(), turns: [turn("one", 1, false), turn("many", 24, true)] });
      for (let i = 0; i < 4; i++) await frame();
    });
    const many = page.locator('[data-turn="many"] .changes');
    const closed = await many.evaluate((e) => ({ height: e.getBoundingClientRect().height, line: e.querySelector(".fold").getBoundingClientRect().height, given: getComputedStyle(e.querySelector(".given")).position }));
    await shot(page, `files-${theme}-${width}-closed`);
    await many.locator(".fold").click();
    await many.locator("li").nth(1).hover();
    await page.waitForTimeout(150);
    const open_ = await many.evaluate((e) => ({
      rows: e.querySelectorAll("li").length,
      sideways: scroller().scrollWidth - scroller().clientWidth,
      out: [...e.querySelectorAll("li > *")].filter((x) => x.getBoundingClientRect().right > document.querySelector(".prompt").getBoundingClientRect().right + 1).length,
      high: [...e.querySelectorAll("li")].filter((x) => x.getBoundingClientRect().height > 32).length,
      names: [...e.querySelectorAll(".name")].filter((x) => x.textContent.length < 14 && (x.scrollWidth > x.clientWidth || x.offsetWidth > x.parentElement.offsetWidth)).length,
    }));
    await shot(page, `files-${theme}-${width}-open`);
    await many.locator("li .changed-file").first().click();
    await many.locator("li .quiet").first().click();
    await page.locator('[data-turn="one"] .line > .quiet').click();
    const asked = await page.evaluate(() => posted.filter((m) => m.type !== "ready").map((m) => `${m.type} ${m.turn ?? ""} ${m.path}`));
    check(`${theme} ${width}: the files of a turn are one line, open to ten rows of one line within the page`, closed.height < 40 && open_.rows === 10 && open_.sideways === 0 && open_.out === 0 && open_.high === 0 && open_.names === 0, { closed, open_ });
    check(`${theme} ${width}: a file asks for its diff and itself, the line for all; no errors`, asked.length === 3 && asked[0].startsWith("openTurnDiff many E:") && asked[1].startsWith("openFile  E:") && asked[2] === "openTurnDiff one null" && errors.length === 0, { asked, errors });
    await page.evaluate(async () => { send({ type: "theme", dark: document.documentElement.dataset.theme === "dark", look: look({ showWork: false }) }); await frame(); await frame(); });
    check(`${theme} ${width}: the line stays when claude's work is hidden`, await page.evaluate(() => document.querySelectorAll(".changes").length) === 2);
    await close();
  }
}

const parts = { outlining, finding, changedFiles, pointing, looks, measuring, appearance, dragging, lines, prose, messages, continuing, hiding, times, images, resultImages, selecting, scrollbars, streaming, survival, hostile, figures, themes, longThread, longThreadWithFigures, keyboard };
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
