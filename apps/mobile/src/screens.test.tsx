// @vitest-environment happy-dom
import { act } from "react";
import type { ComponentType } from "react";
import { createRoot } from "react-dom/client";
import type { Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

/*
 * The real screens, drawn by React Native Web, on the real client and saved pages. Only the
 * network and the router are stand-ins: every request waits until the test answers it, so a
 * test can hold one back, lose it, or let a later one overtake it.
 *
 * This is not a phone. It proves what the screens do with answers, not how a device draws.
 */

vi.mock("react-native", () => import("react-native-web"));
vi.mock("expo-secure-store", () => ({}));
vi.mock("expo-file-system", () => ({ Directory: class {}, File: class {}, Paths: { document: {} } }));
vi.mock("expo-web-browser", () => ({}));
vi.mock("react-native-safe-area-context", async () => ({ SafeAreaView: (await import("react-native-web")).View }));
vi.mock("@/lib/push", () => ({ unregisterPushToken: async () => undefined }));

const { replace, focusEffects } = vi.hoisted(() => ({
  replace: vi.fn(),
  focusEffects: new Set<() => void>(),
}));
const router = { replace, push: vi.fn() };
vi.mock("expo-router", async () => {
  const { useEffect } = await import("react");
  return {
    useRouter: () => router,
    useFocusEffect: (effect: () => void) =>
      useEffect(() => {
        effect();
        focusEffects.add(effect);
        return () => void focusEffects.delete(effect);
      }, [effect]),
  };
});

type Call = { method: string; path: string; body: Record<string, unknown> | null; token: string; settled: boolean } & {
  answer: (payload: unknown, status?: number) => Promise<void>;
  lose: () => Promise<void>;
};
let calls: Call[] = [];

function fakeFetch(url: string, init: RequestInit = {}): Promise<Response> {
  return new Promise((resolve, reject) => {
    const call: Call = {
      method: init.method ?? "GET",
      path: url.replace(/^https?:\/\/[^/]+/, ""),
      body: typeof init.body === "string" ? JSON.parse(init.body) : null,
      token: (init.headers as Record<string, string>).Authorization?.replace("Bearer ", ""),
      settled: false,
      answer: async (payload, status = 200) => {
        call.settled = true;
        await act(async () => resolve(new Response(JSON.stringify(payload), { status })));
      },
      lose: async () => {
        call.settled = true;
        await act(async () => reject(new TypeError("Network request failed")));
      },
    };
    init.signal?.addEventListener("abort", () => {
      call.settled = true;
      reject(new Error("aborted"));
    });
    calls.push(call);
  });
}

/** The oldest request of this kind still waiting. */
function waiting(path: string, method = "GET"): Call {
  const call = calls.find((c) => !c.settled && c.method === method && c.path === path);
  if (!call) throw new Error(`no ${method} ${path} waiting; have ${calls.filter((c) => !c.settled).map((c) => c.path)}`);
  return call;
}
const sent = (method: string, part: string) => calls.filter((c) => c.method === method && c.path.includes(part));

const NOW = Date.UTC(2026, 11, 25, 9); // a Friday
const HOUR = 3_600_000;

const project = (id: string, name: string, isDefault = false) => ({
  v: 1, id, workspaceId: "w", name, isDefault, rank: 0,
});
const HOME = project("home", "Home", true);
const WORK = project("work", "Work");
const task = (id: string, title: string, boardId = "home") => ({ id, boardId, columnId: `${boardId}-todo`, title, rank: 1 });
const board = (p: typeof HOME, ...tasks: ReturnType<typeof task>[]) => ({
  v: 1, project: p, stages: [{ id: `${p.id}-todo`, name: "To do", rank: 0 }], tasks,
});
const strip = (note: string) => ({ v: 1, rows: [], note });
const hours = { id: "s", name: "Hours", timeZoneId: "UTC", isDefault: true, windows: [] };
const day = (title: string, date = "2026-12-25") => ({
  date,
  events: [{ id: title, title, startTime: NOW, endTime: NOW + HOUR, source: "Google" }],
  blocks: [], conflicts: [], busyMinutes: 60, freeMinutes: 600,
});
const block = (taskId: string) => ({
  id: `b-${taskId}`, projectId: "home", taskId, startAt: NOW, endAt: NOW + HOUR, position: 0, locked: false,
});

const keep = (key: string, payload: unknown, savedAt = NOW - HOUR) =>
  localStorage.setItem(`dailybrief.cache.${key}`, JSON.stringify({ version: 1, savedAt, payload }));
const kept = (key: string) => JSON.parse(localStorage.getItem(`dailybrief.cache.${key}`) ?? "null")?.payload;

let root: Root;
let host: HTMLElement;
const text = () => host.textContent ?? "";
const boxOf = () => host.querySelector("input") as HTMLInputElement;

type Lib = typeof import("@/lib/api");
let lib: Lib;

async function open(name: "index" | "planner" | "today" | "settings") {
  const screens = {
    index: () => import("@/app/index"),
    planner: () => import("@/app/planner"),
    today: () => import("@/app/today"),
    settings: () => import("@/app/settings"),
  };
  const Screen = (await screens[name]()).default as ComponentType;
  lib = await import("@/lib/api");
  await act(async () => root.render(<Screen />));
}
const refocus = () => act(async () => focusEffects.forEach((effect) => effect()));
const wait = (ms: number) => act(async () => void (await vi.advanceTimersByTimeAsync(ms)));

async function press(label: string) {
  const all = [...host.querySelectorAll<HTMLElement>("[tabindex], button, [aria-disabled]")];
  const button = all.find((b) => b.textContent === label);
  if (!button) throw new Error(`no "${label}" button in: ${text()}`);
  await act(async () => button.click());
}
async function type(words: string) {
  const set = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, "value")!.set!;
  await act(async () => {
    set.call(boxOf(), words);
    boxOf().dispatchEvent(new Event("input", { bubbles: true }));
  });
}

