import { describe, expect, it } from "vitest";
import { EVERY_PAGE, PAGES_AFTER_JOT, WHOLE_READ_EVERY_MS, pageReader, pagesAfterEdit, settleTask, type PageName } from "./pages";
import type { Task } from "./types";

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

describe("reading pages back", () => {
  /** A reader whose answers are handed over by the test, in whatever order it likes. */
  function harness() {
    let now = 0;
    const asked: PageName[] = [];
    const waiting: Array<{ name: PageName; ok: (v: never) => void; fail: (e: Error) => void }> = [];
    const reader = pageReader(
      (name) =>
        new Promise((ok, fail) => {
          asked.push(name);
          waiting.push({ name, ok: ok as (v: never) => void, fail });
        }),
      () => now,
    );
    return {
      reader,
      later: (ms: number) => (now += ms),
      take: () => ({ asked: asked.splice(0), calls: waiting.splice(0) }),
      async opened() {
        const read = reader.read(EVERY_PAGE);
        this.take().calls.forEach((w) => w.ok(w.name as never));
        await read;
      },
    };
  }

  it("asks for nothing but the pages an edit can change", async () => {
    const h = harness();
    await h.opened();
    void h.reader.read(PAGES_AFTER_JOT);
    expect(h.take().asked).toEqual([...PAGES_AFTER_JOT]);
  });

  it("finishes a read that an edit overtook", async () => {
    const h = harness();
    const opening = h.reader.read(EVERY_PAGE);
    const first = h.take();
    const afterEdit = h.reader.read([]);
    const second = h.take();
    expect(second.asked).toEqual(EVERY_PAGE); // the overtaken pages are still owed
    first.calls.forEach((w) => w.ok("before the edit" as never));
    expect(await opening).toBeNull(); // and the older answer never reaches the page
    second.calls.forEach((w) => w.ok("after the edit" as never));
    expect((await afterEdit)?.tasks).toBe("after the edit");
  });

  it("asks again for a page whose read failed, or that was left in doubt", async () => {
    const h = harness();
    await h.opened();
    const lost = h.reader.read(["planBlocks"]);
    h.take().calls[0].fail(new Error("offline"));
    await expect(lost).rejects.toThrow("offline");
    h.reader.owe(["tasks"]);
    void h.reader.read(["portfolio"]);
    expect(h.take().asked.sort()).toEqual(["planBlocks", "portfolio", "tasks"]);
  });

  it("still owes a page put in doubt while it was being read", async () => {
    const h = harness();
    await h.opened();
    const reading = h.reader.read(["tasks"]);
    h.reader.owe(["tasks"]);
    h.take().calls.forEach((w) => w.ok("read" as never));
    await reading;
    void h.reader.read([]);
    expect(h.take().asked).toEqual(["tasks"]);
  });

  it("reads the whole notebook again when it has not for a while", async () => {
    const h = harness();
    await h.opened();
    h.later(WHOLE_READ_EVERY_MS + 1);
    void h.reader.read([]);
    expect(h.take().asked).toEqual(EVERY_PAGE);
  });
});
