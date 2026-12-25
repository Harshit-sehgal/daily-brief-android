// The notebook's own gestures, in a real browser against e2e/mock-api.mjs: jot, tick,
// highlight, rub out and write back, pencil in and apply, and the task card. Fast (no
// server, no database), so it is the inner loop for UI work; scripts/web-journey.sh
// remains the acceptance run against the real server.
//
//   node e2e/mock-api.mjs &   NEXT_PUBLIC_FIXTURE=1 NEXT_PUBLIC_API_BASE=http://localhost:8097 npx next dev -p 3007 &
//   node e2e/notebook.mjs
import assert from "node:assert/strict";
import * as playwright from "playwright";

// DAILYBRIEF_BROWSER=firefox|webkit runs the same gestures in another engine; WebKit is
// the one an iPhone and an iPad use. Chromium is the default and the one CI runs.
const engineName = process.env.DAILYBRIEF_BROWSER ?? "chromium";
const engine = playwright[engineName];
const { devices } = playwright;

const base = process.env.DAILYBRIEF_WEB_BASE ?? "http://localhost:3007";
const browser = await engine.launch({
  ...(engineName === "chromium" && process.env.DAILYBRIEF_CHROME_PATH ? { executablePath: process.env.DAILYBRIEF_CHROME_PATH } : {}),
  ...(engineName !== "chromium" && process.env.DAILYBRIEF_BROWSER_PATH ? { executablePath: process.env.DAILYBRIEF_BROWSER_PATH } : {}),
});
// Firefox has no mobile emulation; a phone-sized touch window stands in for it there.
const phoneOptions =
  engineName === "firefox"
    ? { viewport: { width: 390, height: 664 }, hasTouch: true }
    : { ...devices["iPhone 14"], defaultBrowserType: undefined };
const problems = [];
const api = process.env.DAILYBRIEF_MOCK_API ?? "http://localhost:8097";
await fetch(`${api}/v1/fixture/reset`, { method: "POST" });

async function open(options, path = "/", signedIn = true) {
  const context = await browser.newContext(options);
  if (signedIn) {
    await context.addInitScript(() => {
      localStorage.setItem("dailybrief.workspaceId", "w1");
      sessionStorage.setItem("dailybrief.csrf", "mock-csrf");
    });
  }
  const page = await context.newPage();
  page.on("pageerror", (e) => problems.push(`${path}: ${e.message}`));
  page.on("console", (m) => m.type() === "error" && problems.push(`${path}: ${m.text()}`));
  await page.goto(base + path, { waitUntil: "networkidle" });
  return page;
}

/** Waits until the page has asked for nothing for a while: everything before is answered. */
async function quiet(page, ms = 800) {
  let last = Date.now();
  const asked = () => (last = Date.now());
  page.on("request", asked);
  while (Date.now() - last < ms) await page.waitForTimeout(50);
  page.off("request", asked);
}

