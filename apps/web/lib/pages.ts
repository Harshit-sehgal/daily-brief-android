/*
 * Which of the notebook's pages to read back after a change, and how one task's answer
 * joins them.
 *
 * Every edit used to read all ten pages again. On a large notebook that is megabytes for
 * one tick, though the server's own routes show that an edit to a task writes the task
 * and, when it leaves the plan, its blocks — nothing else. So an edit now reads back at
 * once only what it can have changed, and the rest when the reader rests. The server stays
 * the authority: the task itself is taken from the server's answer to the edit, never from
 * what the page guessed.
 */

import type { Snapshot } from "./offline";
import type { BaselineSnapshot, BillingResponse, Task, TaskPatch } from "./types";

export interface Pages extends Snapshot {
  baselines: BaselineSnapshot[] | null;
  billing: BillingResponse | null;
}

export type PageName = keyof Pages;

export const EVERY_PAGE: readonly PageName[] = [
  "projects", "today", "portfolio", "planBlocks", "tasks", "schedule", "events", "connections", "baselines", "billing",
];

/** A new task is a new line in the task list and in its project's counts. The list is read
 *  back whole because the server decides where the line goes. */
export const PAGES_AFTER_JOT: readonly PageName[] = ["tasks", "portfolio"];

/**
 * The pages, besides the task itself, that `PATCH /v1/tasks/{id}` can change. It updates
 * that one row of `tasks` and, for finished or erased work, deletes its `scheduled_blocks`.
 */
export function pagesAfterEdit(patch: TaskPatch): PageName[] {
  const pages = new Set<PageName>();
  if ("title" in patch) pages.add("today"); // names the day's blocks
  if ("effortMinutes" in patch || "dueAt" in patch) pages.add("portfolio"); // sums effort, counts overdue
  if ("completed" in patch || "archived" in patch) (["planBlocks", "portfolio", "today"] as const).forEach((p) => pages.add(p));
  return [...pages];
}

/**
 * The task list with one task as the server now holds it. Only the columns the PATCH route
 * reads back are taken: it answers with a whole task, but the rest of that task (notes,
 * parent, progress…) are the wire type's defaults, not what is stored.
 */
export function settleTask(list: Task[], stored: Task): Task[] {
  if (stored.archivedAt) return list.filter((t) => t.id !== stored.id);
  return list.map((t) =>
    t.id !== stored.id
      ? t
      : {
          ...t,
          title: stored.title,
          effortMinutes: stored.effortMinutes ?? null,
          dueAt: stored.dueAt ?? null,
          priority: stored.priority ?? "normal",
          completedAt: stored.completedAt ?? null,
        },
  );
}

/** The task list with an edit written on it, before the server has heard of it. */
export function writeOn(list: Task[], taskId: string, patch: TaskPatch, now: number): Task[] {
  if (patch.archived) return list.filter((t) => t.id !== taskId);
  return list.map((t) =>
    t.id !== taskId
      ? t
      : {
          ...t,
          ...("title" in patch ? { title: patch.title! } : {}),
          ...("effortMinutes" in patch ? { effortMinutes: patch.effortMinutes } : {}),
          ...("dueAt" in patch ? { dueAt: patch.dueAt } : {}),
          ...("priority" in patch ? { priority: patch.priority } : {}),
          ...("completed" in patch ? { completedAt: patch.completed ? now : null } : {}),
        },
  );
}

/** How long the reader rests before the rest of the notebook is read back after an edit. */
export const CATCH_UP_AFTER_MS = 5_000;

/** The rest of the notebook is read back at most this often, and an edit never waits longer for it. */
export const CATCH_UP_EVERY_MS = 60_000;

interface Desk {
  fetchPage<K extends PageName>(name: K): Promise<Pages[K]>;
  patchTask(taskId: string, patch: TaskPatch): Promise<Task>;
  /** Puts pages on the screen. `held` is every page as the server last gave it. */
  show(pages: Partial<Pages>, held: Partial<Pages>): void;
  /** Puts one task on the screen as the server now holds it. */
  settle(stored: Task): void;
  /** True while jots wait on this device: a list read now would leave them off the page. */
  unsent(): boolean;
}

/**
 * Keeps the notebook's pages in step with the server.
 *
 * Reads can overlap and answer out of order, so only the newest answers: an older one may
 * carry the notebook as it was before an edit. A page asked for by a read that was
 * overtaken, or that failed, stays owed, and the next read asks for it too.
 *
 * An edit reads back at once only what it can have changed. The other pages follow when
 * the reader rests, so another device's writing still arrives with an edit, as it did when
 * every edit read everything, but once for a burst of edits rather than once for each.
 */
