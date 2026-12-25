import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { client } from "./api";

const asked: string[] = [];

beforeEach(() => {
  asked.length = 0;
  const store = { getItem: () => null, setItem: () => undefined, removeItem: () => undefined };
  vi.stubGlobal("window", { localStorage: store, sessionStorage: store });
  vi.stubGlobal("fetch", async (url: string, init?: RequestInit) => {
    asked.push(`${init?.method ?? "GET"} ${url.slice(url.indexOf("/v1/"))}`);
    return new Response("{}", { status: 200, headers: { "Content-Type": "application/json" } });
  });
});
afterEach(() => vi.unstubAllGlobals());

test("the read every page waits for does not ask for a payment link", async () => {
  await client.billing();
  expect(asked).toEqual(["GET /v1/billing?checkout=0"]);
});

test("the payment link is asked for on its own", async () => {
  await client.checkout();
  expect(asked).toEqual(["POST /v1/billing/checkout"]);
});
