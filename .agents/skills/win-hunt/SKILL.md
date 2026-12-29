---
name: win-hunt
description: Run a 10WH (10x Win Hunt) or investigate latency, memory, freezes, battery use or excessive work. Use for performance requests with a measurable user outcome.
---

1. Identify who waits and for what. Choose a primary metric, one correctness invariant and a resource that could get worse. Inspect the current code and existing benchmarks. For an open hunt, rank plausible targets by frequency, impact, confidence and risk. Start with the strongest evidence.
2. Reproduce on the unchanged version with a typical case and a realistic stress case. Record the revision, device/runtime, build type, input size, cache state, and where timing starts and stops. Use disposable fixtures. Keep the baseline separate from user edits.
3. Trace the bottleneck. Check repeated reads, whole-list renders, redundant updates, queue waits and blocking calls where relevant. Change one cause at a time. Verify identical outputs and freshness, including any deferred work.
4. Repeat comparable trials on both versions. Alternate order where practical. Separate cold and warm runs. Report sample counts, medians and ranges. Flag noisy results. For positive lower-is-better times divide baseline median by new median. Never turn a crash, timeout, zero, operation count or a different workload into a latency ratio. Report failures alongside timings.
5. Test the change under a counterexample such as cancellation, stale state, retry, competing workers or a large input. Check whether work moved to startup, memory, idle wakeups or a later interaction. Fix regressions and rerun affected checks. Keep independent wins separable.
6. Report who benefits, before and after, risk and unmeasured cases. If measurement is blocked, give the exact runnable check and label predictions. Do not claim a target was met on a proxy metric.

For paired durations only (separate elapsed and CPU time), run `python3 <skill-directory>/scripts/compare.py timings.csv`. Use the exact header `case,context,before_ms,after_ms`. Each row pairs the same action and workload in milliseconds. Repeat rows for trials. Split devices, sizes, cache states and build modes in context. Record crash, timeout, error, blocked or skipped in place of missing numbers. Use --medians only for precomputed medians. Keep source trial counts with the report. Review every slower or incomplete row. Report the biggest drawback alongside the strongest win. Ratios are descriptive, not proof of causation.
