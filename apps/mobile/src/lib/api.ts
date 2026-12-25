import { Platform } from "react-native";
import * as SecureStore from "expo-secure-store";

import { cacheKeys, clearCache, forgetMemory, readCache, writeCache } from "./offline-cache";
import { resolveApiBase } from "./api-config";
import { withTask, withTaskInList } from "./planner-contract";
import { withDeadline } from "./saved-first";
import { isBoard, isPortfolio, isProjects, isTasks, isToday, isWorkSchedule } from "./saved-shape";
import type {
  CachedBoard,
  CachedPlanningSettings,
  CachedPortfolio,
  CachedProjects,
  CachedTasks,
  CachedToday,
} from "./offline-cache";
import type {
  ApplyResponse,
  Board,
  CapacityResponse,
  PlanRun,
  PlanBlock,
  PlanningRequest,
  PortfolioResponse,
  Project,
  SessionResponse,
  SummaryResponse,
  Task,
  TodayResponse,
  WorkSchedule,
} from "./types";

/** Android emulators reach the host machine at 10.0.2.2; simulators and web use localhost.
 *  Override with EXPO_PUBLIC_API_BASE for a real device or a deployed server. A release build
 *  must provide the deployed origin explicitly; the local fallback is development-only. */
export const API_BASE = resolveApiBase(
  process.env.EXPO_PUBLIC_API_BASE,
  process.env.NODE_ENV,
  Platform.OS,
);

const TOKEN_KEY = "dailybrief.token";
const WORKSPACE_KEY = "dailybrief.workspaceId";

async function read(key: string): Promise<string | null> {
  if (Platform.OS === "web") {
    try {
      return window.localStorage.getItem(key);
    } catch {
      return null;
    }
  }
  return SecureStore.getItemAsync(key);
}

async function write(key: string, value: string) {
  if (Platform.OS === "web") {
    try {
      window.localStorage.setItem(key, value);
    } catch {
      /* storage unavailable; session simply does not persist */
    }
    return;
  }
  await SecureStore.setItemAsync(key, value);
}

async function remove(key: string) {
  if (Platform.OS === "web") {
    try {
      window.localStorage.removeItem(key);
    } catch {
      /* nothing to do */
    }
    return;
  }
  await SecureStore.deleteItemAsync(key);
}

export async function savedSession(): Promise<{ token: string; workspaceId: string } | null> {
  const token = await read(TOKEN_KEY);
  const workspaceId = await read(WORKSPACE_KEY);
  return token && workspaceId ? { token, workspaceId } : null;
}

/** Counts sign-ins and sign-outs. The tab screens stay mounted across both, and an answer can
 *  arrive long after the account it was for has gone, so screens are keyed by this number and a
 *  read that outlives its number is thrown away. */
let sessionVersion = 0;
const sessionListeners = new Set<() => void>();

export function currentSessionVersion(): number {
  return sessionVersion;
}

export function onSessionChange(listener: () => void): () => void {
  sessionListeners.add(listener);
  return () => sessionListeners.delete(listener);
}

/** Runs one change of account. The number moves before the change, so nothing already on its
 *  way can be kept for the new account, and again after it, when the screens may start over. */
async function changeSession(change: () => Promise<void>) {
  sessionVersion += 1;
  newestReads.clear();
  acceptedTasks.length = 0;
  forgetMemory();
  try {
    await change();
  } finally {
    sessionVersion += 1;
    for (const listener of [...sessionListeners]) listener();
  }
}

export async function saveSession(s: SessionResponse) {
  await changeSession(async () => {
    // Without a token there is no session, so a half-written change reads as signed out and
    // never as one account's token beside the other's workspace.
    await remove(TOKEN_KEY);
    await write(WORKSPACE_KEY, s.workspaceId);
    await write(TOKEN_KEY, s.token);
  });
}

/** Signing out also deletes the saved pages: they open before the server is asked, so they
 *  must not outlive the session that was allowed to read them. */
export async function clearSession() {
  await changeSession(async () => {
    await remove(TOKEN_KEY);
    await remove(WORKSPACE_KEY);
    await clearCache();
  });
}

export class ApiError extends Error {
  constructor(
    message: string,
    readonly status: number,
  ) {
    super(message);
  }
}

/** The request never reached the server: the device is offline or the server is down.
 *  Callers treat this as the offline posture — stale reads are fine, writes are not. */
export class OfflineError extends Error {
  constructor() {
    super("The server is unreachable. Reads show the last saved data; Apply needs the server.");
  }
}

/** A write went out and no answer came back in time. The server may have acted on it, so this
 *  is neither a success nor a failure, and nothing here sends it again. */