try {
  // ── a desk ──────────────────────────────────────────────────────────────
  const page = await open({ viewport: { width: 1440, height: 900 } });
  await page.getByRole("heading", { name: "This week" }).waitFor();
  const inbox = page.locator("#inbox");
  const row = (title) => inbox.locator("li", { hasText: title });

  // The calendar is on days other than today.
  await page.getByText("Quarterly planning").waitFor();

  // Jot: one line, Enter, and it is on the page with what was read from it.
  const line = page.getByRole("textbox", { name: "Inbox task title" });
  await line.fill("Call the bank 20m");
  await line.press("Enter");
  await row("Call the bank").getByText("20m").waitFor();
  assert.equal(await line.inputValue(), "", "the line clears for the next jot");
  assert.ok(await line.evaluate((el) => el === document.activeElement), "the pen stays on the line");

  // Tick it off; it stays, struck through. The pen is still on the jot line here, and
  // taking it off must not move the list under the pointer.
  const before = await row("Call the bank").boundingBox();
  await line.blur();
  assert.deepEqual(await row("Call the bank").boundingBox(), before, "the list does not shift when the jot line loses focus");
  await line.focus();
  await page.getByRole("checkbox", { name: "Call the bank, done" }).click();
  await inbox.locator("li.is-done", { hasText: "Call the bank" }).waitFor();

  // A task ticked the instant it is jotted — before its own save has come back — is
  // still ticked, not refused as unknown.
  await line.fill("Quick one");
  await line.press("Enter");
  await page.getByRole("checkbox", { name: "Quick one, done" }).click();
  await inbox.locator("li.is-done", { hasText: "Quick one" }).waitFor();
  await page.waitForLoadState("networkidle");
  assert.equal(await page.locator(".page-error").count(), 0, "no error for an edit made straight after a jot");
  await inbox.locator("li.is-done", { hasText: "Quick one" }).waitFor();
  await page.locator("body").click({ position: { x: 5, y: 5 } });

  // An edit reads back what it can have changed, not the whole notebook.
  await quiet(page);
  const calls = [];
  const note = (q) => q.url().startsWith(api) && calls.push(`${q.method()} ${new URL(q.url()).pathname}`);
  page.on("request", note);
  await page.getByRole("checkbox", { name: "Renew the domain, done" }).click();
  await inbox.locator("li.is-done", { hasText: "Renew the domain" }).waitFor();
  await quiet(page);
  assert.deepEqual(
    calls.map((c) => c.replace(/tasks\/.*/, "tasks/…")).sort(),
    ["GET /v1/plan-blocks", "GET /v1/portfolio", "GET /v1/today", "PATCH /v1/tasks/…"],
    "a tick reads back the plan and the counts, nothing else",
  );
  page.off("request", note);
  await page.getByRole("checkbox", { name: "Renew the domain, done" }).click();
  await inbox.locator("li:not(.is-done)", { hasText: "Renew the domain" }).waitFor();

  // The signal drops after the server has saved a tick and before it can say so. The page
  // takes the tick back and says why; the next edit finds out what the server really holds.
  await page.route("**/v1/tasks/*", async (route) => {
    await route.fetch();
    await route.abort("internetdisconnected");
  });
  await page.getByRole("checkbox", { name: "Renew the domain, done" }).click();
  await page.locator(".page-error", { hasText: "that change was not saved" }).waitFor();
  await inbox.locator("li:not(.is-done)", { hasText: "Renew the domain" }).waitFor();
  await page.unroute("**/v1/tasks/*");
  problems.splice(0, problems.length, ...problems.filter((p) => !/ERR_INTERNET_DISCONNECTED/.test(p)));
  await page.getByRole("checkbox", { name: "Reply to Kiran about the workshop, done" }).click();
  await inbox.locator("li.is-done", { hasText: "Renew the domain" }).waitFor();
  assert.equal(await page.locator(".page-error").count(), 0, "the next good edit clears the note");
  for (const title of ["Renew the domain", "Reply to Kiran about the workshop"]) {
    await page.getByRole("checkbox", { name: `${title}, done` }).click();
    await inbox.locator("li:not(.is-done)", { hasText: title }).waitFor();
  }
  await page.waitForLoadState("networkidle");

  // Highlighter (3): one touch marks a line.
  await page.keyboard.press("3");
  await page.getByRole("button", { name: /Highlighter/, pressed: true }).waitFor();
  await row("Renew the domain").getByRole("button", { name: "Renew the domain" }).click();
  await inbox.locator("li.is-highlighted", { hasText: "Renew the domain" }).waitFor();

  // Eraser (4): rubs a line out, and Undo writes it back.
  await page.keyboard.press("4");
  await row("Book train to Pune").getByRole("button", { name: "Book train to Pune" }).click();
  await page.getByText("Rubbed out").waitFor();
  assert.equal(await row("Book train to Pune").count(), 0, "the erased task leaves the inbox");
  await page.getByRole("button", { name: "Undo", exact: true }).click();
  await row("Book train to Pune").waitFor();

  // Pencil (2): drafts the task a place; nothing is saved until Apply.
  await page.keyboard.press("2");
  await row("Renew the domain").getByRole("button", { name: "Renew the domain" }).click();
  await page.getByText(/Pencilled in/).waitFor();
  await page.getByRole("button", { name: "Apply" }).click();
  await page.getByRole("button", { name: "Undo apply" }).waitFor();

  // Pen (Escape): a touch opens the task's card, where everything can be set.
  await page.keyboard.press("Escape");
  await row("Reply to Kiran").getByRole("button", { name: /Reply to Kiran/ }).click();
  const card = page.getByRole("dialog", { name: "Task" });
  await card.getByRole("button", { name: "1h", exact: true }).click();
  await card.getByRole("textbox", { name: "Task title" }).fill("Reply to Kiran");
  await card.getByRole("button", { name: "Close" }).click();
  await inbox.locator("li", { hasText: /^Reply to Kiran1h$/ }).waitFor();

  // The page turns to next week and back; next week has its own calendar.
  await page.getByRole("button", { name: "The week after" }).click();
  await page.getByRole("heading", { name: "Next week" }).waitFor();
  assert.equal(await page.getByText("Quarterly planning").count(), 0, "this week's events are not on next week");

  // Carrying a task: its slip follows the hand and names the day under it, that day alone is
  // marked, Escape lets go, and a drop is answered in the day.
  const lift = async () => {
    await row("Reply to Kiran").scrollIntoViewIfNeeded();
    const from = await row("Reply to Kiran").boundingBox();
    await page.mouse.move(from.x + from.width / 2, from.y + from.height / 2);
    await page.mouse.down();
    await page.mouse.move(from.x + from.width / 2 + 12, from.y + from.height / 2);
  };
  const slip = page.locator(".carry-ghost");
  const target = page.locator("[data-drop-day].is-drop-target");
  await lift();
  await slip.getByText("Reply to Kiran").waitFor();
  assert.equal(await inbox.locator("li.is-carried").count(), 1, "the row in the hand is marked");
  assert.equal(await page.locator("[data-drop-day].is-droppable").count(), 7, "every day of next week can take it");
  await page.keyboard.press("Escape");
  await slip.waitFor({ state: "detached" });
  await page.mouse.up();
  assert.equal(await page.locator(".is-carried, .is-droppable").count(), 0, "letting go leaves no mark");
  await lift();
  const day = page.locator("[data-drop-day]").first();
  // Held near an edge the page scrolls itself, so the day is followed to where it comes to rest.
  for (let i = 0; i < 100 && (await target.count()) === 0; i++) {
    const box = await day.boundingBox();
    await page.mouse.move(box.x + box.width / 2, Math.min(Math.max(box.y + 30, 60), 860) + (i % 2));
    await page.waitForTimeout(50);
  }
  assert.equal(await target.count(), 1, "one day is under the hand");
  assert.equal(await target.getAttribute("data-drop-day"), await day.getAttribute("data-drop-day"));
  await slip.getByText(/^Pencil it in on/).waitFor();
  const [hand, held] = [await day.boundingBox(), await slip.boundingBox()];
  assert.ok(Math.abs(held.x - (hand.x + hand.width / 2)) < 60, "the slip is beside the hand");
  await page.mouse.up();
  await day.locator(".drop-answer").getByText(/Pencilled in|did not fit/).waitFor();
  await slip.waitFor({ state: "detached" });
  await page.getByRole("button", { name: /^(Discard|Dismiss)$/ }).first().click();
  await page.getByRole("button", { name: "This week" }).click();
  await page.getByRole("heading", { name: "This week" }).waitFor();

  // N opens the jot card from anywhere.
  await page.keyboard.press("n");
  await page.getByRole("dialog", { name: "Jot down" }).getByRole("textbox").waitFor();
  await page.keyboard.press("Escape");

  // The other pages open without complaint.
  for (const [path, heading] of [["/today", "Today"], ["/projects", "Projects"], ["/settings", "Settings"]]) {
    await page.goto(base + path, { waitUntil: "networkidle" });
    await page.getByRole("heading", { name: heading, level: 1 }).waitFor();
  }
  await page.locator("li", { hasText: "Drive" }).getByRole("button", { name: "Connect" }).click(); // Drive
  await page.getByText(/A readable copy/).waitFor();
  await page.context().close();

  // ── a phone ─────────────────────────────────────────────────────────────
  const phone = await open(phoneOptions);
  await phone.getByRole("heading", { name: "This week" }).waitFor();
  await phone.getByRole("button", { name: "Jot down a task" }).tap();
  const jot = phone.getByRole("dialog", { name: "Jot down" }).getByRole("textbox");
  await jot.fill("Buy stamps");
  await jot.press("Enter");
  await phone.keyboard.press("Escape");
  await phone.locator("#inbox li", { hasText: "Buy stamps" }).waitFor();
  const overflow = await phone.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
  assert.equal(overflow, 0, "a phone page never scrolls sideways");

  // The notes sheet: a finger with the pen in hand scrolls and draws nothing; a stylus
  // draws; a finger draws once a drawing tool is picked up; the eraser rubs a stroke out.
  await phone.goto(base + "/today", { waitUntil: "networkidle" });
  const sketch = phone.locator("svg.sketch");
  await sketch.scrollIntoViewIfNeeded();
  const stroke = (pointerType) =>
    sketch.evaluate((el, type) => {
      const box = el.getBoundingClientRect();
      const fire = (name, x, y) =>
        el.dispatchEvent(new PointerEvent(name, { bubbles: true, pointerId: 7, pointerType: type, button: 0, clientX: box.left + x, clientY: box.top + y }));
      fire("pointerdown", 40, 40);
      for (let i = 1; i <= 8; i++) fire("pointermove", 40 + i * 12, 40 + i * 4);
      fire("pointerup", 136, 72);
    }, pointerType);
  const strokes = () => sketch.locator("path.stroke").count();
  await stroke("touch");
  assert.equal(await strokes(), 0, "a finger with the pen in hand does not draw");
  await stroke("pen");
  assert.equal(await strokes(), 1, "a stylus draws with the pen in hand");
  await phone.getByRole("button", { name: /in hand/ }).click();
  await phone.getByRole("button", { name: /^Pencil/ }).click();
  await stroke("touch");
  assert.equal(await strokes(), 2, "a finger draws with the pencil in hand");
  await phone.getByRole("button", { name: /in hand/ }).click();
  await phone.getByRole("button", { name: /^Eraser/ }).click();
  await stroke("touch");
  assert.equal(await strokes(), 0, "the eraser rubs out the strokes it crosses");
  await phone.context().close();

  // ── a second device ─────────────────────────────────────────────────────
  // What it writes arrives with this one's next edit, once the reader rests.
  await fetch(`${api}/v1/fixture/reset`, { method: "POST" });
  const desk = await open({ viewport: { width: 1280, height: 800 } });
  await desk.clock.install();
  await desk.clock.fastForward(60_000); // the pages were last read a minute ago
  await fetch(`${api}/v1/tasks`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ id: "elsewhere1", boardId: "b1", columnId: null, title: "Written on the other device", rank: 0 }),
  });
  const landed = desk.waitForResponse((r) => r.request().method() === "PATCH");
  await desk.getByRole("checkbox", { name: "Renew the domain, done" }).click();
  await landed;
  const far = desk.locator("#inbox li", { hasText: "Written on the other device" });
  assert.equal(await far.count(), 0, "the edit itself reads only its own pages");
  await desk.clock.runFor(5_000);
  await far.waitFor();
  await desk.locator("#inbox li.is-done", { hasText: "Renew the domain" }).waitFor();
  await desk.context().close();

  // ── a shortcut or a share from another app lands on the jot card ───────
  const shared = await open({ viewport: { width: 1280, height: 800 } }, "/?jot=1&text=Read%20the%20brief");
  assert.equal(await shared.getByRole("dialog", { name: "Jot down" }).getByRole("textbox").inputValue(), "Read the brief");
  await shared.context().close();

  // ── a device whose clock is an hour ahead reads the calendar once, not for ever ──
  const ahead = await browser.newContext({ viewport: { width: 1280, height: 800 } });
  await ahead.addInitScript(() => {
    localStorage.setItem("dailybrief.workspaceId", "w1");
    const now = Date.now;
    Date.now = () => now() + 3_600_000;
  });
  const early = await ahead.newPage();
  let calendarReads = 0;
  early.on("request", (r) => {
    if (r.method() === "POST" && r.url().endsWith("/v1/reconcile")) calendarReads += 1;
  });
  await early.goto(base + "/", { waitUntil: "load" });
  await early.locator("#inbox li").first().waitFor();
  await early.waitForTimeout(2_000);
  assert.equal(calendarReads, 1, "one calendar read on opening");
  await ahead.close();

  // ── signed out: the cover, and the pages anyone may read ───────────────
  const cover = await open({ viewport: { width: 1280, height: 800 } }, "/", false);
  await cover.getByRole("button", { name: "Start the journey" }).waitFor();
  for (const [path, heading] of [["/privacy", "Privacy"], ["/terms", "Terms"]]) {
    await cover.goto(base + path, { waitUntil: "networkidle" });
    await cover.getByRole("heading", { name: heading, level: 1 }).waitFor();
  }
  const manifest = await (await cover.request.get(base + "/manifest.webmanifest")).json();
  assert.equal(manifest.display, "standalone");
  assert.ok(manifest.icons.some((i) => i.purpose === "maskable"), "the manifest carries a maskable icon");
  await cover.context().close();

  assert.deepEqual(problems, [], "the browser console stayed clean");
  console.log(`notebook (${engineName}): OK — jot, tick, highlight, rub out, pencil, card, phone, second device, share, cover`);
} finally {
  await browser.close();
}