export function pageKeeper(desk: Desk) {
  // Each debt is numbered, so an answer settles only the debt it was asked for: a page put
  // in doubt while it was being read is still owed afterwards.
  const owed = new Map<PageName, number>();
  let debts = 0;
  // Reads and writes in the order they began. A read answers only while it is the latest.
  let turn = 0;
  let written = 0;
  const seen = new Map<PageName, { turn: number; at: number }>();
  let held: Partial<Pages> = {};
  // Edits on their way to the server, by task: how many, and whether they overlapped.
  const editing = new Map<string, { count: number; crossed: boolean }>();
  let jotting = 0;
  // The turn of the last read begun, until it is answered.
  let reading: number | null = null;
  let waitingSince: number | null = null;
  let caughtUpAt = 0;
  let heldBack = false;
  let timer: ReturnType<typeof setTimeout> | undefined;

  const owe = (names: readonly PageName[]) => names.forEach((n) => owed.set(n, ++debts));
  const wrote = () => {
    written = ++turn;
  };
  owe(EVERY_PAGE); // nothing has been read yet

  /** False when something newer has taken over. */
  function read(names: readonly PageName[]): Promise<boolean> {
    owe(names);
    return ask([...owed.keys()]);
  }

  async function ask(names: readonly PageName[]): Promise<boolean> {
    const mine = ++turn;
    const at = Date.now();
    const asked = names.map((n) => [n, owed.get(n)] as const);
    reading = mine;
    try {
      const answers = await Promise.all(names.map(async (n) => [n, await desk.fetchPage(n)] as const));
      if (mine !== turn) return false;
      for (const [n, debt] of asked) {
        if (owed.get(n) === debt) owed.delete(n);
        seen.set(n, { turn: mine, at });
      }
      const pages = Object.fromEntries(answers) as Partial<Pages>;
      held = { ...held, ...pages };
      desk.show(pages, held);
      return true;
    } finally {
      if (reading === mine) {
        reading = null;
        if (heldBack) catchUpSoon();
      }
    }
  }

  function catchUpSoon() {
    const now = Date.now();
    waitingSince ??= now;
    const oldest = Math.min(...EVERY_PAGE.map((n) => seen.get(n)?.at ?? 0));
    const rested = Math.min(now + CATCH_UP_AFTER_MS, waitingSince + CATCH_UP_EVERY_MS);
    heldBack = false;
    clearTimeout(timer);
    timer = setTimeout(catchUp, Math.max(rested, Math.max(oldest, caughtUpAt) + CATCH_UP_EVERY_MS) - now);
  }

  function catchUp() {
    if (editing.size > 0 || jotting > 0) return; // what is on its way asks again when it lands
    if (reading !== null && reading === turn) {
      // On a slow link an edit's own pages can take longer than the rest. Reading on top of
      // them would throw their answers away and fetch them twice.
      heldBack = true;
      return;
    }
    waitingSince = null;
    if (desk.unsent()) return; // and so do unsent jots, when the signal is back
    const behind = EVERY_PAGE.filter((n) => owed.has(n) || (seen.get(n)?.turn ?? 0) < written);
    if (behind.length === 0) return;
    caughtUpAt = Date.now();
    // Not owed: if an edit overtakes this read, that edit must not wait for the whole
    // notebook. The pages stay behind, and the next catching up asks for them.
    ask(behind).catch(() => {});
  }

  return {
    read,

    /** Call before writing anything but a task's edit or a jot. Even if its answer is lost,
     *  the next read asks for every page. */
    doubt() {
      owe(EVERY_PAGE);
    },

    /** Call when the screen has just been given pages read outside the keeper: a read begun
     *  before them must not replace them, and is begun again when the reader rests. */
    overtake() {
      wrote();
      owe(EVERY_PAGE);
      catchUpSoon();
    },

    /** Sends one task's edit, once `first` has landed. Rejects when the edit was not saved. */
    async edit(taskId: string, patch: TaskPatch, first?: Promise<void>): Promise<void> {
      const pages = pagesAfterEdit(patch);
      const flight = editing.get(taskId) ?? { count: 0, crossed: false };
      flight.count += 1;
      if (flight.count > 1) flight.crossed = true;
      editing.set(taskId, flight);
      wrote(); // a read already on its way would put the task back as it was
      let stored: Task;
      try {
        await first;
        stored = await desk.patchTask(taskId, patch);
      } catch (e) {
        // The signal can drop after the server saved the edit and before it said so.
        owe(["tasks", ...pages]);
        throw e;
      } finally {
        flight.count -= 1;
        if (flight.count === 0) editing.delete(taskId);
        wrote();
        catchUpSoon();
      }
      if (flight.crossed) {
        // Two edits to one task overlapped, so neither answer is sure to be the last word.
        pages.push("tasks");
      } else {
        if (held.tasks) held.tasks = settleTask(held.tasks, stored);
        desk.settle(stored);
      }
      // The edit is saved either way: a failed read-back is not a failed edit.
      await read(pages).catch(() => {});
    },

    /** Follows jots on their way to the server; `sent` says whether all of them arrived. */
    async jot(sent: Promise<boolean>): Promise<void> {
      jotting += 1;
      if (seen.size > 0) wrote(); // as above, but never at the cost of opening the notebook
      let all = false;
      try {
        all = await sent;
      } finally {
        jotting -= 1;
        if (all) wrote();
        catchUpSoon();
      }
      if (all) await read(PAGES_AFTER_JOT).catch(() => {});
    },

    /** Leaves the notebook: nothing on its way may write to the page any more. */
    stop() {
      clearTimeout(timer);
      heldBack = false;
      turn += 1;
    },
  };
}