export class UnconfirmedError extends Error {
  constructor() {
    super("No answer from the server, so this may or may not have gone through.");
  }
}

/** The account changed while this read was on its way; its answer belongs to nobody on screen. */
export class SessionChangedError extends Error {
  constructor() {
    super("The account changed while this was loading.");
  }
}

/** Whether a failed write could still have reached the server. Only a refusal says it did not:
 *  a dropped connection may have lost the request or just the reply, and a 5xx may come from a
 *  proxy that had already passed the request on. */
export function mayHaveLanded(e: unknown): boolean {
  return !(e instanceof ApiError && e.status < 500);
}

/** How long a read may stay silent before the screen falls back to its saved copy. The body
 *  gets longer than the first byte because a large page on 3G is slow, not stuck. */
const FIRST_BYTE_MS = 20_000;
const BODY_MS = 120_000;
/** A write waits longer, because giving up leaves the reader unsure what happened. It also gets
 *  time to upload: planning 1,000 tasks sends about 500 kB, and 10 kB/s is worse than slow 3G. */
const WRITE_MS = 60_000;
const UPLOAD_BYTES_PER_MS = 10;

async function api<T>(path: string, init?: RequestInit): Promise<T> {
  const session = await savedSession();
  const headers: Record<string, string> = {
    ...((init?.headers as Record<string, string> | undefined) ?? {}),
  };
  if (init?.body) headers["Content-Type"] = "application/json";
  if (session) headers["Authorization"] = `Bearer ${session.token}`;
  const isRead = (init?.method ?? "GET") === "GET";
  const controller = new AbortController();
  const expire = () => {
    controller.abort();
    return isRead ? new OfflineError() : new UnconfirmedError();
  };
  const uploadMs = typeof init?.body === "string" ? init.body.length / UPLOAD_BYTES_PER_MS : 0;
  let res: Response;
  try {
    const request = fetch(`${API_BASE}${path}`, { ...init, headers, signal: controller.signal });
    res = await withDeadline(request, isRead ? FIRST_BYTE_MS : WRITE_MS + uploadMs, expire);
  } catch (e) {
    throw e instanceof UnconfirmedError ? e : new OfflineError();
  }
  if (!res.ok) {
    let message = `${res.status} ${res.statusText}`;
    try {
      const body = await withDeadline(res.json(), FIRST_BYTE_MS, expire);
      if (body?.error) message = body.error;
    } catch {
      /* keep the status line */
    }
    throw new ApiError(message, res.status);
  }
  return withDeadline(res.json() as Promise<T>, isRead ? BODY_MS : WRITE_MS, expire);
}

/** Numbers every read and every accepted task in the order they left, because on a phone the
 *  answers do not come back in that order. */
let asks = 0;
const newestReads = new Map<string, { asked: number; data: unknown; savedAt: number }>();
/** Tasks the server has accepted. A read that left before one was accepted cannot know it. */
const acceptedTasks: { at: number; projectId: string; task: Task }[] = [];

function acceptedSince(asked: number): typeof acceptedTasks {
  return acceptedTasks.filter((a) => a.at > asked);
}

type CachedReadOptions<T> = {
  /** Whether a kept copy still has the shape this version of the app draws. */
  valid: (kept: unknown) => kept is T;
  /** Adds what the server accepted after this read left. */
  catchUp?: (data: T, asked: number) => T;
};

/** A read with the offline-first posture: refresh the cache on success; on a server or
 *  network failure serve the last good payload instead of failing the screen. Auth and
 *  validation errors (4xx) are not offline conditions — they stay errors.
 *
 *  An answer overtaken by a later read of the same page gives way to that later one, both on
 *  screen and on disk, and an answer for an account that has since signed out is dropped. */
async function cachedRead<T>(
  keyOf: (keys: ReturnType<typeof cacheKeys>) => string,
  fetchFresh: () => Promise<T>,
  { valid, catchUp = (data) => data }: CachedReadOptions<T>,
): Promise<CachedRead<T>> {
  const version = sessionVersion;
  const s = await savedSession();
  if (!s) throw new OfflineError();
  const key = keyOf(cacheKeys(s.workspaceId));
  const asked = ++asks;
  const overtaken = (): CachedRead<T> | null => {
    const newest = newestReads.get(key);
    return newest && newest.asked > asked
      ? { data: catchUp(newest.data as T, newest.asked), stale: false, savedAt: newest.savedAt }
      : null;
  };
  try {
    const answer = await fetchFresh();
    if (version !== sessionVersion) throw new SessionChangedError();
    const later = overtaken();
    if (later) return later;
    const data = catchUp(answer, asked);
    const savedAt = Date.now();
    newestReads.set(key, { asked, data, savedAt });
    await writeCache(key, data);
    return { data, stale: false, savedAt };
  } catch (e) {
    if (version !== sessionVersion) throw new SessionChangedError();
    if (e instanceof ApiError && e.status < 500) throw e;
    const later = overtaken();
    if (later) return later;
    const entry = await readCache(key);
    if (version !== sessionVersion) throw new SessionChangedError();
    if (entry && valid(entry.payload)) return { data: entry.payload, stale: true, savedAt: entry.savedAt };
    throw e;
  }
}

