package com.example.server

import com.example.contract.PlanningResult

/**
 * The plans worth remembering, and no more. Every question carries its own "now", so an
 * answer is only ever asked for again within the same few minutes; keeping all of them held
 * about 25 KB for each plan of a 100-task notebook until the server ran out of memory.
 *
 * Forgetting one costs a recomputation and nothing else: Apply and Undo read the run and its
 * proposals from the database, never from here.
 */
internal class RecentPlans(
  private val held: MutableMap<String, PlanningResult>,
  private val maxLines: Int = MAX_LINES,
) {
  /** Lines per key, least recently used first. Its monitor guards [held] and [lines] too. */
  private val linesByKey = LinkedHashMap<String, Int>(16, 0.75f, true)
  private var lines = 0

  fun getOrPut(key: String, plan: () -> PlanningResult): PlanningResult {
    // Planned outside the lock: a big board takes a while, and others must not wait for it.
    val result = recall(key) ?: plan()
    remember(key, result)
    return result
  }

  private fun recall(key: String): PlanningResult? =
    synchronized(linesByKey) {
      linesByKey[key] // counts as a use
      held[key]
    }

  private fun remember(key: String, result: PlanningResult) =
    synchronized(linesByKey) {
      if (held.putIfAbsent(key, result) != null) return@synchronized
      // Counted by line, not by plan: one board of 5,000 tasks weighs as much as 250 small ones.
      val size = 1 + result.proposals.size + result.unplaced.size
      linesByKey[key] = size
      lines += size
      while (lines > maxLines && linesByKey.size > 1) {
        val oldest = linesByKey.entries.first()
        linesByKey.remove(oldest.key)
        held.remove(oldest.key)
        lines -= oldest.value
      }
    }

  companion object {
    /** About 10 MB, or the last 400 plans of a 100-task notebook. */
    const val MAX_LINES = 40_000
  }
}
