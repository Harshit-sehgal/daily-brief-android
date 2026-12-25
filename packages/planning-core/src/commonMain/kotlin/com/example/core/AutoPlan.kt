package com.example.core

import com.example.data.model.PlanBlock
import com.example.data.model.PlanDependency
import com.example.data.model.PlanDependencyType
import com.example.data.model.PlanItem
import com.example.data.model.PlanPriority

/** One proposed block, with the sentence that justifies it. */
data class PlanProposal(
  val itemId: String,
  val startAt: Long,
  val endAt: Long,
  val reason: String,
)

/** A task the planner would not place, and why. Never a silent omission. */
data class UnplacedTask(val itemId: String, val reason: String)

data class AutoPlanResult(
  val proposals: List<PlanProposal>,
  val unplaced: List<UnplacedTask>,
  val explanation: String,
) {
  val isEmpty: Boolean
    get() = proposals.isEmpty()
}

/**
 * How a task's due date limits the planner. Defaults to [HARD]: the engine only proposes work
 * that ends before `dueAt`, and names whatever does not fit — "know what you can commit to
 * before you commit to it". [SOFT] preserves the old behaviour of planning past a deadline, but
 * never claims the work is "ahead of its due date" when it is not.
 */
enum class DeadlinePolicy {
  SOFT,
  HARD,
}

/**
 * A proposal, never a decision.
 *
 * Auto-planning is the feature most able to destroy trust, because it moves a person's week while
 * they are not looking. So this engine is pure and writes nothing: it returns blocks it *would*
 * create, each with the reason it chose that slot, and the caller shows them before anything is
 * committed. Everything it cannot justify it refuses and names — a task with no stated effort is
 * reported as unplaceable rather than given an invented duration, and a dependency type it does
 * not yet schedule around is said out loud instead of ignored. The greedy places candidates in
 * a dependency-topological order, so a successor is never offered a slot before its predecessor
 * has one.
 *
 * It never touches existing blocks, fixed commitments, locked work, or time that has already passed.
 */
