import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { clearSession, client, saveSession } from "./api";

function storage(): Storage {
  const held = new Map<string, string>();
  return {
    getItem: (k: string) => held.get(k) ?? null,
    setItem: (k: string, v: string) => void held.set(k, v),
    removeItem: (k: string) => void held.delete(k),
    clear: () => held.clear(),
    key: (i: number) => [...held.keys()][i] ?? null,
    get length() {
      return held.size;
    },
  };
}

/** Another tab, or the browser opened again: its own sessionStorage, the same localStorage. */
const openTab = (localStorage: Storage) => vi.stubGlobal("window", { localStorage, sessionStorage: storage() });

const fetched = vi.fn();
const sentToken = () => (fetched.mock.lastCall?.[1].headers as Record<string, string>)["X-DailyBrief-CSRF"];

describe("the token a write carries", () => {
  let device: Storage;
  beforeEach(() => {
    device = storage();
    openTab(device);
    fetched.mockReset().mockImplementation(async () => new Response("{}"));
    vi.stubGlobal("fetch", fetched);
  });
  afterEach(() => vi.unstubAllGlobals());

  it("is still there when the notebook is opened again", async () => {
    saveSession({ workspaceId: "w1", csrfToken: "signed" });
    openTab(device);
    await client.patchTask("t1", { completed: true });
    expect(sentToken()).toBe("signed");
  });

  it("is shared by a tab that has held it since before it moved", async () => {
    window.sessionStorage.setItem("dailybrief.csrf", "older");
    await client.patchTask("t1", { completed: true });
    expect(sentToken()).toBe("older");
    openTab(device);
    await client.patchTask("t1", { completed: false });
    expect(sentToken()).toBe("older");
  });

  it("goes with the session", async () => {
    window.sessionStorage.setItem("dailybrief.csrf", "older");
    saveSession({ workspaceId: "w1", csrfToken: "signed" });
    clearSession();
    await client.patchTask("t1", { completed: true });
    expect(sentToken()).toBeUndefined();
    expect(device.length).toBe(0);
  });

  it("is not sent with a read", async () => {
    saveSession({ workspaceId: "w1", csrfToken: "signed" });
    await client.listTasks();
    expect(sentToken()).toBeUndefined();
  });
});