/** Answers every read of a planner load except those named. */
async function answerLoad(over: { projects?: unknown; tasks?: unknown; blocks?: unknown } = {}, hold: string[] = []) {
  const pages: [string, unknown][] = [
    ["/v1/projects", over.projects ?? [HOME, WORK]],
    ["/v1/tasks", over.tasks ?? [task("a", "Water plants")]],
    ["/v1/settings/planning", hours],
    ["/v1/plan-blocks", over.blocks ?? []],
    ["/v1/portfolio", strip("fresh strip")],
  ];
  for (const [path, payload] of pages) if (!hold.includes(path)) await waiting(path).answer(payload);
}

async function openLoaded(...tasks: ReturnType<typeof task>[]) {
  const mine = tasks.length ? tasks : [task("a", "Water plants")];
  await open("planner");
  await answerLoad({ tasks: mine });
  await waiting("/v1/projects/home").answer(board(HOME, ...mine));
}

beforeEach(async () => {
  vi.resetModules();
  vi.useFakeTimers({ now: NOW });
  vi.stubGlobal("IS_REACT_ACT_ENVIRONMENT", true);
  vi.stubGlobal("fetch", vi.fn(fakeFetch));
  calls = [];
  replace.mockClear();
  localStorage.clear();
  localStorage.setItem("dailybrief.token", "t");
  localStorage.setItem("dailybrief.workspaceId", "w");
  host = document.body.appendChild(document.createElement("div"));
  root = createRoot(host);
});
afterEach(async () => {
  await act(async () => root.unmount());
  host.remove();
  focusEffects.clear();
  vi.useRealTimers();
});

