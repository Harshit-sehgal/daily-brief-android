package com.example.ui.viewmodel

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Runs the planner away from the main thread, one request at a time.
 *
 * While the planner ran *on* the main thread the frozen screen quietly guaranteed two things: a
 * second tap could not start a second plan, and nothing could be edited between reading the plan and
 * showing the answer. A responsive screen guarantees neither, so they are stated here instead.
 *
 * [request] must be called from the thread [scope] dispatches to.
 */
internal class PlanningLane(
  private val scope: CoroutineScope,
  private val worker: CoroutineDispatcher = Dispatchers.Default,
) {
  private var active: Job? = null
  private var activeKey: String? = null

  /**
   * Asking for the same thing twice is one request, or its dialog would open again after being
   * dismissed. Asking for something else replaces the request in flight: the last tap wins.
   */
  fun request(key: String, work: suspend () -> Unit) {
    if (active?.isActive == true) {
      if (activeKey == key) return
      active?.cancel()
    }
    activeKey = key
    active = scope.launch { work() }
  }

  /**
   * Runs [work] on what [read] sees, and again if that changed meanwhile, so an answer describes
   * the plan on screen. Bounded, because a plan edited without pause must still get an answer;
   * applying one validates every block against the database regardless.
   */
  suspend fun <I, R> compute(read: () -> I, work: (I) -> R): R {
    var input = read()
    var attempt = 1
    while (true) {
      val current = input
      val result = withContext(worker) { work(current) }
      input = read()
      if (input == current || attempt == MAX_ATTEMPTS) return result
      attempt += 1
    }
  }

  internal companion object {
    const val MAX_ATTEMPTS = 3
  }
}
