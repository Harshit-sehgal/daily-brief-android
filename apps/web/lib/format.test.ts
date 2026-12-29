import { afterEach, describe, expect, it, vi } from "vitest";
import { clock, longDate, shortDate, weekday, weekRange } from "./format";

const zone = process.env.TZ;
afterEach(() => {
  process.env.TZ = zone;
  vi.restoreAllMocks();
});

/** What the pages printed before formatters were kept: one built for every call. */
const plain = {
  clock: (ms: number) => new Date(ms).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", hour12: false }),
  weekday: (ms: number, style: "long" | "short" | "narrow") => new Date(ms).toLocaleDateString([], { weekday: style }),
  longDate: (ms: number) => new Date(ms).toLocaleDateString([], { weekday: "long", day: "numeric", month: "long" }),
  shortDate: (ms: number) => new Date(ms).toLocaleDateString([], { day: "numeric", month: "short" }),
};

describe("dates and times", () => {
  it.each(["Asia/Kolkata", "America/New_York", "Pacific/Kiritimati", "Pacific/Pago_Pago", "Australia/Lord_Howe"])(
    "print the reader's own day in %s, across midnights and clock changes",
    (tz) => {
      process.env.TZ = tz;
      // Every 7h 13m through a year, so both clock changes and every hour are crossed.
      for (let ms = Date.UTC(2026, 0, 1); ms < Date.UTC(2027, 0, 2); ms += 433 * 60_000) {
        expect(clock(ms)).toBe(plain.clock(ms));
        expect(weekday(ms, "short")).toBe(plain.weekday(ms, "short"));
        expect(weekday(ms, "narrow")).toBe(plain.weekday(ms, "narrow"));
        expect(longDate(ms)).toBe(plain.longDate(ms));
        expect(shortDate(ms)).toBe(plain.shortDate(ms));
      }
    },
  );

  it("follow the reader into another time zone without a reload", () => {
    const noonInDelhi = Date.UTC(2026, 9, 5, 6, 30);
    process.env.TZ = "Asia/Kolkata";
    expect(clock(noonInDelhi)).toBe("12:00");
    process.env.TZ = "Asia/Tokyo";
    expect(clock(noonInDelhi)).toBe("15:30");
  });

  it("keep one formatter however many rows are drawn", () => {
    const now = Date.UTC(2026, 9, 5, 6, 30);
    const draw = () => [clock(now), weekday(now), shortDate(now), longDate(now), weekRange(now)];
    draw();
    const built = vi.spyOn(Intl, "DateTimeFormat");
    const viaDate = vi.spyOn(Date.prototype, "toLocaleDateString");
    for (let i = 0; i < 100; i++) draw();
    expect(built).not.toHaveBeenCalled();
    expect(viaDate).not.toHaveBeenCalled();
  });
});
