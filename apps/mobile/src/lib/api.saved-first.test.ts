import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const values = new Map<string, string>();
vi.stubGlobal("window", {
  localStorage: {
    getItem: (key: string) => values.get(key) ?? null,
    setItem: (key: string, value: string) => values.set(key, value),
    removeItem: (key: string) => values.delete(key),
  },
});
vi.mock("react-native", () => ({ Platform: { OS: "web" } }));
vi.mock("expo-secure-store", () => ({}));
vi.mock("expo-file-system", () => ({ Directory: class {}, File: class {}, Paths: { document: {} } }));

const { client, OfflineError } = await import("./api");
const { savedThenFresh } = await import("./saved-first");

const NOW = Date.UTC(2026, 11, 25, 9);
const day = (date: string) => ({ date, events: [], blocks: [], conflicts: [], busyMinutes: 0, freeMinutes: 1440 });
const keep = (key: string, payload: unknown) =>
  values.set(`dailybrief.cache.${key}`, JSON.stringify({ version: 1, savedAt: NOW, payload }));

/** A link that has gone quiet: the socket is open, nothing arrives, only an abort ends it. */
const silent = (_url: string, init: RequestInit) =>
  new Promise<Response>((_resolve, reject) => {
    init.signal?.addEventListener("abort", () => reject(new Error("aborted")));
  });

describe("reads on a poor connection", () => {
  beforeEach(() => {
    vi.useFakeTimers({ now: NOW });
    values.clear();
    values.set("dailybrief.token", "t");
    values.set("dailybrief.workspaceId", "w");
  });
  afterEach(() => vi.useRealTimers());

  it("falls back to the saved copy when the link goes silent", async () => {
    keep("today-w", day("2026-12-25"));
    vi.stubGlobal("fetch", vi.fn(silent));
    const read = client.todayCached();
    await vi.advanceTimersByTimeAsync(20_000);
    await expect(read).resolves.toMatchObject({ stale: true, data: { date: "2026-12-25" } });
  });

  it("gives up on a body that stops arriving", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => ({ ok: true, json: () => new Promise(() => undefined) })));
    const read = expect(client.today()).rejects.toBeInstanceOf(OfflineError);
    await vi.advanceTimersByTimeAsync(120_000);
    await read;
  });

  it("never gives up on a write, which may already have landed", async () => {
    vi.stubGlobal("fetch", vi.fn(silent));
    const settled = vi.fn();
    client.apply("run-1").then(settled, settled);
    await vi.advanceTimersByTimeAsync(600_000);
    expect(settled).not.toHaveBeenCalled();
  });

  it("shows the kept day before the server answers, and the answer after it", async () => {
    keep("today-w", { ...day("2026-12-25"), freeMinutes: 1 });
    let answer: (r: unknown) => void = () => undefined;
    vi.stubGlobal("fetch", vi.fn(() => new Promise((resolve) => (answer = resolve))));
    const shown: number[] = [];
    const read = savedThenFresh(
      () => client.todaySaved(),
      () => client.todayCached(),
      (t) => shown.push(t.freeMinutes),
    );
    await vi.advanceTimersByTimeAsync(0);
    expect(shown).toEqual([1]);
    answer({ ok: true, json: async () => day("2026-12-25") });
    await expect(read).resolves.toMatchObject({ stale: false, data: { freeMinutes: 1440 } });
    expect(shown).toEqual([1]);
  });

  it("never shows yesterday's kept page as today", async () => {
    keep("today-w", day("2026-12-24"));
    await expect(client.todaySaved()).resolves.toBeNull();
  });

  it("still reports a failure that arrives while the kept copy is being read", async () => {
    const show = vi.fn();
    const failed = savedThenFresh(
      async () => {
        throw new Error("unreadable");
      },
      async () => {
        throw new Error("server said no");
      },
      show,
    );
    await expect(failed).rejects.toThrow("server said no");
    expect(show).not.toHaveBeenCalled();
  });
});
