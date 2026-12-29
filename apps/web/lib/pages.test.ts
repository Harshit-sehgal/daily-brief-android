import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { CATCH_UP_AFTER_MS, CATCH_UP_EVERY_MS, EVERY_PAGE, pageKeeper, pagesAfterEdit, settleTask, type PageName, type Pages } from "./pages";
import type { Task, TaskPatch } from "./types";

const task = (id: string, extra: Partial<Task> = {}): Task => ({ id, boardId: "b1", title: id, rank: 0, priority: "normal", ...extra });

describe("what an edit reads back", () => {
  it("reads only what the server's PATCH route can have written", () => {
    expect(pagesAfterEdit({ priority: "high" })).toEqual([]);
    expect(pagesAfterEdit({ title: "Ring Asha" })).toEqual(["today"]);
    expect(pagesAfterEdit({ effortMinutes: 45 })).toEqual(["portfolio"]);
    expect(pagesAfterEdit({ dueAt: null })).toEqual(["portfolio"]);
    // Finished and erased work also leaves the plan ahead.
    expect(pagesAfterEdit({ completed: true })).toContain("planBlocks");
    expect(pagesAfterEdit({ archived: true })).toContain("planBlocks");
  });

  it("never needs the whole task list for one task", () => {
    expect(pagesAfterEdit({ title: "x", effortMinutes: 1, dueAt: 1, priority: "high", completed: true, archived: true })).not.toContain("tasks");
  });
});

describe("settling a task on the server's answer", () => {
  it("takes what the route reads back and keeps what it does not", () => {
    // The route answers with the wire type's defaults for columns it did not read.
    const held = [task("a", { notes: "Bring the folder", progress: 40, parentId: "p" }), task("b")];
    const stored = task("a", { title: "Ring Asha", completedAt: 5, notes: null, progress: 0, parentId: null });
    const next = settleTask(held, stored);
    expect(next[0]).toMatchObject({ title: "Ring Asha", completedAt: 5, notes: "Bring the folder", progress: 40, parentId: "p" });
    expect(next[1]).toBe(held[1]);
  });

  it("drops a task the server has erased", () => {
    expect(settleTask([task("a"), task("b")], task("a", { archivedAt: 9 })).map((t) => t.id)).toEqual(["b"]);
  });
});

