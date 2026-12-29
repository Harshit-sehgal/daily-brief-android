/* Sending the jots the browser is keeping (lib/offline.ts holds them). */

import { ApiError, client } from "./api";
import { loadOutbox, saveOutbox, type OutboxItem } from "./offline";

export { withUnsent } from "./offline";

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