describe("Planner opens on its saved pages", () => {
  it("shows the kept board first, then the server's, with Plan off in between", async () => {
    keep("projects-w", [HOME, WORK]);
    keep("board-w-home", board(HOME, task("a", "Kept task")));
    await open("planner");
    expect(text()).toContain("Kept task");
    expect(text()).toContain("Updating…");
    await press("Updating…");
    expect(sent("POST", "/plan")).toHaveLength(0);

    await answerLoad();
    await waiting("/v1/projects/home").answer(board(HOME, task("a", "Fresh task")));
    expect(text()).toContain("Fresh task");
    expect(text()).not.toContain("Kept task");
    expect(text()).toContain("Plan my week");
    expect(text()).not.toContain("Offline");
  });

  it("survives kept pages written in a shape this version cannot draw", async () => {
    keep("projects-w", [HOME]);
    keep("portfolio-w", { rows: null });
    keep("board-w-home", { project: HOME, stages: [{ id: "home-todo", name: "To do" }] });
    await open("planner");
    expect(text()).toContain("Home");
    await answerLoad();
    await waiting("/v1/projects/home").answer(board(HOME, task("a", "Fresh task")));
    expect(text()).toContain("Fresh task");
  });

  it("does not draw last week's strip as this week's", async () => {
    keep("projects-w", [HOME]);
    keep("portfolio-w", strip("last week"), NOW - 6 * 24 * HOUR);
    await open("planner");
    expect(text()).toContain("Home");
    expect(text()).not.toContain("last week");
  });

  it("falls back to the kept pages, and says so, when the link stays silent", async () => {
    keep("projects-w", [HOME]);
    keep("tasks-w", [task("a", "Kept task")]);
    keep("board-w-home", board(HOME, task("a", "Kept task")));
    keep("planning-settings-w", hours);
    await open("planner");
    await wait(20_000);
    expect(text()).toContain("Kept task");
    expect(text()).toContain("Offline");
  });

  it("does not let a slow first load that fails mark a good second one offline", async () => {
    await openLoaded();
    await refocus();
    const first = calls.filter((c) => !c.settled);
    await wait(5_000);
    await refocus();
    for (const call of calls.filter((c) => !c.settled && !first.includes(c))) {
      const pages: Record<string, unknown> = {
        "/v1/projects": [HOME, WORK],
        "/v1/tasks": [task("a", "Newest words")],
        "/v1/settings/planning": hours,
        "/v1/plan-blocks": [block("a")],
        "/v1/portfolio": strip("fresh strip"),
        "/v1/projects/home": board(HOME, task("a", "Newest words")),
      };
      await call.answer(pages[call.path]);
    }
    expect(text()).toContain("Newest words");
    await wait(20_000); // the first load's reads give up here
    expect(text()).toContain("Newest words");
    expect(text()).not.toContain("Offline");
    expect(text()).toContain("Replan my week");
  });
});

