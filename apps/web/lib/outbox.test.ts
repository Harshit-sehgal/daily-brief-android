import { afterEach, describe, expect, it, vi } from "vitest";
import { ApiError } from "./api";
import { loadOutbox, saveOutbox, withUnsent } from "./offline";
import { crossOut, refused } from "./outbox";
import type { Task } from "./types";

describe("refused", () => {
  it("is the server's own no", () => {
    for (const status of [400, 402, 403, 404, 409, 413, 422]) expect(refused(new ApiError("no", status))).toBe(true);
  });

  it("is not a lapsed sign-in, a busy server or a proxy with nothing behind it", () => {
    for (const status of [401, 408, 429, 500, 502, 503, 504]) expect(refused(new ApiError("later", status))).toBe(false);
  });

  it("is not a lost signal", () => {
    expect(refused(new TypeError("Failed to fetch"))).toBe(false);
    expect(refused(new DOMException("gave up", "AbortError"))).toBe(false);
  });
});

describe("a jot still waiting", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("stays on the page over the server's own list, until the server has it", () => {
    const held = new Map<string, string>();
    vi.stubGlobal("window", {
      localStorage: {
        getItem: (k: string) => held.get(k) ?? null,
        setItem: (k: string, v: string) => void held.set(k, v),
        removeItem: (k: string) => void held.delete(k),
      },
    });
    const task = (id: string, boardId: string) => ({ id, boardId, title: id }) as Task;
    saveOutbox([
      { projectId: null, task: task("jot", "b1"), inboxId: "home" },
      { projectId: "p1", task: task("forNorth", "p1"), inboxId: "home" },
    ]);
    const read = [task("old", "home")];
    expect(withUnsent(read).map((t) => [t.id, t.boardId])).toEqual([["jot", "home"], ["forNorth", "p1"], ["old", "home"]]);
    expect(withUnsent([task("jot", "home"), ...read]).map((t) => t.id)).toEqual(["forNorth", "jot", "old"]);
    crossOut("jot");
    crossOut("forNorth");
    expect(loadOutbox()).toEqual([]);
    expect(withUnsent(read)).toBe(read);
  });
});
