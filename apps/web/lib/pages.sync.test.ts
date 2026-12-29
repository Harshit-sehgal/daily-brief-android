/*
 * Reading back only what an edit changed is right only while the map from edits to pages
 * is complete. These tests check the map against a small model of the server, then drive
 * the real keeper through long runs of random edits on a bad line, beside a second device,
 * and compare the screen with a fresh read of everything.
 *
 * The model follows services/server: `Notebook.editTask`, `insertTask` and the read routes in
 * `Routes.kt`, and `Today.kt`. When a route there starts writing or reading another
 * column, change it here too; the first test then says which page the map is missing.
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { CATCH_UP_EVERY_MS, EVERY_PAGE, pageKeeper, pagesAfterEdit, settleTask, writeOn, type PageName, type Pages } from "./pages";
import type { Task, TaskPatch } from "./types";

const MIN = 60_000;
const DAY = 24 * 60 * MIN;
const NOW = Date.UTC(2026, 9, 7, 12);

interface Row {
  id: string; project: string; title: string; notes: string | null; rank: number; due: number | null; effort: number | null;
  progress: number; priority: string; completed: number | null; archived: number | null; created: number;
}

function modelServer() {
  let made = 0;
  const projects = [{ id: "p1", name: "My Plan" }, { id: "p2", name: "Atlas" }];
  const tasks: Row[] = [];
  const blocks: Array<{ id: string; project: string; task: string; start: number; end: number }> = [];
  const events = [{ id: "e1", title: "Stand-up", start: NOW - 60 * MIN, end: NOW + 30 * MIN }];
  let settings = 480;
  let syncedAt = NOW;

  const wire = (t: Row): Task => ({
    id: t.id, boardId: t.project, columnId: null, parentId: null, title: t.title, notes: t.notes, rank: t.rank, dueAt: t.due,
    effortMinutes: t.effort, progress: t.progress, priority: t.priority, completedAt: t.completed, archivedAt: t.archived,
  });
  const live = () => tasks.filter((t) => t.archived === null);

  const reads: Record<PageName, () => unknown> = {
    projects: () => projects,
    // ORDER BY rank, created_at
    tasks: () => [...live()].sort((a, b) => a.rank - b.rank || a.created - b.created).map(wire),
    // The day's blocks take their name from the task, archived or not.
    today: () => {
      const from = Date.now() - (Date.now() % DAY);
      const mine = blocks.filter((b) => b.start < from + DAY && b.end > from).map((b) => ({ ...b, title: tasks.find((t) => t.id === b.task)?.title }));
      const all = [...events, ...mine];
      return {
        events, blocks: mine,
        conflicts: all.flatMap((a, i) => all.slice(i + 1).filter((b) => a.start < b.end && b.start < a.end).map((b) => [a.title, b.title])),
        busy: all.reduce((sum, x) => sum + x.end - x.start, 0),
      };
    },
    // PortfolioRollup: "open" is progress under 100, not completed_at.
    portfolio: () =>
      projects.map((p) => {
        const mine = live().filter((t) => t.project === p.id);
        const open = mine.filter((t) => t.progress < 100);
        const ids = new Set(mine.map((t) => t.id));
        return {
          name: p.name, open: open.length, done: mine.length - open.length,
          effort: open.reduce((sum, t) => sum + (t.effort ?? 0), 0),
          scheduled: blocks.filter((b) => open.some((t) => t.id === b.task)).reduce((sum, b) => sum + b.end - b.start, 0),
          overdue: open.filter((t) => t.due !== null && t.due < Date.now()).length,
          unestimated: open.filter((t) => t.effort === null).length,
          week: blocks.filter((b) => ids.has(b.task)),
        };
      }),
    planBlocks: () => [...blocks].sort((a, b) => a.start - b.start || a.id.localeCompare(b.id)),
    schedule: () => ({ settings }),
    events: () => events,
    connections: () => ({ syncedAt }),
    baselines: () => [],
    billing: () => ({ projects: projects.length }),
  };

  const server = {
    tasks,
    blocks,
    read: (page: PageName) => structuredClone(reads[page]()),
    everything: () => Object.fromEntries(EVERY_PAGE.map((p) => [p, server.read(p)])) as Record<PageName, unknown>,
    insert(id: string, project: string, title: string, extra: Partial<Row> = {}) {
      const again = tasks.find((t) => t.id === id && t.project === project);
      if (again) again.title = title; // ON CONFLICT DO UPDATE
      else tasks.push({ id, project, title, notes: null, rank: 0, due: null, effort: null, progress: 0, priority: "normal", completed: null, archived: null, created: ++made, ...extra });
    },
    patch(id: string, patch: TaskPatch): Task {
      const t = tasks.find((x) => x.id === id);
      if (!t) throw new Error("no such task");
      const now = Date.now();
      if (patch.title !== undefined) t.title = patch.title;
      if (patch.effortMinutes !== undefined) t.effort = patch.effortMinutes;
      if (patch.dueAt !== undefined) t.due = patch.dueAt;
      if (patch.priority !== undefined) t.priority = patch.priority;
      if (patch.completed !== undefined) t.completed = patch.completed ? now : null;
      if (patch.archived !== undefined) t.archived = patch.archived ? now : null;
      if (patch.completed || patch.archived) {
        for (let i = blocks.length - 1; i >= 0; i--) if (blocks[i].task === id && blocks[i].start >= now) blocks.splice(i, 1);
      }
      // The answer reads back ten columns; the rest are the wire type's defaults.
      return structuredClone({ ...wire(t), notes: null, progress: 0 });
    },
    place(task: string, start: number) {
      const t = tasks.find((x) => x.id === task)!;
      blocks.push({ id: `b${++made}`, project: t.project, task, start, end: start + 30 * MIN });
    },
    /** What another device, or the calendar's own sync, can do meanwhile. */
    elsewhere(pick: (n: number) => number) {
      const t = tasks[pick(tasks.length)];
      [
        () => server.insert(`far${++made}`, "p2", "Written elsewhere"),
        () => server.patch(t.id, { title: `Elsewhere ${++made}` }),
        () => server.patch(t.id, { completed: t.completed === null }),
        () => server.place(t.id, NOW + pick(48) * 60 * MIN),
        () => projects.push({ id: `p${++made}`, name: `Project ${made}` }),
        () => { events.push({ id: `e${++made}`, title: "Dentist", start: NOW + pick(48) * 60 * MIN, end: NOW + 50 * 60 * MIN }); syncedAt = Date.now(); },
        () => { settings += 30; },
      ][pick(7)]();
    },
  };
  for (let i = 0; i < 12; i++) {
    server.insert(`t${i}`, i % 3 ? "p1" : "p2", `Task ${i}`, { effort: i % 4 ? 30 : null, notes: i % 2 ? "Bring the folder" : null, rank: i % 3, progress: i === 5 ? 100 : i });
    if (i % 2) server.place(`t${i}`, NOW + (i - 3) * 60 * MIN);
  }
  return server;
}

