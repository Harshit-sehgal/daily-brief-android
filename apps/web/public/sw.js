/*
 * The notebook's service worker: what lets the installed app open with no signal.
 *
 * It keeps the app's own shell — the four pages and the hashed scripts, styles and
 * fonts they load — and nothing else. Your tasks and calendar are never cached here:
 * the API is another origin, which this worker does not touch, and the client keeps
 * its own last-seen pages (lib/offline.ts). Pages are fetched from the network first so
 * a deploy is picked up at once; the cache answers when the network cannot, or
 * is slow to.
 */
const CACHE = "dailybrief-shell-v1";
const PAGES = ["/", "/today", "/projects", "/settings"];
// How long a page is waited for while a kept one could be opened instead. An ordinary
// connection, 3G included, answers sooner and so always opens the newest deploy. A kept
// page the network has not confirmed for a day is worth a longer wait: a link that is only
// slow must not go on opening an old notebook.
const PATIENCE_MS = 1_500;
const PATIENCE_WHEN_OLD_MS = 6_000;
const OLD_MS = 24 * 60 * 60_000;
// When a request that has had no answer is dropped. The browser never drops it, and enough
// of them left on a silent link would keep the next visit's requests waiting behind them.
const GIVE_UP_MS = 30_000;
// How long an opened page has to say it is being used, and how soon one may be turned again.
const ASK_MS = 3_000;
const TURN_AGAIN_MS = 60_000;

self.addEventListener("install", (event) => {
  event.waitUntil(
    caches
      .open(CACHE)
      .then((cache) => Promise.allSettled(PAGES.map((page) => fetch(page).then((response) => response.ok && keepPage(cache, page, response)))))
      .then(() => self.skipWaiting()),
  );
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches
      .keys()
      .then((keys) => Promise.all(keys.filter((key) => key !== CACHE).map((key) => caches.delete(key))))
      .then(() => self.clients.claim()),
  );
});

/** Hashed build output named in a page: what it cannot open without. */
function assetsOf(html) {
  return [...new Set(html.match(/\/_next\/static\/[^"'\\\s<>()]+/g) ?? [])];
}

/** Whether everything a kept page loads is kept beside it. */
async function isWhole(cache, page) {
  const kept = await Promise.all(assetsOf(await page.clone().text()).map((path) => cache.match(path)));
  return kept.length > 0 && !kept.includes(undefined);
}

/**
 * Keeps a page only once everything it loads is kept too. The kept copy may be opened with
 * no signal, and a new deploy's page beside the last deploy's scripts would open blank.
 * When something could not be fetched, the last good copy is left alone.
 */
async function keepPage(cache, request, response) {
  const assets = assetsOf(await response.clone().text());
  await Promise.all(assets.map(async (path) => (await cache.match(path)) ?? cache.add(path)));
  if (!(await isWhole(cache, response))) return false;
  await cache.put(request, response);
  return true;
}

/** Whether the reader has begun using a page. One that does not answer has not started at all. */
function inUse(page) {
  return new Promise((resolve) => {
    const { port1, port2 } = new MessageChannel();
    port1.onmessage = (event) => resolve(event.data === true);
    setTimeout(resolve, ASK_MS, false);
    page.postMessage("in-use?", [port2]);
  });
}

let turnedAt = 0;
/**
 * A kept page was opened because the link was slow, and the answer turned out to be a newer
 * deploy. It is on the device now, so the page is turned to it, unless the reader has begun.
 * This is also the way out of a release that does not start: that page cannot answer.
 */
async function turnToNewer(event) {
  // A shared line is only in the address it arrived by, and the page has tidied that away.
  if (new URL(event.request.url).search || Date.now() - turnedAt < TURN_AGAIN_MS) return;
  const page = await self.clients.get(event.resultingClientId);
  if (page?.visibilityState !== "visible" || (await inUse(page))) return;
  turnedAt = Date.now();
  await page.navigate(page.url);
}

function patienceFor(kept) {
  const keptAt = Date.parse(kept.headers.get("date") ?? "");
  return Date.now() - keptAt < OLD_MS ? PATIENCE_MS : PATIENCE_WHEN_OLD_MS;
}

/**
 * The network's answer, unless it is slow in coming and there is a kept one. A phone on a
 * weak signal is not offline: the request neither answers nor fails, and waiting for it
 * kept a notebook that was already on the device closed for as long as the signal stayed
 * that way. The late answer is not wasted: it is kept, and takes the page's place when it
 * is a newer deploy and nobody has begun using the old one, or else opens next time.
 */
async function networkFirst(event, request, fallback) {
  const cache = await caches.open(CACHE);
  const isPage = fallback !== undefined;
  const giveUp = new AbortController();
  const silence = setTimeout(() => giveUp.abort(), GIVE_UP_MS);
  // A page's own request is passed on untouched: a browser may refuse to alter one.
  const network = fetch(request, isPage ? undefined : { signal: giveUp.signal }).finally(() => clearTimeout(silence));
  let openedLate = null; // what the kept page loads, once it was opened for being quicker
  const keep = async (response) => {
    if (!isPage) return cache.put(request, response);
    const loads = assetsOf(await response.clone().text()).join();
    if ((await keepPage(cache, request, response)) && openedLate !== null && openedLate !== loads) await turnToNewer(event);
  };
  event.waitUntil(network.then((response) => response.ok && keep(response.clone())).catch(() => {}));
  const answer = network.then((response) => response.clone());
  answer.catch(() => {}); // read below, or not at all when the kept page has been opened
  const kept = await cache.match(request);
  if (kept) {
    const late = new Promise((resolve) => setTimeout(resolve, patienceFor(kept), "late"));
    const got = await Promise.race([answer.then(() => "answer", () => "failure"), late]);
    // With no network at all a kept page is opened as it is; with a slow one, only if it
    // needs nothing more from the network.
    if (got === "failure" || (got === "late" && (!isPage || (await isWhole(cache, kept))))) {
      if (got === "late" && isPage) openedLate = assetsOf(await kept.clone().text()).join();
      return kept;
    }
  }
  // Another page stands in only for one that cannot be had, never for one still on its way.
  return answer.catch(async (error) => {
    const other = kept ?? (isPage ? await cache.match(fallback) : undefined);
    if (other) return other;
    throw error;
  });
}

async function cacheFirst(request) {
  const cache = await caches.open(CACHE);
  const kept = await cache.match(request);
  if (kept) return kept;
  const response = await fetch(request);
  if (response.ok) cache.put(request, response.clone());
  return response;
}

self.addEventListener("fetch", (event) => {
  const { request } = event;
  if (request.method !== "GET") return;
  const url = new URL(request.url);
  if (url.origin !== self.location.origin) return;
  // The OAuth return carries a one-time code; it is never kept.
  if (url.pathname.startsWith("/auth/")) return;

  if (request.mode === "navigate") {
    // A share or shortcut arrives as /?jot=1&text=…: the shell is the same page.
    const page = PAGES.includes(url.pathname) ? url.pathname : "/";
    event.respondWith(networkFirst(event, url.search ? new Request(page) : request, page).catch(() => caches.match("/")));
    return;
  }
  // Hashed build output never changes under one name.
  if (url.pathname.startsWith("/_next/static/") || url.pathname.startsWith("/icons/")) {
    event.respondWith(cacheFirst(request));
    return;
  }
  // Page-to-page navigation inside the app fetches a small payload per page.
  if (url.searchParams.has("_rsc")) event.respondWith(networkFirst(event, request));
});
