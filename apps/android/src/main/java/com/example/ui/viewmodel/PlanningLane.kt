package com.example.ui.viewmodel

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Runs the planner away from the main thread, one request at a time.
 *
 * While the planner ran *on* the main thread the frozen screen quietly guaranteed two things: a
 * second tap could not start a second plan, and nothing could be edited between reading the plan and
 * showing the answer. A responsive screen guarantees neither, so they are stated here instead.
 *
 * [request] and [cancel] must be called from the thread [scope] dispatches to. The planner cannot be
 * interrupted once it has started, so the default worker is one thread wide: a request that was
 * replaced finishes unseen before its replacement starts, rather than beside it.
 */
internal class PlanningLane(
  private val scope: CoroutineScope,
  private val worker: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
) {
  private var active: Job? = null
  private var activeKey: String? = null

  /**
   * Asking for the same thing twice is one request, or its dialog would open again after being
   * dismissed. Asking for something else replaces the request in flight: the last tap wins. The
   * [key] therefore names everything that makes two questions different, the board included.
   */
  fun request(key: String, work: suspend () -> Unit) {
    if (active?.isActive == true && activeKey == key) return
    cancel()
    activeKey = key
    active = scope.launch { work() }
  }

  /** After this returns, the request in flight can no longer show an answer or an error. */
  fun cancel() {
    active?.cancel()
  }

  /**
   * Runs [work] on what [read] sees, and again if that changed meanwhile, so an answer describes
   * the plan on screen. Bounded, because a plan edited without pause must still get an answer;
   * applying one validates every block against the database regardless.
   */
  suspend fun <I, R> compute(read: suspend () -> I, work: (I) -> R): R {
    var input = read()
    var attempt = 1
    while (true) {
      val current = input
      val result =
        try {
          withContext(worker) { work(current) }
        } catch (e: Exception) {
          // A failure outranks cancellation when withContext returns, and nobody is waiting for it.
          currentCoroutineContext().ensureActive()
          throw e
        }
      input = read()
      if (input == current || attempt == MAX_ATTEMPTS) return result
      attempt += 1
    }
  }

  internal companion object {
    const val MAX_ATTEMPTS = 3
  }
}

/**
 * The rows on show, once they are [boardId]'s: just after a switch the flow still holds the rows of
 * the board that was left. Stops waiting if the person leaves [boardId], whose rows then never come.
 */
internal suspend fun <T> StateFlow<List<T>>.rowsOf(
  boardId: String,
  activeBoardId: StateFlow<String?>,
  boardOf: (T) -> String,
): List<T> =
  combine(activeBoardId) { rows, active ->
      rows.takeIf { active != boardId || it.all { row -> boardOf(row) == boardId } }
    }
    .first { it != null }
    .orEmpty()
