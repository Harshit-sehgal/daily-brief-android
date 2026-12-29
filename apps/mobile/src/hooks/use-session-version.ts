import { useSyncExternalStore } from "react";

import { currentSessionVersion, onSessionChange } from "@/lib/api";

/** A number that changes at every sign-in and sign-out, for use as a screen's key. */
export function useSessionVersion(): number {
  return useSyncExternalStore(onSessionChange, currentSessionVersion, currentSessionVersion);
}
