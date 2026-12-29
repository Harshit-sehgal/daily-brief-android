import { describe, expect, it } from "vitest";
import { calendarDue as due } from "./calendar-due";

const MIN = 60_000;
const calendarDue = (now: number, lastSyncAt: number | null, askedAt: number | null) => due(10 * MIN, now, lastSyncAt, askedAt);
const now = Date.UTC(2026, 9, 5, 9, 0);

describe("calendarDue", () => {
  it("reads a calendar never read, or read over ten minutes ago", () => {
    expect(calendarDue(now, null, null)).toBe(true);
    expect(calendarDue(now, now - 11 * MIN, null)).toBe(true);
    expect(calendarDue(now, now - 11 * MIN, now - 11 * MIN)).toBe(true);
  });

  it("leaves one alone that was read a moment ago, here or on another device", () => {
    expect(calendarDue(now, now - 9 * MIN, null)).toBe(false);
    expect(calendarDue(now, now + 2_000, null)).toBe(false); // the server a little ahead
  });

  it("reads once, not for ever, on a device whose clock is ahead", () => {
    const server = now - 60 * MIN;
    expect(calendarDue(now, server, null)).toBe(true);
    expect(calendarDue(now + 1_000, server + 1_000, now)).toBe(false);
    expect(calendarDue(now + 11 * MIN, server + 1_000, now)).toBe(true);
  });

  it("still reads on a device whose clock is behind", () => {
    const server = now + 60 * MIN;
    expect(calendarDue(now, server, null)).toBe(true);
    expect(calendarDue(now + 1_000, server + 1_000, now)).toBe(false);
  });

  it("is not held up by a clock that was put right meanwhile", () => {
    expect(calendarDue(now, now - 11 * MIN, now + 60 * MIN)).toBe(true);
  });
});
