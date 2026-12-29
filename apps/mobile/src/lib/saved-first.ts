/** How a screen opens on a poor connection: the page kept on this device first, the server's
 *  answer over it when it arrives. Kept free of React and Expo so the ordering is testable. */

/** Start the server read, show the kept copy while it runs, and hand back the server's answer.
 *  The kept copy is shown before the answer is returned, so an old page can never land on
 *  top of a new one, and a kept copy that will not read is simply not shown. */
export async function savedThenFresh<S, F>(
  saved: () => Promise<S | null>,
  fresh: () => Promise<F>,
  show: (copy: S) => void,
): Promise<F> {
  const answer = fresh();
  // The answer may fail while the kept copy is still being read; the caller sees it below.
  answer.catch(() => undefined);
  const copy = await saved().catch(() => null);
  if (copy !== null) show(copy);
  return answer;
}

/** Give up on a promise that never settles. React Native's network stack has no timeout of
 *  its own, so a link that goes quiet with the socket still open would otherwise hold a screen
 *  on its spinner for good. */
export function withDeadline<T>(work: Promise<T>, ms: number, onExpire: () => Error): Promise<T> {
  return new Promise<T>((resolve, reject) => {
    const timer = setTimeout(() => reject(onExpire()), ms);
    work.then(resolve, reject).finally(() => clearTimeout(timer));
  });
}