object AutoPlan {
  fun propose(
    items: List<PlanItem>,
    blocks: List<PlanBlock>,
    fixedCommitments: List<WorkingInterval>,
    dependencies: List<PlanDependency>,
    schedule: WorkingCalendarSpec,
    /**
     * Per-project working schedules, keyed by wire id. When non-empty, every item is placed
     * inside [scheduleIdByItemId]'s schedule (falling back to [schedule]) instead of the one
     * global calendar: a task assigned to a weekend schedule gets weekend working time, and
     * the contract promise that a proposal's startAt sits inside the *item's* working
     * interval holds.
     */
    schedules: Map<String, WorkingCalendarSpec> = emptyMap(),
    /** Item id → schedule id; only read when [schedules] is non-empty. */
    scheduleIdByItemId: Map<String, String> = emptyMap(),
    rangeStartMs: Long,
    rangeEndMs: Long,
    nowMs: Long,
    /**
     * Task IDs to attempt in this exact order. Empty means the planner's own order: soonest due,
     * then most urgent, then the plan's order. A scenario passes its ordering here rather than
     * editing the tasks to fake one.
     */
    preferredOrder: List<String> = emptyList(),
    deadlinePolicy: DeadlinePolicy = DeadlinePolicy.HARD,
  ): AutoPlanResult {
    if (rangeEndMs <= rangeStartMs) {
      return AutoPlanResult(emptyList(), emptyList(), "That range ends before it starts.")
    }
    val active = items.filter { it.archivedAt == null && !it.isMilestone }
    val byId = active.associateBy(PlanItem::id)
    val scheduledMinutes =
      blocks.groupBy(PlanBlock::planItemId).mapValues { (_, list) ->
        list.sumOf { ((it.endAt - it.startAt) / 60_000L).toInt() }
      }

    val preferredPosition = mutableMapOf<String, Int>()
    preferredOrder.forEachIndexed { index, id ->
      if (id !in preferredPosition) preferredPosition[id] = index
    }

    val unplaced = mutableListOf<UnplacedTask>()
    val candidates =
      active
        .filter { it.progress < 100 }
        .filter { item ->
          when {
            item.locked -> {
              unplaced += UnplacedTask(item.id, "Locked, so the planner left it alone.")
              false
            }
            item.effortMinutes == null -> {
              unplaced +=
                UnplacedTask(item.id, "No effort stated, and a guessed duration is not a plan.")
              false
            }
            (scheduledMinutes[item.id] ?: 0) >= item.effortMinutes -> false
            else -> true
          }
        }
        // Deterministic order: a caller's explicit order first, then what is due soonest, then
        // what is most urgent, then the plan's own order.
        .sortedWith(
          compareBy<PlanItem> { item -> preferredPosition[item.id] ?: Int.MAX_VALUE }
            .thenBy { it.dueAt ?: Long.MAX_VALUE }
            .thenBy { priorityOrder(it.priority) }
            .thenBy { it.rank }
            .thenBy { it.id }
        )

    // A successor must not be considered before its predecessors have something scheduled: the
    // greedy's only way to honour a link is the bounds the predecessor already placed, so the
    // candidate order is a topological sort of the dependency graph. Among simultaneously ready
    // tasks the deterministic comparator above still decides, and a cycle (which the app's
    // DependencyManager prevents from being created) falls back to the comparator order rather
    // than hanging or dropping work. A predecessor outside the candidates — completed, locked,
    // no effort — contributes no edge: the placement loop still honours its bound if its blocks
    // are known, and otherwise says nothing rather than inventing a time.
    val successorLists = mutableMapOf<String, MutableList<String>>()
    val indegree = mutableMapOf<String, Int>()
    val candidateIds = candidates.mapTo(mutableSetOf()) { it.id }
    dependencies.forEach { dependency ->
      if (dependency.predecessorId in candidateIds && dependency.successorId in candidateIds) {
        indegree[dependency.successorId] = (indegree[dependency.successorId] ?: 0) + 1
        successorLists.getOrPut(dependency.predecessorId) { mutableListOf() } +=
          dependency.successorId
      }
    }
    val orderedCandidates = dependencyOrder(candidates, indegree, successorLists)

    // Generalized precedence, the same translation CriticalPathEngine uses: every dependency
    // becomes successor-start >= predecessor-anchor + offset. FS anchors on the predecessor's
    // finish, SS on its start; FF and SF subtract the successor's own duration because they
    // bound its finish, and the planner places a task's whole stated effort, so that bound is
    // exact. A predecessor with nothing scheduled yet contributes no bound — the greedy cannot
    // honour a link to a task it has not placed, and says nothing rather than inventing a time.
    val startByItem = mutableMapOf<String, Long>()
    val finishByItem = mutableMapOf<String, Long>()
    blocks.forEach { block ->
      startByItem[block.planItemId] =
        minOf(startByItem[block.planItemId] ?: Long.MAX_VALUE, block.startAt)
      finishByItem[block.planItemId] =
        maxOf(finishByItem[block.planItemId] ?: Long.MIN_VALUE, block.endAt)
    }
    val constraintsByItem = mutableMapOf<String, MutableList<PlanDependency>>()
    dependencies.forEach { dependency ->
      if (dependency.predecessorId !in byId || dependency.successorId !in byId) return@forEach
      constraintsByItem.getOrPut(dependency.successorId) { mutableListOf() } += dependency
    }

    // Time already spoken for: existing blocks and fixed commitments plus their buffer. The
    // buffer lives in WorkingCalendar.freeIntervals, the same single code path PlanHealth uses.
    val taken = blocks.map { WorkingInterval(it.startAt, it.endAt) }
    // Blocks must start on a whole minute, and "now" almost never is. Rounding up rather than
    // down also keeps a proposal from starting a few seconds in the past.
    val earliest = ceilToMinute(maxOf(rangeStartMs, nowMs))
    // One timeline per distinct schedule: an item's own calendar decides which minutes exist for
    // it, while every proposal is taken out of all of them, because there is one human timeline.
    // Each holds only what is still free, so a full week gets cheaper to search, not dearer.
    val timelines = mutableMapOf<WorkingCalendarSpec, FreeTimeline>()
    val timelineFor: (WorkingCalendarSpec) -> FreeTimeline = { spec ->
      timelines.getOrPut(spec) {
        val free =
          WorkingCalendar.freeIntervals(spec, rangeStartMs, rangeEndMs, fixedCommitments)
            .mapNotNull { interval ->
              val start = maxOf(interval.startAt, earliest)
              if (start >= interval.endAt) null else WorkingInterval(start, interval.endAt)
            }
        FreeTimeline(free, shortestUsefulMs = spec.minimumChunkMinutes * 60_000L).also { timeline ->
          taken.forEach { timeline.remove(it.startAt, it.endAt) }
        }
      }
    }
    // Every schedule is built up front so that a proposal can be taken out of each of them.
    if (schedules.isNotEmpty()) (schedules.values + schedule).forEach { timelineFor(it) }
    // Lazy: with nothing to place, a lone schedule is never read, not even to be refused.
    val defaultTimeline by lazy(LazyThreadSafetyMode.NONE) { timelineFor(schedule) }
    val timelineByScheduleId = schedules.mapValues { (_, spec) -> timelineFor(spec) }

    val proposals = mutableListOf<PlanProposal>()

    orderedCandidates.forEach { item ->
      var remaining = requireNotNull(item.effortMinutes) - (scheduledMinutes[item.id] ?: 0)
      var notBefore = listOfNotNull(earliest, item.startConstraint?.let { maxOf(it, earliest) }).max()
      var blockingPhrase: String? = null
      constraintsByItem[item.id].orEmpty().forEach { dependency ->
        val predecessorId = dependency.predecessorId
        val anchor =
          when (dependency.type) {
            PlanDependencyType.FINISH_TO_START -> finishByItem[predecessorId]
            PlanDependencyType.START_TO_START -> startByItem[predecessorId]
            PlanDependencyType.FINISH_TO_FINISH -> finishByItem[predecessorId]
            PlanDependencyType.START_TO_FINISH -> startByItem[predecessorId]
            else -> null
          }
        if (anchor == null) return@forEach
        val durationAdjustmentMs =
          if (dependency.type == PlanDependencyType.FINISH_TO_FINISH ||
            dependency.type == PlanDependencyType.START_TO_FINISH
          ) {
            -requireNotNull(item.effortMinutes) * 60_000L
          } else {
            0L
          }
        val lagMs = dependency.lagMinutes * 60_000L
        val bound =
          runCatching {
            GuardedArithmetic.addExact(GuardedArithmetic.addExact(anchor, durationAdjustmentMs), lagMs)
          }.getOrNull()
        if (bound != null && bound > notBefore) {
          notBefore = bound
          val title = byId.getValue(predecessorId).title
          blockingPhrase =
            when (dependency.type) {
              PlanDependencyType.FINISH_TO_START, PlanDependencyType.FINISH_TO_FINISH ->
                "after $title finishes"
              else -> "from when $title starts"
            }
        }
      }
      val notAfter =
        if (deadlinePolicy == DeadlinePolicy.HARD) item.dueAt else null
      var placedAny = false
      val scheduleId = scheduleIdByItemId[item.id]
      val itemSchedule = schedules[scheduleId] ?: schedule
      val free = timelineByScheduleId[scheduleId] ?: defaultTimeline

      while (remaining >= itemSchedule.minimumChunkMinutes) {
        val slot = free.firstSlot(notBefore, notAfter) ?: break
        val available = ((slot.endAt - slot.startAt) / 60_000L).toInt()
        val minutes = minOf(remaining, itemSchedule.maximumChunkMinutes, available)
        if (minutes < itemSchedule.minimumChunkMinutes) break
        val end = slot.startAt + minutes * 60_000L
        proposals +=
          PlanProposal(
            itemId = item.id,
            startAt = slot.startAt,
            endAt = end,
            reason =
              buildString {
                append("First free ")
                append(minutes)
                append("-minute slot in your working time")
                if (blockingPhrase != null) {
                  append(" ")
                  append(blockingPhrase)
                }
                if (item.dueAt != null && end <= item.dueAt) {
                  append(", ahead of its due date")
                } else if (notAfter != null) {
                  append(", up to its due date")
                }
              },
          )
        timelines.values.forEach { it.remove(slot.startAt, end) }
        startByItem[item.id] = minOf(startByItem[item.id] ?: Long.MAX_VALUE, slot.startAt)
        finishByItem[item.id] = maxOf(finishByItem[item.id] ?: Long.MIN_VALUE, end)
        remaining -= minutes
        placedAny = true
      }

      if (!placedAny) {
        unplaced +=
          UnplacedTask(
            item.id,
            if (notAfter != null && earliest >= notAfter) {
              "Its due date has already passed, so nothing can be planned for it."
            } else {
              "No working slot of at least ${itemSchedule.minimumChunkMinutes} minutes is free in this range."
            },
          )
      } else if (remaining >= itemSchedule.minimumChunkMinutes) {
        unplaced +=
          UnplacedTask(
            item.id,
            if (notAfter != null) {
              "$remaining minutes of it remain, past its due date."
            } else {
              "$remaining minutes of it still have nowhere to go in this range."
            },
          )
      }
    }

    val explanation =
      when {
        proposals.isEmpty() && unplaced.isEmpty() -> "Everything with stated effort is already scheduled."
        proposals.isEmpty() -> "Nothing could be placed in this range without breaking a rule."
        else ->
          "${proposals.size} block${if (proposals.size == 1) "" else "s"} proposed for " +
            "${proposals.map(PlanProposal::itemId).distinct().size} task" +
            "${if (proposals.map(PlanProposal::itemId).distinct().size == 1) "" else "s"}, " +
            "inside working time, around fixed commitments and existing blocks. Nothing is saved " +
            "until you apply it."
      }
    return AutoPlanResult(proposals, unplaced.distinctBy { it.itemId to it.reason }, explanation)
  }

