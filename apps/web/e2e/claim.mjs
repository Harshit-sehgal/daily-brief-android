// Measurement: how often a first visit ends with an uncontrolled page, by when it reloads.
import * as playwright from "playwright";
const site = process.env.DAILYBRIEF_WEB_BASE;
const engine = process.env.DAILYBRIEF_BROWSER ?? "chromium";
const browser = await playwright[engine].launch(process.env.DAILYBRIEF_CHROME_PATH && engine === "chromium" ? { executablePath: process.env.DAILYBRIEF_CHROME_PATH } : {});
for (const way of ["reload at once", "reload once ready"]) {
  let bad = 0, nextVisit = 0; const states = [];
  for (let i = 0; i < 60; i++) {
    const c = await browser.newContext();
    const p = await c.newPage();
    await p.goto(site + "/");
    await p.evaluate(() => localStorage.setItem("dailybrief.workspaceId", "w1"));
    if (way === "reload once ready") await p.evaluate(() => navigator.serviceWorker.ready.then(() => {}));
    else await p.waitForTimeout((i % 12) * 25); // move the reload across the install
    await p.reload();
    const ok = await p.waitForFunction(() => navigator.serviceWorker.controller !== null, undefined, { timeout: 5000 }).then(() => true, () => false);
    if (!ok) {
      bad++;
      states.push(await p.evaluate(async () => { const r = await navigator.serviceWorker.getRegistration(); return `${(performance.now() / 1000).toFixed(1)}s i=${r?.installing?.state} w=${r?.waiting?.state} a=${r?.active?.state}`; }));
      const q = await c.newPage(); await q.goto(site + "/");
      if (await q.evaluate(() => navigator.serviceWorker.controller !== null)) nextVisit++;
    }
    await c.close();
  }
  console.log("CLAIM", engine, way, `uncontrolled ${bad}/60`, `next visit controlled ${nextVisit}/${bad}`, states.slice(0, 5));
}
await browser.close();
