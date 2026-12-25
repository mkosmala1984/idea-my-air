// Puts messages of real sessions (TranscriptMessages.kt writes them) into the built page in a headless Chrome: opens each,
// scrolls through all of it both ways, changes the width and the size of the text and streams an answer at its end. Prints
// counts and kinds of errors only, never text of a session. Usage: npm run drive:real -- <directory of the messages>;
// HIDE_WORK=1 does it with claude's work hidden.
import { readdirSync, readFileSync } from "node:fs";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { chromium } from "playwright-core";

const dir = resolve(process.argv[2] ?? (() => { throw new Error("name the directory of the messages"); })());
const PAGE = pathToFileURL(resolve(process.env.PAGE ?? resolve(import.meta.dirname, "../../src/main/resources/session/index.html"))).href;
const only = process.argv.slice(3);
const browser = await chromium.launch({ channel: "chrome", headless: true, ignoreDefaultArgs: ["--hide-scrollbars"] });
const LOOKS = [{ fontFamily: null, fontSize: 14, width: 812 }, { fontFamily: "Google Sans", fontSize: 18, width: 1044 }];
const SIZES = [[620, 900], [900, 700], [1400, 1000]];
let failed = 0;

for (const file of readdirSync(dir).filter((f) => f.endsWith(".json") && (!only.length || only.includes(f)))) {
  const message = JSON.parse(readFileSync(resolve(dir, file), "utf8"));
  for (const [i, change] of LOOKS.entries()) for (const [width, height] of i ? SIZES : SIZES.slice(0, 1)) for (const scale of i ? [1, 1.5] : [1]) {
    const context = await browser.newContext({ viewport: { width, height }, deviceScaleFactor: scale });
    const page = await context.newPage();
    const errors = {};
    const note = (text) => { const kind = text.replace(/https?:\S+/g, "").split("\n")[0].slice(0, 70); errors[kind] = (errors[kind] ?? 0) + 1; };
    page.on("pageerror", (e) => note(e.message));
    await page.addInitScript(() => {
      window.posted = [];
      window.mySessionPost = (json) => window.posted.push(JSON.parse(json));
    });
    await page.goto(`${PAGE}#stream=0`);
    await page.waitForSelector(".turn");
    const look = { ...message.look, ...change, showWork: process.env.HIDE_WORK !== "1" };
    const at = {};
    const step = async (name, fn, arg) => {
      if (at.dead) return;
      const value = await page.evaluate(fn, arg).catch((e) => { note(e.message); return null; });
      at[name] = value;
      if (await page.evaluate(() => !document.querySelector(".turn"))) at.dead = name;
    };
    await page.evaluate(() => {
      window.frame = () => new Promise((done) => requestAnimationFrame(() => setTimeout(done)));
      window.S = () => document.querySelector(".scroller");
      window.left = () => Math.round(S().scrollHeight - S().scrollTop - S().clientHeight);
      window.empty = () => [...document.querySelectorAll("[data-gap]")].filter((g) => { const b = g.getBoundingClientRect(); return b.bottom > 1 && b.top < innerHeight - 1; }).length;
    });
    const json = JSON.stringify({ ...message, look });
    await step("open", async (json) => { const t = performance.now(); mySession.apply(json); await frame(); const first = performance.now() - t; for (let i = 0; i < 5; i++) await frame(); return { ms: Math.round(first), left: left() }; }, json);
    const scroll = async (d) => {
      let gaps = 0, steps = 0, worst = 0;
      const until = performance.now() + 9000;
      S().scrollTop = d > 0 ? 0 : S().scrollHeight;
      for (let same = 0; same < 3 && performance.now() < until; steps++) {
        const was = S().scrollTop, t = performance.now();
        S().scrollTop += d;
        await frame();
        worst = Math.max(worst, performance.now() - t);
        gaps += empty();
        same = Math.abs(S().scrollTop - was) < 1 ? same + 1 : 0;
      }
      return { steps, gaps, worst: Math.round(worst), finished: performance.now() < until };
    };
    await step("up", scroll, -1500);
    await step("down", scroll, 1500);
    await step("jumps", async () => { for (let i = 0; i < 25; i++) { S().scrollTop = S().scrollHeight * ((i * 0.37) % 1); await frame(); } return empty(); });
    for (const w of [width - 150, width + 200, width]) { if (at.dead) break; await page.setViewportSize({ width: w, height }); await step("width", async () => { await frame(); await frame(); return empty(); }); }
    await step("size", async (look) => { for (const fontSize of [12, 22, look.fontSize]) { mySession.apply(JSON.stringify({ type: "theme", dark: true, look: { ...look, fontSize } })); await frame(); await frame(); } return empty(); }, look);
    await step("stream", async () => {
      const time = new Date().toISOString();
      const turn = (streaming, markdown) => ({ id: "live", prompt: { text: "Go on", images: [], time, pastes: [] }, state: streaming ? "working" : "done", started: time, ended: streaming ? null : time, items: [{ kind: "text", id: "a", markdown, streaming }], changes: null });
      mySession.apply(JSON.stringify({ type: "turn", turn: turn(true, "First") }));
      for (let i = 0; i < 60; i++) { mySession.apply(JSON.stringify({ type: "delta", turn: "live", item: "a", text: i % 9 ? " more words" : "\n\n- a point" })); await frame(); }
      mySession.apply(JSON.stringify({ type: "turn", turn: turn(false, "Whole") }));
      await frame(); await frame();
      return left();
    });
    const reported = await page.evaluate(() => posted.filter((m) => m.type === "scriptError").map((m) => m.message));
    reported.forEach((m) => note(`reported: ${m}`));
    if (at.dead || Object.keys(errors).length) failed++;
    console.log(file, `${width}x${height}@${scale} ${look.fontSize}px`, message.turns.length, "turns", JSON.stringify(at), JSON.stringify(errors));
    await context.close();
  }
}
await browser.close();
process.exit(failed ? 1 : 0);