describe("Planner with two projects", () => {
  it("comes back to the project the reader chose, not to the default one", async () => {
    await openLoaded();
    await press("Work");
    await waiting("/v1/projects/work").answer(board(WORK, task("z", "Send invoice", "work")));
    expect(text()).toContain("Send invoice");

    await refocus();
    await answerLoad();
    expect(sent("GET", "/v1/projects/home").filter((c) => !c.settled)).toHaveLength(0);
    await waiting("/v1/projects/work").answer(board(WORK, task("z", "Send invoice today", "work")));
    expect(text()).toContain("Send invoice today");
    expect(text()).not.toContain("Water plants");
  });

  it("ignores a slow board for a project the reader has left", async () => {
    await openLoaded();
    await press("Work");
    const slow = waiting("/v1/projects/work");
    await press("Home");
    await waiting("/v1/projects/home").answer(board(HOME, task("a", "Water plants")));
    await slow.answer(board(WORK, task("z", "Send invoice", "work")));
    expect(text()).toContain("Water plants");
    expect(text()).not.toContain("Send invoice");
  });

  it("says nothing about a failure in a project the reader has left", async () => {
    await openLoaded();
    await press("Work");
    const slow = waiting("/v1/projects/work");
    await press("Home");
    await slow.answer({ error: "no such project" }, 404);
    expect(text()).not.toContain("no such project");
  });

  it("never draws one project's tasks under the other's name, nor adds with its stages", async () => {
    await openLoaded();
    await press("Work");
    expect(text()).not.toContain("Water plants");
    await type("Call the bank");
    await press("Add");
    expect(sent("POST", "/tasks")).toHaveLength(0);
    expect(boxOf().value).toBe("Call the bank");

    await waiting("/v1/projects/work").answer(board(WORK));
    await press("Add");
    expect(sent("POST", "/tasks")[0]).toMatchObject({
      path: "/v1/projects/work/tasks",
      body: { boardId: "work", columnId: "work-todo", title: "Call the bank" },
    });
  });

  it("plans both projects' tasks whichever board is open", async () => {
    await open("planner");
    await answerLoad({ tasks: [task("a", "Water plants"), task("z", "Send invoice", "work")] });
    await waiting("/v1/projects/home").answer(board(HOME, task("a", "Water plants")));
    await press("Plan my week");
    await waiting("/v1/today").answer(day("Standup"));
    await waiting("/v1/plan-blocks").answer([]);
    const items = waiting("/v1/plan", "POST").body!.items as { id: string; boardId: string }[];
    expect(items.map((i) => [i.id, i.boardId])).toEqual([["a", "home"], ["z", "work"]]);
  });

  it("moves to the default project when the chosen one is gone", async () => {
    keep("projects-w", [{ ...HOME, isDefault: false }, { ...WORK, isDefault: true }]);
    await open("planner");
    await waiting("/v1/projects/work").answer({ error: "no such project" }, 404);
    await answerLoad({ projects: [HOME] });
    await waiting("/v1/projects/home").answer(board(HOME, task("a", "Water plants")));
    expect(text()).toContain("Water plants");
    expect(text()).not.toContain("no such project");
  });
});

