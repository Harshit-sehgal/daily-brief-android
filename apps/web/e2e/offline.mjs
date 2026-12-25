// The installed app with no signal: needs a production build (the service worker is not
// registered in development) served against e2e/mock-api.mjs.
//
//   NEXT_PUBLIC_FIXTURE=1 NEXT_PUBLIC_API_BASE=http://localhost:8097 npx next build
//   npx next start -p 3012 &   DAILYBRIEF_WEB_BASE=http://localhost:3012 node e2e/offline.mjs
import assert from "node:assert/strict";
import http from "node:http";
import * as playwright from "playwright";

// DAILYBRIEF_BROWSER=firefox|webkit runs the same checks in another engine, as in notebook.mjs:
// Safari and Firefox have their own service workers.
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

// A weak link in front of the site: it can be gone, go silent (every request is taken, none
// is answered, which is not the same as being offline), be slow, and carry a new deploy.
const link = { gone: false, silent: false, slow: 0, deploy: 1, broken: false, dud: false };
const front = http.createServer((request, response) => {
  if (link.gone) return void request.socket.destroy();
  if (!link.silent) setTimeout(() => forward(request, response), link.slow);
});
const forward = (request, response) => {
  if (link.broken && request.url.includes("deploy=")) return void response.writeHead(404).end();
  // Without the browser's own validator: the site behind is one build and would say "unchanged".
  const headers = { ...request.headers, "accept-encoding": "identity" };
  delete headers["if-none-match"];
  const onward = http.request(new URL(request.url, base), { method: request.method, headers }, (answer) => {
    const chunks = [];
    answer.on("data", (chunk) => chunks.push(chunk));
    answer.on("end", () => {
      let body = Buffer.concat(chunks);
      const headers = { ...answer.headers };
      if (headers["content-type"]?.startsWith("text/html")) {
        // Each deploy differs in one script's name and in a mark in the page; a dud never starts.
        let html = body.toString().replace("</head>", `<script src="/_next/static/none.js?deploy=${link.deploy}"></script><meta name="deploy" content="${link.deploy}"></head>`);
        if (link.dud) html = html.replaceAll('src="/_next/static/chunks/', 'data-src="/_next/static/chunks/');
        body = Buffer.from(html);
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

const page = await context.newPage();
// Playwright's own offline switch makes WebKit fail every navigation before the worker is
// asked, which Safari does not. There the link is cut instead and the browser told so.
const cut = engineName === "webkit";
if (cut) {
  await context.addInitScript(() => {
    const isCut = () => sessionStorage.getItem("cut") !== null;
    Object.defineProperty(Navigator.prototype, "onLine", { get: () => !isCut() });
    const real = window.fetch;
    window.fetch = (...request) => (isCut() ? Promise.reject(new TypeError("Load failed")) : real(...request));
  });
}
const setOffline = async (off) => {
  if (!cut) return context.setOffline(off);
  link.gone = off;
  await page.evaluate((off) => (off ? sessionStorage.setItem("cut", "1") : sessionStorage.removeItem("cut")), off);
};
try {
  await page.goto(site + "/", { waitUntil: "networkidle" });
  await page.getByText("Renew the domain").waitFor();
  // The worker takes the shell on its first visit.
  await page.evaluate(() => navigator.serviceWorker.ready);
  await page.waitForFunction(() => navigator.serviceWorker.controller !== null);
  await page.waitForTimeout(500);

  await setOffline(true);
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
  await page.goto(site + "/today", { waitUntil: "domcontentloaded" });
  await page.getByRole("heading", { name: "Today", level: 1 }).waitFor();

  // Signal back: the jot is sent without being asked.
  await setOffline(false);
  await page.evaluate(() => window.dispatchEvent(new Event("online")));
  await assert.doesNotReject(async () => {
    for (let i = 0; i < 40; i++) {
      const tasks = await (await fetch(`${api}/v1/tasks`)).json();
      if (tasks.some((t) => t.title === "Written on the train")) return;
      await new Promise((r) => setTimeout(r, 250));
    }
    throw new Error("the offline jot never reached the server");
  });

  const weak = await browser.newContext({ viewport: { width: 1280, height: 800 } });
  let apiSilent = false;
  let apiStatus = 200;
  await weak.route(`${api}/**`, (route) => {
    if (apiSilent) return undefined;
    if (apiStatus === 200 || route.request().method() !== "POST") return route.continue();
    return route.fulfill({ status: apiStatus, json: { error: "try later" }, headers: { "access-control-allow-origin": site, "access-control-allow-credentials": "true" } });
  });
  const open = async (path, heading, inside = weak) => {
    const opened = await inside.newPage();
    await opened.goto(site + path, { waitUntil: "commit", timeout: 10_000 });
    await opened.getByRole("heading", { name: heading, level: 1 }).waitFor({ timeout: 10_000 });
    const deploy = await opened.locator("meta[name=deploy]").first().getAttribute("content");
    return { opened, deploy: Number(deploy) };
  };
  /** Waits until the worker has kept this deploy: it goes on after the page has opened. */
  const kept = async (deploy, inside = weak) => {
    for (let i = 0; i < 60; i++) {
      const page = await inside.pages()[0].evaluate(async () => (await caches.match("/"))?.text());
      if (page?.includes(`name="deploy" content="${deploy}"`)) return;
      await new Promise((r) => setTimeout(r, 250));
    }
    throw new Error(`deploy ${deploy} was never kept`);
  };
  const begin = async (inside) => {
    const first = await inside.newPage();
    await first.goto(site + "/");
    await first.evaluate(() => localStorage.setItem("dailybrief.workspaceId", "w1"));
    await first.reload();
    await first.getByText("Renew the domain").waitFor();
    await first.waitForFunction(() => navigator.serviceWorker.controller !== null);
    await kept(link.deploy, inside);
  };
  const deployOf = (opened) => opened.locator("meta[name=deploy]").first().getAttribute("content").then(Number);
  try {
    await begin(weak);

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

    // Nobody behind the proxy, or a sign-in that has lapsed, is not a refusal: the jot is kept.
    for (const [status, words] of [[502, "Written during a restart"], [401, "Written signed out"]]) {
      apiStatus = status;
      const { opened: refusing } = await open("/", "This week");
      const itsLine = refusing.getByRole("textbox", { name: "Inbox task title" });
      await itsLine.fill(words);
      await itsLine.press("Enter");
      await refusing.getByText(/is kept here and will be sent later/).waitFor();
      await refusing.close();
      const { opened: again } = await open("/", "This week"); // still refused: still kept
      await again.locator("#inbox li", { hasText: words }).waitFor();
      await again.waitForTimeout(1_500); // and still there once the server's own tasks are read
      assert.equal(await again.locator("#inbox li", { hasText: words }).count(), 1, `a jot met by ${status} stays on the page`);
      apiStatus = 200;
      await again.reload();
      await again.waitForFunction(() => localStorage.getItem("dailybrief.outbox") === null);
      const sent = await (await fetch(`${api}/v1/tasks`)).json();
      assert.equal(sent.filter((t) => t.title === words).length, 1, `a jot met by ${status} is sent once, later`);
      await again.close();
    }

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

    // On a slow one the kept notebook opens. One already being used is left alone, and the
    // new one opens the next time.
    link.slow = 2_500;
    link.deploy = 3;
    const third = await open("/", "This week");
    assert.equal(third.deploy, 2, "a slow link opens the kept page");
    await third.opened.keyboard.press("Shift");
    await kept(3);
    await third.opened.waitForTimeout(1_000);
    assert.equal(await deployOf(third.opened), 2, "a page in use is not turned");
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

    // A release that does not start is left behind in the same visit, slow link or not; so is
    // an old one nobody has touched.
    for (const dud of [true, false]) {
      const other = await browser.newContext({ viewport: { width: 1280, height: 800 } });
      Object.assign(link, { slow: 0, deploy: 5 });
      await begin(other);
      Object.assign(link, { deploy: 6, dud });
      const bad = await other.newPage();
      await bad.goto(site + "/");
      await kept(6, other);
      await bad.close();
      Object.assign(link, { deploy: 7, dud: false, slow: 2_500 });
      const opened = await other.newPage();
      await opened.goto(site + "/", { waitUntil: "commit" });
      assert.equal(await deployOf(opened), 6, "a slow link opens the kept page, good or bad");
      await opened.locator('meta[name=deploy][content="7"]').first().waitFor({ state: "attached", timeout: 20_000 });
      await opened.getByText("Renew the domain").waitFor();
      await other.close();
    }
    Object.assign(link, { slow: 0, deploy: 4 });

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
  }
  console.log(`offline (${engineName}): OK — shell and last pages open with no signal, a jot is kept and sent; a silent link does not keep it shut, nor on an old deploy or a broken one`);
} finally {
  await browser.close();
  front.closeAllConnections();
  front.close();
}
