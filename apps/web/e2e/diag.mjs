// What page-to-page payloads each engine keeps, and whether they answer on a silent link.
import http from "node:http"; import * as playwright from "playwright"; const engine = playwright[process.env.DAILYBRIEF_BROWSER ?? "chromium"];
const target = Number(process.argv[2]); let silent = false; const seen = [];
const srv = http.createServer((q, s) => { if (q.url.includes("_rsc")) seen.push(`${silent ? "SILENT " : ""}${q.url} pre=${q.headers["next-router-prefetch"]} seg=${q.headers["next-router-segment-prefetch"]} tree=${(q.headers["next-router-state-tree"] ?? "").length}`); if (silent) return; const u = http.request({ port: target, path: q.url, method: q.method, headers: q.headers }, (r) => { s.writeHead(r.statusCode, r.headers); r.pipe(s); }); u.on("error", () => s.destroy()); q.pipe(u); });
await new Promise((r) => srv.listen(8241, r)); const base = "http://localhost:8241"; const b = await engine.launch({ ...(process.env.CHROME ? { executablePath: process.env.CHROME } : {}) });
const c = await b.newContext(); await c.addInitScript(() => localStorage.setItem("dailybrief.workspaceId", "w1"));
let p = await c.newPage(); await p.goto(base); await p.waitForFunction(() => navigator.serviceWorker.controller !== null); await p.waitForTimeout(1500); await p.close();
p = await c.newPage(); await p.goto(base); await p.waitForTimeout(3000);
const keys = () => p.evaluate(async () => { const out = []; for (const n of await caches.keys()) { const k = await caches.open(n); for (const q of await k.keys()) if (q.url.includes("_rsc")) { const r = await k.match(q); const r2 = await k.match(q.url); out.push([q.url.replace(location.origin, ""), [...q.headers.keys()].join(","), "vary " + (r ?? (await k.match(q, { ignoreVary: true })))?.headers.get("vary"), "self " + !!r, "url " + !!r2].join(" | ")); } } return out; });
console.log("KEPT\n" + (await keys()).join("\n")); console.log("ASKED\n" + seen.join("\n")); seen.length = 0; await p.close();
silent = true; p = await c.newPage(); p.on("request", (r) => r.url().includes("_rsc") && console.log("PAGE ASKS", r.url().replace(base, ""), JSON.stringify(Object.fromEntries(Object.entries(r.headers()).filter(([k]) => /^(rsc|next)/.test(k))))));
p.on("requestfinished", (r) => r.url().includes("_rsc") && console.log("PAGE GOT", r.url().replace(base, ""))); p.on("console", (m) => console.log("CONSOLE", m.text().slice(0, 200)));
await p.goto(base, { waitUntil: "commit" }); await p.waitForTimeout(5000); console.log("tap"); const t = Date.now(); await p.locator('a[href="/today"]').first().click();
console.log("Today", await p.waitForURL("**/today", { timeout: 45000 }).then(() => true, () => false), Date.now() - t); console.log("ASKED\n" + seen.join("\n")); await b.close(); srv.closeAllConnections(); srv.close();