/** The copy a cached read last kept, without asking the server. Null when there is none, or
 *  when an older version of the app wrote a shape this one cannot draw. */
async function savedCopy<T>(
  keyOf: (keys: ReturnType<typeof cacheKeys>) => string,
  valid: (kept: unknown) => kept is T,
): Promise<{ data: T; savedAt: number } | null> {
  const version = sessionVersion;
  const s = await savedSession();
  if (!s) return null;
  const entry = await readCache(keyOf(cacheKeys(s.workspaceId)));
  if (version !== sessionVersion || !entry || !valid(entry.payload)) return null;
  return { data: entry.payload, savedAt: entry.savedAt };
}

/** Remember a task the server has just accepted, here and in the saved pages, so neither a read
 *  that left earlier nor the next cold open can make it disappear again. */
async function keepAcceptedTask(projectId: string, task: Task): Promise<void> {
  acceptedTasks.push({ at: ++asks, projectId, task });
  const s = await savedSession();
  if (!s) return;
  const keys = cacheKeys(s.workspaceId);
  const board = await readCache(keys.board(projectId));
  if (board && isBoard(board.payload)) await writeCache(keys.board(projectId), withTask(board.payload, projectId, task));
  const tasks = await readCache(keys.tasks);
  if (tasks && isTasks(tasks.payload)) await writeCache(keys.tasks, withTaskInList(tasks.payload, task));
}

const DAY_MS = 86_400_000;

/** Monday 00:00 UTC of the current week, where the server starts the week strip. */
export function weekStart(now = Date.now()): number {
  const daysSinceMonday = (new Date(now).getUTCDay() + 6) % 7;
  return now - (now % DAY_MS) - daysSinceMonday * DAY_MS;
}

export type CachedRead<T> = { data: T; stale: boolean; savedAt: number };

