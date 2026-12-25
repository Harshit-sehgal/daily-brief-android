package com.example.core

import com.example.data.model.PlanBlock

/**
 * Answers "does this task still fit before its deadline?" for every task of one working schedule.
 *
 * Each answer is exactly [WorkingCalendar.propose] with every fixed commitment and every *other*
 * task's blocks as busy time. Asking it that way walks the calendar's days and merges the whole
 * board's blocks once per task, which is what made Plan Health quadratic. Only two things differ
 * between tasks, the window and whose blocks are ignored, so the shared part is worked out once:
 * time nobody holds, and, for each task, the time that only its own blocks hold.
 */
internal class DeadlineCapacity(
  private val spec: WorkingCalendarSpec,
  private val rangeStart: Long,
  private val rangeEnd: Long,
  /** [WorkingCalendar.workingIntervals] for this schedule and range. */
  private val working: List<WorkingInterval>,
  private val fixedCommitments: List<WorkingInterval>,
  private val blocks: List<PlanBlock>,
) {
  private val unclaimed = mutableListOf<WorkingInterval>()
  private val heldOnlyByItem = mutableMapOf<String, MutableList<WorkingInterval>>()

  /**
   * [WorkingCalendar.propose] starts from the local day its window opens on, so a working window
   * that spills past its own local day (clocks going back at midnight, a date the zone skipped)
   * is seen or missed depending on where a task's start constraint falls. Slicing one shared
   * calendar cannot reproduce that, so those ranges ask the calendar directly.
   */
  private val canShareCalendar = WorkingCalendar.windowsStayInTheirDay(spec, rangeStart, rangeEnd)

  init {
    if (canShareCalendar) sweep()
  }

  fun propose(itemId: String, effortMinutes: Int, notBefore: Long?, dueAt: Long): WorkingPlan {
    val from = maxOf(rangeStart, notBefore ?: rangeStart)
    val until = minOf(rangeEnd, dueAt)
    if (!canShareCalendar) {
      return WorkingCalendar.propose(
        spec = spec,
        rangeStart = rangeStart,
        rangeEnd = rangeEnd,
        effortMinutes = effortMinutes,
        busy =
          fixedCommitments +
            blocks.filter { it.planItemId != itemId }.map { WorkingInterval(it.startAt, it.endAt) },
        notBefore = notBefore,
        dueAt = dueAt,
      )
    }
    // An empty window is answered before busy time is looked at.
    if (until <= from) {
      return WorkingCalendar.propose(
        spec, rangeStart, rangeEnd, effortMinutes, emptyList(), notBefore, dueAt)
    }
    val held = heldOnlyByItem[itemId].orEmpty().flatMap { working.within(it.startAt, it.endAt) }
    return WorkingCalendar.place(spec, effortMinutes, FreeFor(held, from, until))
  }

  /** One pass over every busy edge, tracking how many different holders each stretch has. */
  private fun sweep() {
    val bufferMs = spec.bufferMinutes * MINUTE_MS
    val holderIds = mutableListOf<String?>(null) // Index 0 is the fixed commitments.
    val holderIndex = mutableMapOf<String, Int>()
    val busy = ArrayList<Busy>(fixedCommitments.size + blocks.size)
    fun add(startAt: Long, endAt: Long, holder: Int) {
      val start = maxOf(rangeStart, startAt - bufferMs)
      val end = minOf(rangeEnd, endAt + bufferMs)
      if (end > start) busy += Busy(start, end, holder)
    }
    fixedCommitments.forEach { add(it.startAt, it.endAt, 0) }
    blocks.forEach { block ->
      val holder =
        holderIndex.getOrPut(block.planItemId) {
          holderIds += block.planItemId
          holderIds.lastIndex
        }
      add(block.startAt, block.endAt, holder)
    }

    val opening = busy.sortedBy(Busy::startAt)
    val closing = busy.sortedBy(Busy::endAt)
    val claims = IntArray(holderIds.size)
    var holders = 0
    // With exactly one holder left, the sum of the active holders' indices is that holder.
    var holderSum = 0L
    var opened = 0
    var closed = 0
    var cursor = rangeStart
    while (cursor < rangeEnd) {
      while (closed < closing.size && closing[closed].endAt == cursor) {
        val holder = closing[closed++].holder
        if (--claims[holder] == 0) {
          holders--
          holderSum -= holder
        }
      }
      while (opened < opening.size && opening[opened].startAt == cursor) {
        val holder = opening[opened++].holder
        if (claims[holder]++ == 0) {
          holders++
          holderSum += holder
        }
      }
      val next =
        minOf(
          if (opened < opening.size) opening[opened].startAt else rangeEnd,
          if (closed < closing.size) closing[closed].endAt else rangeEnd,
        )
      if (holders == 0) {
        unclaimed += working.within(cursor, next)
      } else if (holders == 1 && holderSum != 0L) {
        val held =
          heldOnlyByItem.getOrPut(requireNotNull(holderIds[holderSum.toInt()]), ::mutableListOf)
        val previous = held.lastOrNull()
        if (previous?.endAt == cursor) held[held.lastIndex] = WorkingInterval(previous.startAt, next)
        else held += WorkingInterval(cursor, next)
      }
      cursor = next
    }
  }

  private class Busy(val startAt: Long, val endAt: Long, val holder: Int)

  /**
   * [unclaimed] and one task's [held] time as a single ordered run of free stretches inside a
   * window. Lazy, because most tasks are placed long before the window runs out.
   */
  private inner class FreeFor(
    private val held: List<WorkingInterval>,
    private val from: Long,
    private val until: Long,
  ) : Iterator<WorkingInterval> {
    private var unclaimedAt = unclaimed.firstEndingAfter(from)
    private var heldAt = held.firstEndingAfter(from)
    private var upcoming = advance()

    override fun hasNext(): Boolean = upcoming != null

    override fun next(): WorkingInterval {
      val result = upcoming ?: throw NoSuchElementException()
      upcoming = advance()
      return result
    }

    private fun advance(): WorkingInterval? {
      val first = peek() ?: return null
      if (first.startAt >= until) return null
      take(first)
      var end = first.endAt
      // The two lists never overlap but do touch wherever a block meets open time.
      while (true) {
        val touching = peek()?.takeIf { it.startAt == end } ?: break
        take(touching)
        end = touching.endAt
      }
      return WorkingInterval(maxOf(first.startAt, from), minOf(end, until))
    }

    private fun peek(): WorkingInterval? {
      val open = unclaimed.getOrNull(unclaimedAt)
      val own = held.getOrNull(heldAt)
      return if (own == null || (open != null && open.startAt < own.startAt)) open else own
    }

    private fun take(interval: WorkingInterval) {
      if (interval === unclaimed.getOrNull(unclaimedAt)) unclaimedAt++ else heldAt++
    }
  }

  private companion object {
    const val MINUTE_MS = 60_000L
  }
}

/** Index of the first interval ending after [time], in a list sorted by time without overlaps. */
internal fun List<WorkingInterval>.firstEndingAfter(time: Long): Int {
  var low = 0
  var high = size
  while (low < high) {
    val middle = (low + high) ushr 1
    if (this[middle].endAt > time) high = middle else low = middle + 1
  }
  return low
}

/** The parts of a sorted list without overlaps that fall inside `[start, end)`. */
internal fun List<WorkingInterval>.within(start: Long, end: Long): List<WorkingInterval> {
  var index = firstEndingAfter(start)
  if (index == size || this[index].startAt >= end) return emptyList()
  val result = mutableListOf<WorkingInterval>()
  while (index < size && this[index].startAt < end) {
    result += WorkingInterval(maxOf(this[index].startAt, start), minOf(this[index].endAt, end))
    index++
  }
  return result
}