  /**
   * [candidates] reordered so that a task follows its predecessors, keeping the given order among
   * tasks that are ready together. [indegree] is consumed.
   *
   * Readiness is checked again on the way out, not only on the way in: two tasks sharing an ID
   * each count down the same successor, which can take one that was ready back out of the running.
   */
  private fun dependencyOrder(
    candidates: List<PlanItem>,
    indegree: MutableMap<String, Int>,
    successorLists: Map<String, List<String>>,
  ): List<PlanItem> {
    if (indegree.isEmpty()) return candidates
    val positionsById = mutableMapOf<String, MutableList<Int>>()
    val ready = MinIntHeap()
    candidates.forEachIndexed { position, item ->
      positionsById.getOrPut(item.id) { mutableListOf() } += position
      if ((indegree[item.id] ?: 0) == 0) ready.add(position)
    }
    val ordered = ArrayList<PlanItem>(candidates.size)
    val emitted = BooleanArray(candidates.size)
    while (ready.isNotEmpty) {
      val position = ready.remove()
      val chosen = candidates[position]
      if (emitted[position] || (indegree[chosen.id] ?: 0) != 0) continue
      emitted[position] = true
      ordered += chosen
      successorLists[chosen.id].orEmpty().forEach { successor ->
        val left = requireNotNull(indegree[successor]) - 1
        indegree[successor] = left
        if (left == 0) positionsById.getValue(successor).forEach(ready::add)
      }
    }
    // Cycle: emit the rest in comparator order (candidates are still sorted by it).
    candidates.forEachIndexed { position, item -> if (!emitted[position]) ordered += item }
    return ordered
  }

