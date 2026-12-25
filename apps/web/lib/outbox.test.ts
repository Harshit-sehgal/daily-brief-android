import { describe, expect, it } from "vitest";
import { ApiError } from "./api";
import { refused } from "./outbox";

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
