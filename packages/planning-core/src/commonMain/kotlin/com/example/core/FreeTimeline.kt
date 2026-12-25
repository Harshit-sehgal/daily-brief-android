package com.example.core

/**
 * Free time that only ever shrinks: sorted, disjoint stretches, edited in place as work lands.
 *
 * Placing a task used to rebuild or re-filter the whole list of free and taken time, so a board
 * paid for every earlier task again on each new one. Keeping what is *left* means a placement
 * touches the stretch it lands in, and a full week becomes cheaper to search rather than dearer.
 *
 * A stretch shorter than [shortestUsefulMs] is dropped as soon as it appears. Time is never given
 * back, so it could not have become usable again.
 *
 * [intervals] must already be sorted by start and must not overlap.
 */
internal class FreeTimeline(
  intervals: List<WorkingInterval>,
  private val shortestUsefulMs: Long,
) {
  private var starts = LongArray(intervals.size + 1)
  private var ends = LongArray(intervals.size + 1)
  private var size = 0

  init {
    intervals.forEach { interval ->
      if (interval.endAt - interval.startAt >= shortestUsefulMs) {
        starts[size] = interval.startAt
        ends[size] = interval.endAt
        size++
      }
    }
  }

  /** The first stretch of a useful length inside `[notBefore, notAfter)`, cut to that window. */
  fun firstSlot(notBefore: Long, notAfter: Long?): WorkingInterval? {
    var index = firstEndingAfter(notBefore)
    while (index < size) {
      val start = maxOf(starts[index], notBefore)
      if (notAfter != null && start >= notAfter) return null
      val end = if (notAfter != null) minOf(ends[index], notAfter) else ends[index]
      if (end - start >= shortestUsefulMs) return WorkingInterval(start, end)
      index++
    }
    return null
  }

  /** Takes `[start, end)` out, splitting a stretch it falls in the middle of. */
  fun remove(start: Long, end: Long) {
    val first = firstEndingAfter(start)
    var last = first
    while (last < size && starts[last] < end) last++
    if (last == first) return

    val headStart = starts[first]
    val tailEnd = ends[last - 1]
    val keepsHead = start > headStart && start - headStart >= shortestUsefulMs
    val keepsTail = tailEnd > end && tailEnd - end >= shortestUsefulMs
    val kept = (if (keepsHead) 1 else 0) + (if (keepsTail) 1 else 0)
    replaceRange(first, last, kept)
    if (keepsHead) {
      starts[first] = headStart
      ends[first] = start
    }
    if (keepsTail) {
      starts[first + kept - 1] = end
      ends[first + kept - 1] = tailEnd
    }
  }

  /**
   * Places [requestedMinutes] by [WorkingCalendar.propose]'s rule (at most one block per free
   * stretch, with a short block allowed only as the final remainder), removes what it placed and
   * reports each block to [onPlaced]. Returns the minutes placed.
   */
  fun placeChunks(
    spec: WorkingCalendarSpec,
    requestedMinutes: Int,
    onPlaced: (Long, Long) -> Unit,
  ): Int {
    var remaining = requestedMinutes
    var read = 0
    var write = 0
    while (read < size && remaining > 0) {
      var start = starts[read]
      val end = ends[read]
      val available = ((end - start) / MINUTE_MS).toInt()
      val minutes = minOf(remaining, spec.maximumChunkMinutes, available)
      val finalRemainder = remaining <= spec.minimumChunkMinutes
      if (minutes > 0 && (minutes >= spec.minimumChunkMinutes || finalRemainder)) {
        val blockEnd = start + minutes * MINUTE_MS
        onPlaced(start, blockEnd)
        start = blockEnd
        remaining -= minutes
      }
      if (end > start && end - start >= shortestUsefulMs) {
        starts[write] = start
        ends[write] = end
        write++
      }
      read++
    }
    if (write < read) replaceRange(write, read, 0)
    return requestedMinutes - remaining
  }

  private fun firstEndingAfter(time: Long): Int {
    var low = 0
    var high = size
    while (low < high) {
      val middle = (low + high) ushr 1
      if (ends[middle] > time) high = middle else low = middle + 1
    }
    return low
  }

  /** Makes `[from, to)` exactly [count] entries long; the caller fills them in. */
  private fun replaceRange(from: Int, to: Int, count: Int) {
    val newSize = size - (to - from) + count
    if (newSize > starts.size) {
      starts = starts.copyOf(newSize * 2)
      ends = ends.copyOf(newSize * 2)
    }
    if (from + count != to) {
      starts.copyInto(starts, from + count, to, size)
      ends.copyInto(ends, from + count, to, size)
    }
    size = newSize
  }

  private companion object {
    const val MINUTE_MS = 60_000L
  }
}
