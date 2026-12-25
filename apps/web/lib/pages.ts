/*
 * Which of the notebook's pages to read back after a change, and how one task's answer
 * joins them.
 *
 * Every edit used to read all ten pages again. On a large notebook that is megabytes for
 * one tick, though the server's own routes show that an edit to a task writes the task
 * and, when it leaves the plan, its blocks — nothing else. So an edit now reads back only
 * what it can have changed. The server stays the authority: the task itself is taken from
 * the server's answer to the edit, never from what the page guessed.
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

/** After this long, an edit reads the whole notebook back, as every edit once did: a
 *  notebook left open and never looked away from still picks up another device's writing. */
export const WHOLE_READ_EVERY_MS = 5 * 60_000;

/**
 * Reads pages so that overlapping reads cannot undo each other. Only the newest read
 * answers: an older one may carry the notebook as it was before an edit. A page asked for
 * by a read that was overtaken, or that failed, stays owed, and the next read asks for it
 * too — so an edit made while the notebook is still opening finishes opening it.
 */
export function pageReader(fetchPage: <K extends PageName>(name: K) => Promise<Pages[K]>, clock: () => number = Date.now) {
  // Each debt is numbered, so an answer settles only the debt it was asked for: a page put
  // in doubt while it was being read is still owed afterwards.
  const owed = new Map<PageName, number>();
  let debts = 0;
  let newest = 0;
  let wholeAt = -Infinity;
  const owe = (names: readonly PageName[]) => names.forEach((n) => owed.set(n, ++debts));
  return {
    /** Pages the next read must ask for too: written or in doubt since they were last read. */
    owe,
    /** The pages read, or null when a newer read has taken over. */
    async read(names: readonly PageName[]): Promise<Partial<Pages> | null> {
      const mine = ++newest;
      const at = clock();
      owe(at - wholeAt > WHOLE_READ_EVERY_MS ? EVERY_PAGE : names);
      const asked = [...owed];
      const answers = await Promise.all(asked.map(async ([n]) => [n, await fetchPage(n)] as const));
      if (mine !== newest) return null;
      for (const [n, debt] of asked) if (owed.get(n) === debt) owed.delete(n);
      if (asked.length === EVERY_PAGE.length) wholeAt = at;
      return Object.fromEntries(answers) as Partial<Pages>;
    },
  };
}
