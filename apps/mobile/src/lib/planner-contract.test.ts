import { describe, expect, it } from "vitest";

import { removeReplaceableBlocks, toPlanningItems, toScheduledBlocks, withTask } from "./planner-contract";

describe("mobile planner replan contract", () => {
  it("preserves workspace project ownership when planning multiple projects", () => {
    expect(
      toPlanningItems([
        { id: "task-a", boardId: "project-a", title: "A", rank: 1 },
        { id: "task-b", boardId: "project-b", title: "B", rank: 2 },
      ]),
    ).toMatchObject([
      { id: "task-a", boardId: "project-a" },
      { id: "task-b", boardId: "project-b" },
    ]);
  });

  it("preserves persisted identity when mapping operational blocks", () => {
    expect(
      toScheduledBlocks([
        {
          id: "block/1",
          projectId: "project-a",
          taskId: "task/1",
          startAt: 100,
          endAt: 200,
          position: 3,
          locked: false,
          linkedEventId: "event/1",
        },
      ]),
    ).toEqual([
      {
        id: "block/1",
        planItemId: "task/1",
        startAt: 100,
        endAt: 200,
        position: 3,
        locked: false,
        linkedEventId: "event/1",
      },
    ]);
  });

  it("removes only unlocked target blocks for replacement", () => {
    const blocks = toScheduledBlocks([
      { id: "target", projectId: "a", taskId: "task-a", startAt: 1, endAt: 2, position: 0, locked: false },
      { id: "locked", projectId: "a", taskId: "task-a", startAt: 3, endAt: 4, position: 1, locked: true },
      { id: "other", projectId: "b", taskId: "task-b", startAt: 5, endAt: 6, position: 0, locked: false },
    ]);

    expect(removeReplaceableBlocks(blocks, new Set(["task-a"])).map((block) => block.id)).toEqual([
      "locked",
      "other",
    ]);
  });
});

describe("a task the server has just accepted", () => {
  const project = { v: 1, id: "p", workspaceId: "w", name: "P", isDefault: true, rank: 0 };
  const task = { id: "new", boardId: "p", title: "New", rank: 2 };
  const board = { v: 1, project, stages: [], tasks: [{ id: "old", boardId: "p", title: "Old", rank: 1 }] };

  it("joins its own board once", () => {
    const next = withTask(board, "p", task);
    expect(next?.tasks.map((t) => t.id)).toEqual(["old", "new"]);
    expect(withTask(next, "p", task)).toBe(next);
  });

  it("stays off the board of a project the reader has moved to", () => {
    expect(withTask(board, "other", task)).toBe(board);
    expect(withTask(null, "p", task)).toBeNull();
  });
});
