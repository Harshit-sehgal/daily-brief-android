import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const values = new Map<string, string>();
vi.stubGlobal("window", {
  localStorage: {
    getItem: (key: string) => values.get(key) ?? null,
    setItem: (key: string, value: string) => values.set(key, value),
    removeItem: (key: string) => values.delete(key),
    key: (i: number) => [...values.keys()][i] ?? null,
    get length() {
      return values.size;
    },
  },
});
vi.mock("react-native", () => ({ Platform: { OS: "web" } }));
vi.mock("expo-secure-store", () => ({}));
vi.mock("expo-file-system", () => ({ Directory: class {}, File: class {}, Paths: { document: {} } }));

const { ApiError, client, clearSession, mayHaveLanded, OfflineError, saveSession, UnconfirmedError } = await import(
  "./api"
);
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

  it("gives a write a minute, then says the outcome is unknown and never sends it again", async () => {
    const fetch = vi.fn(silent);
    vi.stubGlobal("fetch", fetch);
    const settled = vi.fn();
    client.apply("run-1").then(settled, settled);
    await vi.advanceTimersByTimeAsync(59_000);
    expect(settled).not.toHaveBeenCalled();
    await vi.advanceTimersByTimeAsync(600_000);
    expect(settled).toHaveBeenCalledWith(expect.any(UnconfirmedError));
    expect(fetch).toHaveBeenCalledTimes(1);
  });

  it("gives a large write the time its upload needs", async () => {
    vi.stubGlobal("fetch", vi.fn(silent));
    const settled = vi.fn();
    const items = Array.from({ length: 1000 }, (_, i) => ({ id: `t${i}`, title: "x".repeat(450) }));
    client.plan({ items } as never).then(settled, settled);
    await vi.advanceTimersByTimeAsync(100_000); // 470 kB at slow 3G is up in about 10 s
    expect(settled).not.toHaveBeenCalled();
    await vi.advanceTimersByTimeAsync(20_000);
    expect(settled).toHaveBeenCalledWith(expect.any(UnconfirmedError));
  });

  it("knows a refusal from a silence", () => {
    expect(mayHaveLanded(new ApiError("no such project", 404))).toBe(false);
    expect(mayHaveLanded(new ApiError("bad gateway", 502))).toBe(true);
    expect(mayHaveLanded(new OfflineError())).toBe(true);
    expect(mayHaveLanded(new UnconfirmedError())).toBe(true);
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

  it("does not keep an answer under an account that replaced the one who asked", async () => {
    let answer: (r: unknown) => void = () => undefined;
    vi.stubGlobal("fetch", vi.fn(() => new Promise((resolve) => (answer = resolve))));
    const read = expect(client.todayCached()).rejects.toThrow("account changed");
    await vi.advanceTimersByTimeAsync(0);
    await clearSession();
    await saveSession({ token: "t2", workspaceId: "w2" });
    answer({ ok: true, json: async () => day("2026-12-25") });
    await read;
    expect([...values.keys()].filter((k) => k.includes("cache"))).toEqual([]);
  });

  it("deletes every saved page at sign-out and nothing else", async () => {
    keep("today-w", day("2026-12-25"));
    keep("board-w-home", {});
    values.set("another.setting", "stays");
    await clearSession();
    expect([...values.keys()]).toEqual(["another.setting"]);
  });

  it("treats a kept page of the wrong shape as no page, online and off", async () => {
    keep("today-w", { date: "2026-12-25" });
    vi.stubGlobal("fetch", vi.fn(async () => Promise.reject(new Error("offline"))));
    await expect(client.todaySaved()).resolves.toBeNull();
    await expect(client.todayCached()).rejects.toBeInstanceOf(OfflineError);
  });

  it("gives an overtaken read the later page and any task accepted since", async () => {
    const project = { id: "home", name: "Home" };
    const page = (...ids: string[]) => ({ project, stages: [], tasks: ids.map((id) => ({ id, title: id })) });
    const answers: ((r: unknown) => void)[] = [];
    vi.stubGlobal("fetch", vi.fn(() => new Promise((resolve) => answers.push(resolve))));
    const respond = async (i: number, payload: unknown) => {
      answers[i]({ ok: true, json: async () => payload });
      await vi.advanceTimersByTimeAsync(0);
    };
    const first = client.boardCached("home");
    await vi.advanceTimersByTimeAsync(0);
    const second = client.boardCached("home");
    await vi.advanceTimersByTimeAsync(0);
    await respond(1, page("a", "b"));
    const added = client.addProjectTask("home", { id: "c", title: "c" } as never);
    await vi.advanceTimersByTimeAsync(0);
    await respond(2, { ok: true });
    await added;
    await respond(0, page("a"));
    expect((await second).data.tasks.map((t) => t.id)).toEqual(["a", "b"]);
    expect((await first).data.tasks.map((t) => t.id)).toEqual(["a", "b", "c"]);
  });
});
