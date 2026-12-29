"use client";

import { createContext, useCallback, useContext, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { createPortal } from "react-dom";
import { longDate } from "@/lib/format";

/*
 * Carrying a task to a day, like moving a sticky note across a planner page.
 *
 * Built on pointer events rather than HTML drag-and-drop, which phones do not give
 * a finger: a mouse picks a row up after a few pixels of movement; a finger picks it
 * up after a short press, so an ordinary swipe still scrolls the page. While a row
 * is held the page scrolls itself near the top and bottom edges, Escape puts it
 * back, and anything marked `data-drop-day` underneath the pointer is the target.
 *
 * Dragging is never the only way: every row also has a "Place on…" choice
 * (WCAG 2.5.7), which calls the same `place` as a drop.
 */

export type Carried = { id: string; title: string };
type Place = { x: number; y: number };

/*
 * What a page may read about a carry comes in two parts, by how often it changes. A hand
 * moves on every frame, a list has a row for every task, and each used to be drawn again
 * for the other: one move redrew the whole inbox. Now a move only slides the slip, a new
 * day under it redraws the days, and the rows hear only of a pick-up and a drop.
 */
type Carry = {
  /** The task in the hand. */
  carriedId: string | null;
  /** Starts watching a press for a carry. `fromControl` lets a row's own title button
   *  (a phone's tap target) start one; other controls inside a row never do. */
  begin: (e: React.PointerEvent, item: Carried, fromControl?: boolean) => void;
  /** True for a moment after a drag ends, so the release is not also read as a tap. */
  justDropped: () => boolean;
};
type Target = {
  carrying: boolean;
  /** The day under the hand. */
  over: number | null;
  /** The day a drop or a "Place on…" choice last asked for, until its answer is on the page. */
  placing: number | null;
};

const CarryContext = createContext<Carry | null>(null);
const TargetContext = createContext<Target | null>(null);

/** For a row that can be carried. */
export function useCarry(): Carry | null {
  return useContext(CarryContext);
}

/** For a day something can be dropped on. */
export function useDropTarget(): Target | null {
  return useContext(TargetContext);
}

const LONG_PRESS_MS = 380;
const EDGE = 96;

/** Keeps the slip on screen at its own width: a finger's slip is centred over it, a
 *  mouse's sits to the right of the pointer until the edge pushes it back. */
function ghostLeft(x: number, touch: boolean): number {
  const half = 150;
  if (touch) return Math.min(Math.max(x, half + 8), window.innerWidth - half - 8);
  return Math.min(x, window.innerWidth - 2 * half - 24);
}

export function CarryToDay({ onPlace, children }: { onPlace: (taskId: string, day: number) => Promise<void> | void; children: React.ReactNode }) {
  const [held, setHeld] = useState<{ item: Carried; touch: boolean } | null>(null);
  const [over, setOver] = useState<number | null>(null);
  const [placing, setPlacing] = useState<number | null>(null);
  const lastDrop = useRef(0);
  // Where the slip is. Written straight to the element: it changes on every frame of a
  // carry, and nothing else on the page depends on it.
  const slip = useRef<HTMLDivElement>(null);
  const hand = useRef<Place & { touch: boolean }>({ x: 0, y: 0, touch: false });
  const moveSlip = useCallback(() => {
    if (!slip.current) return;
    slip.current.style.left = `${ghostLeft(hand.current.x, hand.current.touch)}px`;
    slip.current.style.top = `${hand.current.y}px`;
  }, []);
  // The slip has just been drawn for the first time: put it under the hand before it is seen.
  useLayoutEffect(moveSlip, [held, moveSlip]);
  const onPlaceRef = useRef(onPlace);
  useEffect(() => {
    onPlaceRef.current = onPlace;
  }, [onPlace]);

  const place = useCallback((taskId: string, day: number) => {
    setPlacing(day);
    Promise.resolve(onPlaceRef.current(taskId, day)).finally(() => setPlacing(null));
  }, []);

  const begin = useCallback(
    (e: React.PointerEvent, item: Carried, fromControl = false) => {
      if (e.button !== 0) return;
      // Controls inside a row (its menus) keep their own clicks.
      if (!fromControl && (e.target as HTMLElement).closest("button, a, input, select, .menu")) return;
      const touch = e.pointerType !== "mouse";
      const sx = e.clientX;
      const sy = e.clientY;
      let x = sx;
      let y = sy;
      let active = false;
      let over: number | null = null;
      let frame = 0;

      const hit = () => {
        const el = document.elementFromPoint(x, y)?.closest<HTMLElement>("[data-drop-day]");
        over = el ? Number(el.dataset.dropDay) : null;
      };
      const show = () => {
        hand.current = { x, y, touch };
        moveSlip();
        setOver(over); // the same day again is not a change, and draws nothing
      };
      const scroll = () => {
        frame = requestAnimationFrame(() => {
          const bottom = window.innerHeight - EDGE - 40; // above a phone's bottom bar
          const dy = y < EDGE ? -Math.ceil((EDGE - y) / 5) : y > bottom ? Math.ceil((y - bottom) / 5) : 0;
          if (dy !== 0) {
            window.scrollBy(0, dy);
            hit();
            show();
          }
          scroll();
        });
      };
      const activate = () => {
        active = true;
        document.body.classList.add("is-carrying");
        navigator.vibrate?.(12);
        setHeld({ item, touch });
        hit();
        show();
        scroll();
      };
      const timer = touch ? window.setTimeout(activate, LONG_PRESS_MS) : 0;

      const move = (ev: PointerEvent) => {
        x = ev.clientX;
        y = ev.clientY;
        if (!active) {
          const moved = Math.hypot(x - sx, y - sy);
          if (touch && moved > 10) finish(false); // a swipe: let the page scroll
          else if (!touch && moved > 5) activate();
          return;
        }
        hit();
        show();
      };
      // Once a finger has picked something up, its movement carries, not scrolls.
      const holdPage = (ev: TouchEvent) => {
        if (active) ev.preventDefault();
      };
      const onKey = (ev: KeyboardEvent) => {
        if (ev.key === "Escape") finish(false);
      };
      const up = () => finish(true);
      const cancel = () => finish(false);

      function finish(drop: boolean) {
        window.clearTimeout(timer);
        cancelAnimationFrame(frame);
        window.removeEventListener("pointermove", move);
        window.removeEventListener("pointerup", up);
        window.removeEventListener("pointercancel", cancel);
        window.removeEventListener("touchmove", holdPage);
        window.removeEventListener("keydown", onKey);
        document.body.classList.remove("is-carrying");
        if (!active) return;
        lastDrop.current = Date.now();
        setHeld(null);
        setOver(null);
        if (drop && over !== null) place(item.id, over);
      }

      window.addEventListener("pointermove", move);
      window.addEventListener("pointerup", up);
      window.addEventListener("pointercancel", cancel);
      window.addEventListener("touchmove", holdPage, { passive: false });
      window.addEventListener("keydown", onKey);
    },
    [place, moveSlip],
  );

  const justDropped = useCallback(() => Date.now() - lastDrop.current < 450, []);

  const carriedId = held?.item.id ?? null;
  const carry = useMemo(() => ({ carriedId, begin, justDropped }), [carriedId, begin, justDropped]);
  const carrying = held !== null;
  const target = useMemo(() => ({ carrying, over, placing }), [carrying, over, placing]);

  return (
    <CarryContext.Provider value={carry}>
      <TargetContext.Provider value={target}>
        {children}
        {held &&
          createPortal(
            // Under a finger the note rides above the fingertip, where it can be seen.
            <div ref={slip} className={held.touch ? "carry-ghost is-touch" : "carry-ghost"} aria-hidden="true">
              <span className="carry-title">{held.item.title}</span>
              <span className="carry-hint">{over !== null ? `Pencil it in on ${longDate(over)}` : "Drop it on a day"}</span>
            </div>,
            document.body,
          )}
      </TargetContext.Provider>
    </CarryContext.Provider>
  );
}
