/* Sending the jots the browser is keeping (lib/offline.ts holds them). */

import { ApiError, client } from "./api";
import { loadOutbox, saveOutbox, type OutboxItem } from "./offline";
import type { Project, Task } from "./types";

export function sendJot({ projectId, task }: OutboxItem): Promise<unknown> {
  return projectId ? client.addProjectTask(projectId, task) : client.addTask(task);
}

/**
 * Whether the server has turned a jot down for good. A sign-in that has lapsed, a server too
 * busy to answer and a proxy with nothing behind it (502 while a deploy restarts) say nothing
 * about the jot itself: it stays, and is sent when they are over.
 */
export function refused(e: unknown): e is ApiError {
  return e instanceof ApiError && e.status < 500 && ![401, 408, 425, 429].includes(e.status);
}

/** The server has answered for a jot. Read afresh: more may have been written meanwhile. */
export function crossOut(taskId: string) {
  saveOutbox(loadOutbox().filter((w) => w.task.id !== taskId));
}

/**
 * The tasks as last read, with the jots still waiting on top: those are part of the page, and
 * a page without them would look as if they were lost.
 */
export function withUnsent(tasks: Task[], projects: Project[]): Task[] {
  const inboxId = projects.find((x) => x.isDefault)?.id ?? "b1";
  const unsent = loadOutbox()
    .filter((w) => !tasks.some((t) => t.id === w.task.id))
    .map((w) => ({ ...w.task, boardId: w.projectId ?? inboxId }));
  return unsent.length > 0 ? [...unsent, ...tasks] : tasks;
}
