---
name: prove-change
description: Stress-test a fix, review a diff or investigate regressions after overlapping PRs. Use when asked for a correctness pass, review or proof that a test catches a bug.
---

Respect the scope. For review alone, give findings without editing. For repair, verify the fix.

1. Trace the changed path from the user's action to visible or persisted state. Identify the invariant, the actual callers and any sibling implementations. Read relevant nearby changes if available.
2. Pick the smallest realistic counterexample. For queues, expire a lease while waiting. For UI, resolve an old request last or navigate mid-load. For writes, retry after a lost response. For sync, restart offline and reconnect. Select relevant cases only.
3. Make the test prove it reached the boundary. Check that options pass through, fixture size crosses the limit and the real path was exercised. A final result alone can hide excessive work or duplicate side effects.
4. Where safe, run the regression test against the old implementation in isolation, then against the fix. Confirm the expected failure reason. Never reset a user's working tree. If a negative control is infeasible, explain what the positive test actually proves.
5. Inspect interactions across changed files, pending edits and related PRs. When useful and authorized, test a disposable combined tree. A clean merge alone gives no behavioral guarantee.
6. Recheck the final diff. Lead a review with concrete findings ordered by impact, file and line, triggering sequence and consequence. For a fix, summarize the failing case, passing check and residual risk. Distinguish observed failures from hypotheses.