beforeEach(() => void vi.useFakeTimers({ now: NOW }));
afterEach(() => void vi.useRealTimers());

const PATCHES: Record<string, TaskPatch> = {
  title: { title: "Reworded" },
  effort: { effortMinutes: 95 },
  "effort cleared": { effortMinutes: null },
  "due date": { dueAt: NOW - DAY },
  highlight: { priority: "high" },
  tick: { completed: true },
  untick: { completed: false },
  erase: { archived: true },
  "write back": { archived: false },
  everything: { title: "All", effortMinutes: 5, dueAt: NOW - 1, priority: "high", completed: true },
};

describe("the map from an edit to the pages it changes", () => {
  for (const [name, patch] of Object.entries(PATCHES)) {
    it(`names every page that "${name}" can change`, () => {
      // Every task, fresh and after each other edit: with and without blocks behind and ahead.
      for (const earlier of [null, ...Object.values(PATCHES)]) {
        for (let i = 0; i < 12; i++) {
          const server = modelServer();
          if (earlier) server.patch(`t${i}`, earlier);
          const before = server.everything();
          server.patch(`t${i}`, patch);
          const after = server.everything();
          const changed = EVERY_PAGE.filter((p) => JSON.stringify(before[p]) !== JSON.stringify(after[p]));
          // `tasks` is settled on the server's answer instead. Writing a task back is the one
          // edit that cannot be, and the planner reads everything after it.
          const covered = "archived" in patch && !patch.archived ? EVERY_PAGE : [...pagesAfterEdit(patch), "tasks"];
          expect(changed.filter((p) => !covered.includes(p))).toEqual([]);
        }
      }
    });
  }
});

