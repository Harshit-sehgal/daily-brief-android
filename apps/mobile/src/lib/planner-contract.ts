import type { Board, PlanBlock, ScheduledBlock, Task } from "./types";

/** Preserve workspace task ownership when composing a planning request. */
export function toPlanningItems(tasks: readonly Task[]): Task[] {
  return tasks.map((task, index) => ({
    ...task,
    rank: task.rank ?? index,
    effortMinutes: task.effortMinutes ?? undefined,
  }));
}

/** Convert the operational block read into the frozen planner wire shape. */
export function toScheduledBlocks(blocks: PlanBlock[]): ScheduledBlock[] {
  return blocks.map((block) => ({
    id: block.id,
    planItemId: block.taskId,
    startAt: block.startAt,
    endAt: block.endAt,
    position: block.position,
    locked: block.locked,
    linkedEventId: block.linkedEventId ?? null,
  }));
}

/** Match server replan semantics for local preview: unlocked blocks belonging to the
 *  requested tasks are replaced; locked blocks and unrelated project work stay obstacles. */
export function removeReplaceableBlocks(
  blocks: ScheduledBlock[],
  targetTaskIds: ReadonlySet<string>,
): ScheduledBlock[] {
  return blocks.filter((block) => !targetTaskIds.has(block.planItemId) || block.locked === true);
}

/** The board with a task the server has just accepted, for the moment before it is read
 *  again. A board for another project, or one that already has the task, is left alone. */
export function withTask(board: Board, projectId: string, task: Task): Board;
export function withTask(board: Board | null, projectId: string, task: Task): Board | null;
export function withTask(board: Board | null, projectId: string, task: Task): Board | null {
  if (!board || board.project.id !== projectId || board.tasks.some((t) => t.id === task.id)) return board;
  return { ...board, tasks: [...board.tasks, task] };
}

/** The same for the workspace's own task set, which planning reads. */
export function withTaskInList(tasks: Task[], task: Task): Task[] {
  return tasks.some((t) => t.id === task.id) ? tasks : [...tasks, task];
}
