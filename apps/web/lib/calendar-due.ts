/* When the notebook reads the calendar again by itself. */

/**
 * Whether the calendar was last read long enough ago. `lastSyncAt` is the server's time and
 * `now` this device's, and the two need not agree: on a device whose clock ran further
 * ahead than `every` a fresh read looked old at once, and an open notebook read the calendar
 * again and again for as long as it was open. So this page's own last read, by its own clock,
 * counts too; and a last read that lies in the future says only that the clocks differ.
 */
export function calendarDue(every: number, now: number, lastSyncAt: number | null, askedAt: number | null): boolean {
  const recent = (at: number | null) => at !== null && Math.abs(now - at) < every;
  return !recent(lastSyncAt) && !recent(askedAt);
}