/** A page as the planner keeps it, over a line that is slow, reorders, and loses things. */
function deviceOn(server: ReturnType<typeof modelServer>, rnd: () => number, { loss = 0, catchesUp = true }) {
  const pick = (n: number) => Math.floor(rnd() * n);
  const screen: Partial<Pages> = {};
  let requests = 0;
  let lost = 0;
  const wait = () => new Promise<void>((done) => setTimeout(done, 20 + pick(1500)));
  async function call<T>(run: () => T, drops = loss): Promise<T> {
    requests += 1;
    await wait();
    if (rnd() < drops / 2) throw (lost++, new Error("the request was lost"));
    const answer = run();
    await wait();
    if (rnd() < drops / 2) throw (lost++, new Error("the answer was lost"));
    return answer;
  }
  const keeper = pageKeeper({
    fetchPage: (name) => call(() => server.read(name) as never),
    patchTask: (id, patch) => call(() => server.patch(id, patch)),
    show: (pages) => void Object.assign(screen, pages),
    settle: (stored) => (screen.tasks = settleTask(screen.tasks!, stored)),
    unsent: () => !catchesUp,
  });
  let jots = 0;
  return {
    screen,
    keeper,
    pick,
    counts: () => ({ requests, lost }),
    async edit(id: string, patch: TaskPatch) {
      const before = screen.tasks!;
      screen.tasks = writeOn(before, id, patch, Date.now());
      await keeper.edit(id, patch).catch(() => (screen.tasks = before));
    },
    async jot() {
      const id = `jot${++jots}`;
      screen.tasks = [{ id, boardId: "p1", title: id, rank: 0 }, ...screen.tasks!];
      // A jot the line loses goes to the outbox, which has its own tests; here it is sent until it lands.
      await keeper.jot(call(() => server.insert(id, "p1", id), 0).then(() => true));
    },
  };
}

/** The same run every time for one seed. */
const dice = (seed: number) => () => (seed = (seed * 48271) % 2147483647) / 2147483647;

async function run(seed: number, { loss = 0, others = false, catchesUp = true, edits = 60 } = {}) {
  const server = modelServer();
  const device = deviceOn(server, dice(seed), { loss, catchesUp });
  while (device.screen.tasks === undefined) {
    void device.keeper.read(EVERY_PAGE).catch(() => {});
    await vi.advanceTimersByTimeAsync(5_000);
  }
  for (let i = 0; i < edits; i++) {
    const { pick, screen } = device;
    const t = screen.tasks![pick(screen.tasks!.length)];
    const patch: TaskPatch = [
      { completed: !t.completedAt }, { priority: t.priority === "high" ? "normal" : "high" } as TaskPatch, { archived: true },
      { effortMinutes: [15, 45, null][pick(3)] }, { title: `Renamed ${i}` }, { dueAt: [NOW - DAY, NOW + 9 * DAY, null][pick(3)] },
    ][pick(6)];
    // A jot is never erased here before it has landed: the planner makes that edit wait.
    const landed = server.tasks.some((x) => x.id === t.id);
    if (pick(6) === 0 || !landed || screen.tasks!.length < 5) void device.jot();
    else void device.edit(t.id, patch);
    if (others && pick(3) === 0) server.elsewhere(pick);
    // Often quicker than the line, sometimes a rest.
    await vi.advanceTimersByTimeAsync([0, 40, 400, 4_000, 20_000][pick(5)]);
  }
  return { server, device };
}

const SEEDS = Array.from({ length: 60 }, (_, i) => 1 + i * 7919);

describe("the screen after random edits, against a fresh read of everything", () => {
  it("is right from the edits' own reads alone, without the read of the rest", async () => {
    for (const seed of SEEDS) {
      const { server, device } = await run(seed, { catchesUp: false });
      await vi.advanceTimersByTimeAsync(20_000);
      expect(device.screen, `seed ${seed}`).toEqual(server.everything());
    }
  });

  it("is right within a minute with another device writing too", async () => {
    for (const seed of SEEDS) {
      const { server, device } = await run(seed, { others: true });
      void device.edit(device.screen.tasks![0].id, { priority: "high" });
      await vi.advanceTimersByTimeAsync(CATCH_UP_EVERY_MS + 5_000);
      expect(device.screen, `seed ${seed}`).toEqual(server.everything());
    }
  });

  it("recovers from lost requests and lost answers at the next good edit", async () => {
    let lost = 0;
    for (const seed of SEEDS) {
      const { server, device } = await run(seed, { others: true, loss: 0.15 });
      lost += device.counts().lost;
      // The line may drop the last reads as well; the next edits ask again.
      for (let i = 0; i < 40 && JSON.stringify(device.screen) !== JSON.stringify(server.everything()); i++) {
        void device.edit(device.screen.tasks![0].id, { priority: "high" });
        await vi.advanceTimersByTimeAsync(CATCH_UP_EVERY_MS + 5_000);
      }
      expect(device.screen, `seed ${seed}`).toEqual(server.everything());
    }
    expect(lost).toBeGreaterThan(SEEDS.length); // the line really was bad
  });
});