describe("adding a task", () => {
  it("shows it at once as saving, then as saved", async () => {
    await openLoaded();
    await type("Buy milk");
    await press("Add");
    expect(text()).toContain("Buy milksaving…");
    expect(boxOf().value).toBe("");
    const added = waiting("/v1/projects/home/tasks", "POST");
    await added.answer({ ok: true });
    expect(text()).toContain("Buy milkno estimate");
    expect(text()).not.toContain("saving…");
  });

  it("gives the words back when the server refuses", async () => {
    await openLoaded();
    await type("Buy milk");
    await press("Add");
    await waiting("/v1/projects/home/tasks", "POST").answer({ error: "task limit reached" }, 402);
    expect(boxOf().value).toBe("Buy milk");
    expect(text()).toContain("task limit reached");
    expect(text()).not.toContain("saving…");
  });

  it("is not undone by a board that left the server before it", async () => {
    keep("projects-w", [HOME]);
    keep("board-w-home", board(HOME, task("a", "Water plants")));
    await open("planner");
    const early = waiting("/v1/projects/home");
    const earlyTasks = waiting("/v1/tasks");
    await type("Buy milk");
    await press("Add");
    await waiting("/v1/projects/home/tasks", "POST").answer({ ok: true });
    await early.answer(board(HOME, task("a", "Water plants")));
    await earlyTasks.answer([task("a", "Water plants")]);
    expect(text()).toContain("Buy milk");
    expect(kept("board-w-home").tasks).toHaveLength(2);
    expect(kept("tasks-w")).toHaveLength(2);
  });

  it("is on the page the app next opens with, even if nothing was read after it", async () => {
    await openLoaded();
    await type("Buy milk");
    await press("Add");
    await waiting("/v1/projects/home/tasks", "POST").answer({ ok: true });
    expect(kept("board-w-home").tasks.map((t: { title: string }) => t.title)).toEqual(["Water plants", "Buy milk"]);
  });

  it("stops waiting after a minute of silence, frees the screen and sends nothing twice", async () => {
    await openLoaded();
    await type("Buy milk");
    await press("Add");
    await wait(59_000);
    expect(text()).toContain("saving…");
    await wait(2_000);
    expect(text()).not.toContain("saving…");
    expect(text()).toContain("may or may not be saved");
    expect(boxOf().value).toBe("Buy milk");
    await wait(600_000);
    expect(sent("POST", "/tasks")).toHaveLength(1);
    await press("Work");
    expect(sent("GET", "/v1/projects/work")).toHaveLength(1);
  });

  it("clears the warning when the task turns out to have been saved", async () => {
    await openLoaded();
    await type("Buy milk");
    await press("Add");
    const lost = waiting("/v1/projects/home/tasks", "POST");
    await lost.lose();
    expect(text()).toContain("may or may not be saved");
    const saved = { ...task("x", "Buy milk"), id: lost.body!.id as string };
    await waiting("/v1/projects/home").answer(board(HOME, task("a", "Water plants"), saved));
    expect(text()).toContain("Buy milkno estimate");
    expect(text()).not.toContain("may or may not be saved");
    expect(boxOf().value).toBe("");
  });

  it("repeats an unanswered task under the same id, and only that one", async () => {
    await openLoaded();
    await type("Buy milk");
    await press("Add");
    await waiting("/v1/projects/home/tasks", "POST").lose();
    await press("Add");
    const [first, second] = sent("POST", "/tasks");
    expect(second.body!.id).toBe(first.body!.id);

    await second.answer({ ok: true });
    for (const c of calls.filter((x) => !x.settled)) await c.lose();
    await type("Buy milk");
    await press("Add");
    expect(sent("POST", "/tasks")[2].body!.id).not.toBe(first.body!.id);
  });

  it("draws a task once when a read brings it back before its own answer", async () => {
    await openLoaded();
    await type("Buy milk");
    await press("Add");
    const id = waiting("/v1/projects/home/tasks", "POST").body!.id as string;
    await refocus();
    await waiting("/v1/projects/home").answer(board(HOME, { ...task("x", "Buy milk"), id }));
    expect(text().split("Buy milk")).toHaveLength(2);
  });

  it("does nothing harmful when the screen closes mid-request", async () => {
    await openLoaded();
    await type("Buy milk");
    await press("Add");
    const errors = vi.spyOn(console, "error").mockImplementation(() => undefined);
    const added = waiting("/v1/projects/home/tasks", "POST");
    await act(async () => root.render(null));
    await added.answer({ ok: true });
    for (const c of calls.filter((x) => !x.settled)) await c.lose();
    expect(errors).not.toHaveBeenCalled();
    expect(sent("POST", "/tasks")).toHaveLength(1);
    expect(kept("board-w-home").tasks).toHaveLength(2);
    errors.mockRestore();
  });
});

describe("applying a plan", () => {
  const run = {
    runId: "r1",
    result: {
      v: 1, unplaced: [], explanation: "", health: { assessment: "Fits" },
      proposals: [{ itemId: "a", startAt: NOW, endAt: NOW + HOUR, reason: "first gap" }],
    },
  };
  async function openWithProposal() {
    await openLoaded();
    await press("Plan my week");
    await waiting("/v1/today").answer(day("Standup"));
    await waiting("/v1/plan-blocks").answer([]);
    await waiting("/v1/plan", "POST").answer(run);
    expect(text()).toContain("first gap");
  }

  it("takes the button away when nobody answers, because applying twice can place twice", async () => {
    await openWithProposal();
    await press("Apply");
    await waiting("/v1/plan/r1/apply", "POST").lose();
    expect(text()).toContain("may or may not be on your week");
    expect(text()).not.toContain("first gap");

    // Planning again reads the week, finds the blocks there, and asks to replace them.
    await press("Plan my week");
    await waiting("/v1/today").answer(day("Standup"));
    await waiting("/v1/plan-blocks").answer([block("a")]);
    expect(sent("POST", "/v1/plan?replan=1")).toHaveLength(1);
  });

  it("keeps the proposal when the server refuses it", async () => {
    await openWithProposal();
    await press("Apply");
    await waiting("/v1/plan/r1/apply", "POST").answer({ error: "the schedule changed" }, 409);
    expect(text()).toContain("the schedule changed");
    expect(text()).toContain("first gap");
  });
});

