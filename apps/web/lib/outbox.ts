/* Sending the jots the browser is keeping (lib/offline.ts holds them). */

import { client } from "./api";
import { loadOutbox, saveOutbox, type OutboxItem } from "./offline";

export function sendJot({ projectId, task }: OutboxItem): Promise<unknown> {
  return projectId ? client.addProjectTask(projectId, task) : client.addTask(task);
}

/** The server has answered for a jot. Read afresh: more may have been written meanwhile. */
export function crossOut(taskId: string) {
  saveOutbox(loadOutbox().filter((w) => w.task.id !== taskId));
}