describe("keeping the pages in step", () => {
  beforeEach(() => void vi.useFakeTimers());
  afterEach(() => void vi.useRealTimers());

  /** A keeper whose answers are handed over by the test, in whatever order it likes. */
  function harness() {
    const asked: PageName[] = [];
    const waiting: Array<{ name: PageName; ok: (v: never) => void; fail: (e: Error) => void }> = [];
    const patches: Array<{ ok: (t: Task) => void; fail: (e: Error) => void }> = [];
    const shown: Array<Partial<Pages>> = [];
    let unsent = false;
    const keeper = pageKeeper({
      fetchPage: (name) =>
        new Promise((ok, fail) => {
          asked.push(name);
          waiting.push({ name, ok: ok as (v: never) => void, fail });
        }),
      patchTask: () => new Promise((ok, fail) => patches.push({ ok, fail })),
      show: (pages) => shown.push(pages),
      settle: () => {},
      unsent: () => unsent,
    });
    const h = {
      keeper,
      shown,
      patches,
      queueJots: (on: boolean) => (unsent = on),
      take: () => ({ asked: asked.splice(0), calls: waiting.splice(0) }),
      answer: async (value: unknown = []) => {
        const { asked, calls } = h.take();
        calls.forEach((w) => w.ok(value as never));
        await vi.advanceTimersByTimeAsync(0);
        return asked.sort();
      },
      pass: (ms: number) => vi.advanceTimersByTimeAsync(ms),
      /** Opened long enough ago that the whole notebook may be read again. */
      async opened() {
        const read = keeper.read(EVERY_PAGE);
        await h.answer();
        await read;
        await h.pass(CATCH_UP_EVERY_MS);
      },
      async edited(patch: TaskPatch, id = "a") {
        const edit = keeper.edit(id, patch);
        await h.pass(0);
        patches.shift()!.ok(task(id));
        await h.pass(0);
        const read = await h.answer();
        await edit;
        return read;
      },
    };
    return h;
  }
  const but = (...names: PageName[]) => EVERY_PAGE.filter((n) => !names.includes(n)).sort();

  it("reads an edit's own pages at once and only the others when the reader rests", async () => {
    const h = harness();
    await h.opened();
    expect(await h.edited({ completed: true })).toEqual(["planBlocks", "portfolio", "today"]);
    await h.pass(CATCH_UP_AFTER_MS - 1);
    expect(h.take().asked).toEqual([]);
    await h.pass(1);
    // No page is read twice, so one edit on its own never costs more than reading everything.
    expect(await h.answer()).toEqual(but("planBlocks", "portfolio", "today"));
    await h.pass(10 * CATCH_UP_EVERY_MS);
    expect(h.take().asked).toEqual([]);
  });

  it("reads the rest once for a burst, and does not wait for ever for a rest", async () => {
    const h = harness();
    await h.opened();
    let rest = 0;
    for (let i = 0; i < 40; i++) {
      await h.edited({ priority: "high" });
      await h.pass(3_000);
      if ((await h.answer()).length > 0) rest += 1;
    }
    expect(rest).toBe(2); // two minutes of writing without a pause
  });

  it("does not read the rest again within a minute, but does not forget it", async () => {
    const h = harness();
    const read = h.keeper.read(EVERY_PAGE);
    await h.answer();
    await read;
    await h.pass(10_000);
    await h.edited({ priority: "high" });
    await h.pass(CATCH_UP_EVERY_MS - 10_001);
    expect(h.take().asked).toEqual([]);
    await h.pass(1);
    expect(h.take().asked.sort()).toEqual(but());
  });

  it("lets an edit's own pages finish on a slow link before reading the rest", async () => {
    const h = harness();
    await h.opened();
    const edit = h.keeper.edit("a", { completed: true });
    await h.pass(0);
    h.patches.shift()!.ok(task("a"));
    await h.pass(3 * CATCH_UP_AFTER_MS); // still downloading long after the reader came to rest
    const before = h.shown.length;
    expect(await h.answer()).toEqual(["planBlocks", "portfolio", "today"]);
    await edit;
    expect(h.shown.length).toBe(before + 1);
    await h.pass(CATCH_UP_AFTER_MS);
    expect(await h.answer()).toEqual(but("planBlocks", "portfolio", "today"));
  });

  it("does not make an edit wait for the rest it interrupted, nor start the rest over at once", async () => {
    const h = harness();
    await h.opened();
    await h.edited({ priority: "high" });
    await h.pass(CATCH_UP_AFTER_MS);
    expect(h.take().asked.sort()).toEqual(but()); // on its way when the next edit comes
    expect(await h.edited({ completed: true })).toEqual(["planBlocks", "portfolio", "today"]);
    await h.pass(CATCH_UP_EVERY_MS - CATCH_UP_AFTER_MS);
    expect(h.take().asked).toEqual([]);
    await h.pass(CATCH_UP_AFTER_MS);
    expect(await h.answer()).toEqual(but("planBlocks", "portfolio", "today"));
  });

  it("never lets a read begun before an edit put the task back", async () => {
    const h = harness();
    await h.opened();
    const opening = h.keeper.read(EVERY_PAGE);
    const before = h.shown.length;
    void h.keeper.edit("a", { completed: true });
    h.take().calls.forEach((w) => w.ok("before the edit" as never));
    expect(await opening).toBe(false);
    expect(h.shown.length).toBe(before);
    await h.pass(0);
    h.patches.shift()!.ok(task("a"));
    await h.pass(0);
    expect(await h.answer("after the edit")).toEqual(but()); // the overtaken pages are still owed
    expect(h.shown.at(-1)?.tasks).toBe("after the edit");
  });

  it("holds the rest back while an edit is on its way or a jot waits on the device", async () => {
    const h = harness();
    await h.opened();
    await h.edited({ priority: "high" });
    void h.keeper.edit("a", { completed: true });
    await h.pass(3 * CATCH_UP_EVERY_MS);
    expect(h.take().asked).toEqual([]);
    h.queueJots(true);
    h.patches.shift()!.ok(task("a"));
    await h.pass(0);
    await h.answer();
    await h.pass(3 * CATCH_UP_EVERY_MS);
    expect(h.take().asked).toEqual([]);
    h.queueJots(false);
    await h.edited({ priority: "normal" });
    await h.pass(CATCH_UP_AFTER_MS);
    expect(h.take().asked.length).toBeGreaterThan(0);
  });

  it("asks again for a page whose read failed, and for an edit whose answer was lost", async () => {
    const h = harness();
    await h.opened();
    const edit = h.keeper.edit("a", { effortMinutes: 30 });
    await h.pass(0);
    h.patches.shift()!.ok(task("a"));
    await h.pass(0);
    h.take().calls[0].fail(new Error("offline")); // portfolio
    await edit;
    const lost = h.keeper.edit("b", { title: "x" });
    await h.pass(0);
    h.patches.shift()!.fail(new Error("offline"));
    await expect(lost).rejects.toThrow("offline");
    expect(await h.edited({ priority: "high" })).toEqual(["portfolio", "tasks", "today"]);
  });

  it("still owes a page put in doubt while it was being read", async () => {
    const h = harness();
    await h.opened();
    const reading = h.keeper.read(["tasks"]);
    h.keeper.doubt();
    await h.answer();
    await reading;
    void h.keeper.read([]);
    expect(h.take().asked.sort()).toEqual(but());
  });

  it("opens the notebook even when a jot is written first", async () => {
    const h = harness();
    const opening = h.keeper.read(EVERY_PAGE);
    void h.keeper.jot(Promise.resolve(false)); // no signal: the jot stays on the device
    await h.answer();
    expect(await opening).toBe(true);
  });

  it("writes nothing to the page once it is left", async () => {
    const h = harness();
    await h.opened();
    await h.edited({ priority: "high" });
    const reading = h.keeper.read(["tasks"]);
    const before = h.shown.length;
    h.keeper.stop();
    await h.answer();
    expect(await reading).toBe(false);
    await h.pass(3 * CATCH_UP_EVERY_MS);
    expect(h.take().asked).toEqual([]);
    expect(h.shown.length).toBe(before);
  });
});