describe("another account on the same phone", () => {
  const switchTo = async (workspaceId: string) => {
    await act(async () => lib.clearSession());
    await act(async () => lib.saveSession({ token: `token-${workspaceId}`, workspaceId }));
  };

  it("starts the Planner over, and drops answers meant for the first account", async () => {
    await openLoaded(task("a", "First account's task"));
    await refocus();
    const late = calls.filter((c) => !c.settled);
    await switchTo("w2");
    expect(text()).not.toContain("First account's task");
    for (const call of late) {
      await call.answer(call.path === "/v1/projects/home" ? board(HOME, task("a", "First account's task")) : []);
    }
    expect(text()).not.toContain("First account's task");
    expect(Object.keys(localStorage).filter((k) => k.startsWith("dailybrief.cache."))).toEqual([]);
    expect(calls.filter((c) => !c.settled).every((c) => c.token === "token-w2")).toBe(true);
  });

  it("offers sign-in again after signing out, instead of spinning", async () => {
    vi.stubGlobal("__DEV__", false);
    await open("index");
    expect(replace).toHaveBeenCalledWith("/today");
    expect(text()).not.toContain("Sign in with Google");
    await act(async () => lib.clearSession());
    expect(text()).toContain("Sign in with Google");
  });

  it("starts Today over", async () => {
    await open("today");
    await waiting("/v1/today").answer(day("First account's meeting"));
    expect(text()).toContain("First account's meeting");
    await switchTo("w2");
    expect(text()).not.toContain("First account's meeting");
    await waiting("/v1/today").answer(day("Second account's meeting"));
    expect(text()).toContain("Second account's meeting");
  });

  it("starts Settings over, so one account's hours are never saved into the other's", async () => {
    await open("settings");
    await waiting("/v1/settings/planning").answer({ ...hours, timeZoneId: "Asia/Kolkata" });
    expect(boxOf().value).toBe("Asia/Kolkata");
    await switchTo("w2");
    expect(text()).not.toContain("Save working hours");
    await waiting("/v1/settings/planning").answer({ ...hours, timeZoneId: "Europe/Paris" });
    expect(boxOf().value).toBe("Europe/Paris");
  });
});

describe("Today", () => {
  it("shows the kept day, then the server's", async () => {
    keep("today-w", day("Kept meeting"));
    await open("today");
    expect(text()).toContain("Kept meeting");
    expect(text()).toContain("updating…");
    await waiting("/v1/today").answer(day("Fresh meeting"));
    expect(text()).toContain("Fresh meeting");
    expect(text()).not.toContain("updating…");
  });

  it("waits instead of showing yesterday once midnight has passed", async () => {
    keep("today-w", day("Yesterday's meeting", "2026-12-24"));
    await open("today");
    expect(text()).not.toContain("Yesterday's meeting");
  });

  it("keeps the later of two answers that arrive in the wrong order", async () => {
    await open("today");
    await refocus();
    const [first, second] = sent("GET", "/v1/today");
    await second.answer(day("Later answer"));
    await first.answer(day("Earlier answer"));
    expect(text()).toContain("Later answer");
    expect(text()).not.toContain("Earlier answer");
    expect(kept("today-w").events[0].title).toBe("Later answer");
  });

  it("keeps a brief written while the day was still loading", async () => {
    keep("today-w", day("Kept meeting"));
    await open("today");
    const label = [...host.querySelectorAll<HTMLElement>("[tabindex]")].map((b) => b.textContent).find((t) => /brief/i.test(t ?? ""))!;
    await press(label);
    await waiting("/v1/summary", "POST").answer({ v: 1, date: "2026-12-25", text: "A calm day.", source: "gemini", used: 1, limit: 5 });
    expect(text()).toContain("A calm day.");
    await waiting("/v1/today").answer(day("Fresh meeting"));
    expect(text()).toContain("A calm day.");
  });
});
