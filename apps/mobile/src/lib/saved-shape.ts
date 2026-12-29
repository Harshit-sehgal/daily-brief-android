import type { Board, PortfolioResponse, Project, Task, TodayResponse, WorkSchedule } from "./types";

/** Whether a page kept on the device still has the shape the screens draw.
 *
 *  A kept page may have been written by an older version of the app, and it is drawn before the
 *  server can replace it. One missing list would therefore crash the screen at every open, with
 *  no way out but reinstalling. These checks cover what the screens read, no more: a page that
 *  fails is treated as never saved. */

type Fields = Record<string, unknown>;

const isObject = (v: unknown): v is Fields => typeof v === "object" && v !== null && !Array.isArray(v);
const isText = (v: unknown): v is string => typeof v === "string";
const isNumber = (v: unknown): v is number => typeof v === "number" && Number.isFinite(v);
const listOf = (v: unknown, each: (item: Fields) => boolean): boolean =>
  Array.isArray(v) && v.every((item) => isObject(item) && each(item));

const task = (t: Fields) =>
  isText(t.id) && isText(t.title) && (t.effortMinutes == null || isNumber(t.effortMinutes));
const project = (p: Fields) => isText(p.id) && isText(p.name);
const event = (e: Fields) =>
  isText(e.id) && isText(e.title) && isText(e.source) && isNumber(e.startTime) && isNumber(e.endTime);
const span = (b: Fields) => isNumber(b.startAt) && isNumber(b.endAt);

export function isTasks(v: unknown): v is Task[] {
  return listOf(v, task);
}

export function isProjects(v: unknown): v is Project[] {
  return listOf(v, project);
}

export function isBoard(v: unknown): v is Board {
  return (
    isObject(v) &&
    isObject(v.project) &&
    project(v.project) &&
    listOf(v.stages, (s) => isText(s.id) && isText(s.name)) &&
    isTasks(v.tasks)
  );
}

export function isToday(v: unknown): v is TodayResponse {
  return (
    isObject(v) &&
    isText(v.date) &&
    isNumber(v.freeMinutes) &&
    listOf(v.events, event) &&
    listOf(
      v.blocks,
      (b) => isText(b.id) && isText(b.title) && span(b) && (b.projectName == null || isText(b.projectName)),
    ) &&
    listOf(
      v.conflicts,
      (c) =>
        isObject(c.first) && isText(c.first.title) && isObject(c.second) && isText(c.second.title) && isNumber(c.overlapMs),
    )
  );
}

export function isPortfolio(v: unknown): v is PortfolioResponse {
  return (
    isObject(v) &&
    isText(v.note) &&
    listOf(
      v.rows,
      (r) => isText(r.projectId) && isText(r.projectName) && listOf(r.weekBlocks, (b) => isText(b.itemId) && span(b)),
    )
  );
}

export function isWorkSchedule(v: unknown): v is WorkSchedule {
  return (
    isObject(v) &&
    isText(v.id) &&
    isText(v.timeZoneId) &&
    listOf(v.windows, (w) => isNumber(w.startMinute) && isNumber(w.endMinute))
  );
}
