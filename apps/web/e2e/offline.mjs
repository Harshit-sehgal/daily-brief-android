// The installed app with no signal: needs a production build (the service worker is not
// registered in development) served against e2e/mock-api.mjs.
//
//   NEXT_PUBLIC_FIXTURE=1 NEXT_PUBLIC_API_BASE=http://localhost:8097 npx next build
//   npx next start -p 3012 &   DAILYBRIEF_WEB_BASE=http://localhost:3012 node e2e/offline.mjs
import assert from "node:assert/strict";
import http from "node:http";
import * as playwright from "playwright";

// DAILYBRIEF_BROWSER=firefox|webkit runs the same checks in another engine, as in notebook.mjs.
const engineName = process.env.DAILYBRIEF_BROWSER ?? "chromium";

const base = process.env.DAILYBRIEF_WEB_BASE ?? "http://localhost:3012";
const api = process.env.DAILYBRIEF_MOCK_API ?? "http://localhost:8097";
await fetch(`${api}/v1/fixture/reset`, { method: "POST" });

const browser = await playwright[engineName].launch({
  ...(engineName === "chromium" && process.env.DAILYBRIEF_CHROME_PATH ? { executablePath: process.env.DAILYBRIEF_CHROME_PATH } : {}),
});
const context = await browser.newContext({ viewport: { width: 1280, height: 800 } });
await context.addInitScript(() => {
  localStorage.setItem("dailybrief.workspaceId", "w1");
  sessionStorage.setItem("dailybrief.csrf", "mock-csrf");
});
const page = await context.newPage();
try {
  await page.goto(base + "/", { waitUntil: "networkidle" });
  await page.getByText("Renew the domain").waitFor();
  // The worker takes the shell on its first visit.
  await page.evaluate(() => navigator.serviceWorker.ready);
  await page.waitForFunction(() => navigator.serviceWorker.controller !== null);
  await page.waitForTimeout(500);

  await context.setOffline(true);
  // Mock API requests are cross-origin and fail like any other when offline.
  await page.reload({ waitUntil: "domcontentloaded" });
  await page.getByRole("heading", { name: "This week" }).waitFor();
  await page.getByText("Renew the domain").waitFor(); // last visit's pages, from the browser
  await page.getByText(/^Offline/).waitFor();

  // A jot written with no signal is on the page at once and kept to send.
  const line = page.getByRole("textbox", { name: "Inbox task title" });
  await line.fill("Written on the train");
  await line.press("Enter");
  await page.locator("#inbox li", { hasText: "Written on the train" }).waitFor();
  await page.getByText(/1 jotted, kept to send/).waitFor();

  // Closing and reopening the notebook, still offline, still shows the unsent jot.
  await page.reload({ waitUntil: "domcontentloaded" });
  await page.locator("#inbox li", { hasText: "Written on the train" }).waitFor();

  // Another page of the app opens offline too.
  await page.goto(base + "/today", { waitUntil: "domcontentloaded" });
  await page.getByRole("heading", { name: "Today", level: 1 }).waitFor();

  // Signal back: the jot is sent without being asked.
  await context.setOffline(false);
  await page.evaluate(() => window.dispatchEvent(new Event("online")));
  await assert.doesNotReject(async () => {
    for (let i = 0; i < 40; i++) {
      const tasks = await (await fetch(`${api}/v1/tasks`)).json();
      if (tasks.some((t) => t.title === "Written on the train")) return;
      await new Promise((r) => setTimeout(r, 250));
    }
    throw new Error("the offline jot never reached the server");
  });

  // A weak link in front of the same site: it can go silent (every request is taken, none
  // is answered, which is not the same as being offline), be slow, and carry a new deploy.
  const link = { silent: false, slow: 0, deploy: 1, broken: false };
  const front = http.createServer((request, response) => {
    if (!link.silent) setTimeout(() => forward(request, response), link.slow);
  });
  const forward = (request, response) => {
    if (link.broken && request.url.includes("deploy=")) return void response.writeHead(404).end();
    const onward = http.request(new URL(request.url, base), { method: request.method, headers: { ...request.headers, "accept-encoding": "identity" } }, (answer) => {
      const chunks = [];
      answer.on("data", (chunk) => chunks.push(chunk));
      answer.on("end", () => {
        let body = Buffer.concat(chunks);
        const headers = { ...answer.headers };
        if (headers["content-type"]?.startsWith("text/html")) {
          // The second deploy differs in one script's name and in the page's title.
          body = Buffer.from(body.toString().replace("</head>", `<script src="/_next/static/none.js?deploy=${link.deploy}"></script><meta name="deploy" content="${link.deploy}"></head>`));
          delete headers["content-length"];
          delete headers["transfer-encoding"];
        }
        const added = request.url.includes("deploy=");
        response.writeHead(added ? 200 : answer.statusCode, added ? { "content-type": "text/javascript" } : headers);
        response.end(added ? "" : body);
      });
    });
    onward.on("error", () => response.destroy());
    request.pipe(onward);
  };
  await new Promise((ready) => front.listen(0, "127.0.0.1", ready));
  const site = `http://localhost:${front.address().port}`;
  const weak = await browser.newContext({ viewport: { width: 1280, height: 800 } });
  let apiSilent = false;
  await weak.route(`${api}/**`, (route) => (apiSilent ? undefined : route.continue()));
  const open = async (path, heading) => {
    const opened = await weak.newPage();
    await opened.goto(site + path, { waitUntil: "commit", timeout: 10_000 });
    await opened.getByRole("heading", { name: heading, level: 1 }).waitFor({ timeout: 10_000 });
    const deploy = await opened.locator("meta[name=deploy]").first().getAttribute("content");
    return { opened, deploy: Number(deploy) };
  };
  /** Waits until the worker has kept this deploy: it goes on after the page has opened. */
  const kept = async (deploy) => {
    for (let i = 0; i < 60; i++) {
      const page = await weak.pages()[0].evaluate(async () => (await caches.match("/"))?.text());
      if (page?.includes(`name="deploy" content="${deploy}"`)) return;
      await new Promise((r) => setTimeout(r, 250));
    }
    throw new Error(`deploy ${deploy} was never kept`);
  };
  try {
    const first = await weak.newPage();
    await first.goto(site + "/");
    await first.evaluate(() => localStorage.setItem("dailybrief.workspaceId", "w1"));
    await first.reload();
    await first.getByText("Renew the domain").waitFor();
    await first.waitForFunction(() => navigator.serviceWorker.controller !== null);
    await kept(1);

    // Silent: the notebook opens, and so does a page this browser has never been to.
    link.silent = true;
    apiSilent = true;
    for (const [path, heading] of [["/", "This week"], ["/today", "Today"]]) await (await open(path, heading)).opened.close();

    // A jot written on a silent link outlives the page it was written on.
    const { opened: writing } = await open("/", "This week");
    const silentLine = writing.getByRole("textbox", { name: "Inbox task title" });
    await silentLine.fill("Written in the lift");
    await silentLine.press("Enter");
    await writing.locator("#inbox li", { hasText: "Written in the lift" }).waitFor();
    await writing.close();
    link.silent = false;
    front.closeAllConnections();
    apiSilent = false;
    const { opened: later } = await open("/", "This week");
    await later.locator("#inbox li", { hasText: "Written in the lift" }).waitFor();
    await later.waitForFunction(() => localStorage.getItem("dailybrief.outbox") === null);
    const stored = await (await fetch(`${api}/v1/tasks`)).json();
    assert.equal(stored.filter((t) => t.title === "Written in the lift").length, 1, "the jot is sent once");
    await later.close();

    // A page that was never kept waits for its own answer: the week must not stand in for it.
    link.slow = 2_500;
    await (await open("/privacy", "Privacy")).opened.close();

    // A new deploy is what opens, at once on a working link.
    link.slow = 300;
    link.deploy = 2;
    const second = await open("/", "This week");
    assert.equal(second.deploy, 2, "a working link opens the newest deploy");
    await second.opened.close();
    await kept(2);

    // On a slow one the kept notebook opens, and the new one the next time.
    link.slow = 2_500;
    link.deploy = 3;
    const third = await open("/", "This week");
    assert.equal(third.deploy, 2, "a slow link opens the kept page");
    await kept(3);
    await third.opened.close();
    const fourth = await open("/", "This week");
    assert.equal(fourth.deploy, 3, "and the new deploy after that");
    await fourth.opened.close();

    // A page whose scripts could not be had never replaces one that opens.
    link.slow = 0;
    link.deploy = 4;
    link.broken = true;
    const fifth = await open("/", "This week");
    await fifth.opened.waitForTimeout(1_000);
    await fifth.opened.close();
    link.silent = true;
    const sixth = await open("/", "This week");
    assert.equal(sixth.deploy, 3, "the last whole notebook is still the kept one");
    await sixth.opened.close();
    link.silent = false;
    front.closeAllConnections();
    link.broken = false;

    // Kept too long ago: a link that is only slow is waited for.
    await weak.pages()[0].evaluate(async () => {
      for (const name of await caches.keys()) {
        const cache = await caches.open(name);
        const old = await cache.match("/");
        const headers = new Headers(old.headers);
        headers.set("date", new Date(Date.now() - 2 * 86_400_000).toUTCString());
        await cache.put("/", new Response(await old.blob(), { headers }));
      }
    });
    link.slow = 2_500;
    const seventh = await open("/", "This week");
    assert.equal(seventh.deploy, 4, "a notebook kept two days ago gives way to a slow answer");

    // Signing out on a silent link still leaves nothing of the notebook on the device.
    link.silent = true;
    apiSilent = true;
    const leaving = seventh.opened;
    await leaving.goto(site + "/settings", { waitUntil: "commit" });
    await leaving.getByRole("button", { name: /sign out/i }).click();
    await leaving.waitForFunction(() => !Object.keys(localStorage).some((k) => /^dailybrief\.(?!ink$|paper$)/.test(k)), undefined, { timeout: 40_000 });
    const { opened: after } = await open("/", /./);
    assert.equal(await after.getByText("Renew the domain").count(), 0, "a signed-out notebook shows no tasks");
    const shell = await after.evaluate(async () => {
      const texts = [];
      for (const name of await caches.keys()) for (const r of await (await caches.open(name)).matchAll()) texts.push(await r.text());
      return texts.join("\n");
    });
    assert.ok(!shell.includes("Renew the domain"), "and the kept shell never held one");
  } finally {
    await weak.close();
    front.closeAllConnections();
    front.close();
  }
  console.log("offline: OK — shell and last pages open with no signal, a jot is kept and sent; a silent link does not keep it shut, nor on an old deploy");
} finally {
  await browser.close();
}