export const client = {
  signup(): Promise<SessionResponse> {
    return api("/v1/fixture/signup", { method: "POST" });
  },

  authStart(redirectUri: string): Promise<{ url: string; redirectUri: string }> {
    return api(`/v1/auth/start?redirect_uri=${encodeURIComponent(redirectUri)}`);
  },

  authCallback(code: string, redirectUri: string, state: string): Promise<SessionResponse> {
    return api("/v1/auth/callback", { method: "POST", body: JSON.stringify({ code, redirectUri, state }) });
  },

  addTask(task: Task): Promise<{ ok: boolean }> {
    return api("/v1/tasks", { method: "POST", body: JSON.stringify(task) });
  },

  listTasks(): Promise<Task[]> {
    return api("/v1/tasks");
  },

  listProjects(): Promise<Project[]> {
    return api("/v1/projects");
  },

  board(projectId: string): Promise<Board> {
    return api(`/v1/projects/${encodeURIComponent(projectId)}`);
  },

  /** The server keys a task by its project and id, so sending the same id again updates the one
   *  row. A caller that got no answer can therefore repeat the task safely, with the same id. */
  async addProjectTask(projectId: string, task: Task): Promise<{ ok: boolean }> {
    const version = sessionVersion;
    const answer = await api<{ ok: boolean }>(`/v1/projects/${encodeURIComponent(projectId)}/tasks`, {
      method: "POST",
      body: JSON.stringify(task),
    });
    // The task is saved whether or not this device manages to note it.
    if (version === sessionVersion) await keepAcceptedTask(projectId, task).catch(() => undefined);
    return answer;
  },

  reconcile(): Promise<{ ok: boolean }> {
    return api("/v1/reconcile", { method: "POST" });
  },

  plan(request: PlanningRequest, replaceExisting = false): Promise<PlanRun> {
    return api(`/v1/plan${replaceExisting ? "?replan=1" : ""}`, {
      method: "POST",
      body: JSON.stringify(request),
    });
  },

  /** Workspace-scoped persisted blocks used to build an optimistic-concurrency replan. */
  planBlocks(): Promise<PlanBlock[]> {
    return api("/v1/plan-blocks");
  },

  capacity(plan: PlanningRequest, newClientHoursPerWeek: number): Promise<CapacityResponse> {
    return api("/v1/capacity", {
      method: "POST",
      body: JSON.stringify({ v: 1, plan, newClientHoursPerWeek }),
    });
  },

  apply(runId: string): Promise<ApplyResponse> {
    return api(`/v1/plan/${encodeURIComponent(runId)}/apply`, { method: "POST" });
  },

  reject(runId: string): Promise<{ ok: boolean }> {
    return api(`/v1/plan/${encodeURIComponent(runId)}/reject`, { method: "POST" });
  },

  undo(entryId: string): Promise<{ restored: number }> {
    return api(`/v1/plan/${encodeURIComponent(entryId)}/undo`, { method: "POST" });
  },

  today(): Promise<TodayResponse> {
    return api("/v1/today");
  },

  planningSettings(): Promise<WorkSchedule> {
    return api("/v1/settings/planning");
  },

  planningSettingsCached(): Promise<CachedPlanningSettings> {
    return cachedRead((k) => k.planningSettings, () => this.planningSettings(), { valid: isWorkSchedule });
  },

  async updatePlanningSettings(schedule: WorkSchedule): Promise<WorkSchedule> {
    const version = sessionVersion;
    const data = await api<WorkSchedule>("/v1/settings/planning", { method: "PUT", body: JSON.stringify(schedule) });
    const s = await savedSession();
    if (s && version === sessionVersion) await writeCache(cacheKeys(s.workspaceId).planningSettings, data);
    return data;
  },

  /** Today with the offline-first posture — the last good payload when the server is down. */
  todayCached(): Promise<CachedToday> {
    return cachedRead((k) => k.today, () => this.today(), { valid: isToday });
  },

  portfolio(): Promise<PortfolioResponse> {
    return api("/v1/portfolio");
  },

  /** The week strip with the offline-first posture. */
  portfolioCached(): Promise<CachedPortfolio> {
    return cachedRead((k) => k.portfolio, () => this.portfolio(), { valid: isPortfolio });
  },

  /** The project list with the offline-first posture. */
  listProjectsCached(): Promise<CachedProjects> {
    return cachedRead((k) => k.projects, () => this.listProjects(), { valid: isProjects });
  },

  /** The workspace task set with the offline-first posture. Planning is workspace-scoped,
   * even when the board visible on screen is narrowed to one project. */
  listTasksCached(): Promise<CachedTasks> {
    return cachedRead((k) => k.tasks, () => this.listTasks(), {
      valid: isTasks,
      catchUp: (tasks, asked) => acceptedSince(asked).reduce((all, a) => withTaskInList(all, a.task), tasks),
    });
  },

  /** One project's board with the offline-first posture. */
  boardCached(projectId: string): Promise<CachedBoard> {
    return cachedRead((k) => k.board(projectId), () => this.board(projectId), {
      valid: isBoard,
      catchUp: (board, asked) => acceptedSince(asked).reduce((b, a) => withTask(b, a.projectId, a.task), board),
    });
  },

  /** The kept day, only while it still is today: the server cuts its day at UTC midnight, and
   *  yesterday's schedule under a "Today" heading would be worse than a short wait. */
  async todaySaved(): Promise<TodayResponse | null> {
    const kept = await savedCopy((k) => k.today, isToday);
    return kept?.data.date === new Date().toISOString().slice(0, 10) ? kept.data : null;
  },

  async projectsSaved(): Promise<Project[] | null> {
    return (await savedCopy((k) => k.projects, isProjects))?.data ?? null;
  },

  async boardSaved(projectId: string): Promise<Board | null> {
    return (await savedCopy((k) => k.board(projectId), isBoard))?.data ?? null;
  },

  /** The kept strip, only while its week lasts: on Monday last week's bars would all pile up at
   *  the left edge of the new one. */
  async portfolioSaved(): Promise<PortfolioResponse | null> {
    const kept = await savedCopy((k) => k.portfolio, isPortfolio);
    return kept && kept.savedAt >= weekStart() ? kept.data : null;
  },

  summary(): Promise<SummaryResponse> {
    return api("/v1/summary", { method: "POST", body: "{}" });
  },

  registerDevice(token: string): Promise<{ ok: boolean }> {
    return api("/v1/devices", { method: "POST", body: JSON.stringify({ token, platform: "expo" }) });
  },

  unregisterDevice(token: string): Promise<{ ok: boolean }> {
    return api("/v1/devices", { method: "DELETE", body: JSON.stringify({ token, platform: "expo" }) });
  },
};