  private fun ceilToMinute(value: Long): Long {
    val remainder = value.mod(60_000L)
    return if (remainder == 0L) value else value + (60_000L - remainder)
  }

  private fun priorityOrder(priority: String): Int =
    when (priority) {
      PlanPriority.URGENT -> 0
      PlanPriority.HIGH -> 1
      PlanPriority.NORMAL -> 2
      PlanPriority.LOW -> 3
      else -> 4
    }
}

/** Binary min-heap of positions; the common standard library has no priority queue. */
private class MinIntHeap {
  private var elements = IntArray(16)
  private var size = 0

  val isNotEmpty: Boolean
    get() = size > 0

  fun add(value: Int) {
    if (size == elements.size) elements = elements.copyOf(size * 2)
    var index = size++
    while (index > 0) {
      val parent = (index - 1) / 2
      if (elements[parent] <= value) break
      elements[index] = elements[parent]
      index = parent
    }
    elements[index] = value
  }

  fun remove(): Int {
    val root = elements[0]
    val last = elements[--size]
    var index = 0
    while (true) {
      var child = index * 2 + 1
      if (child >= size) break
      if (child + 1 < size && elements[child + 1] < elements[child]) child++
      if (last <= elements[child]) break
      elements[index] = elements[child]
      index = child
    }
    elements[index] = last
    return root
  }
}
