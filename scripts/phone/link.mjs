// A link in front of the server that can be slow, silent (takes every request, answers none) or dead.
// node link.mjs <listen> <server port>;  control: GET /__link?rtt=&kbps=&mode=ok|silent|dead
import http from "node:http";
const [listen, target] = process.argv.slice(2).map(Number);
const link = { rtt: 0, kbps: 0, mode: "ok" };
const sockets = new Set();
let token = null, seen = 0;
let last = Promise.resolve(); // one pipe: answers share the bandwidth
const wait = (ms) => new Promise((r) => setTimeout(r, ms));
const srv = http.createServer((q, s) => {
  if (q.url.startsWith("/__link")) {
    for (const [k, v] of new URL(q.url, "http://x").searchParams) link[k] = k === "mode" ? v : Number(v);
    const out = JSON.stringify({ ...link, token, seen });
    s.end(out);
    if (q.url.includes("cut=1")) for (const other of sockets) if (other !== q.socket) other.destroy();
    return;
  }
  seen += 1;
  if (link.mode === "dead") return void s.destroy();
  if (link.mode === "silent") return void q.resume();
  if (q.headers.authorization) token = q.headers.authorization;
  const body = [];
  q.on("data", (d) => body.push(d));
  q.on("end", async () => {
    await wait(link.rtt);
    if (link.mode !== "ok" && link.mode !== "lost") return;
    const u = http.request({ port: target, path: q.url, method: q.method, headers: q.headers }, (r) => {
      const got = [];
      r.on("data", (d) => got.push(d));
      r.on("end", () => {
        const all = Buffer.concat(got);
        const mode = link.mode;
        last = last.then(() => (link.kbps ? wait((all.length * 8) / link.kbps) : undefined)).then(() => {
          if (link.mode === "lost" || mode === "lost") return; // the reply is lost: the server acted
          const h = { ...r.headers }; delete h["transfer-encoding"]; h["content-length"] = all.length;
          if (!s.destroyed) { s.writeHead(r.statusCode, h); s.end(all); }
        });
      });
    });
    u.on("error", () => s.destroy());
    u.end(Buffer.concat(body));
  });
});
srv.on("connection", (c) => { sockets.add(c); c.on("close", () => sockets.delete(c)); });
srv.keepAliveTimeout = 60_000;
srv.listen(listen, "0.0.0.0");
