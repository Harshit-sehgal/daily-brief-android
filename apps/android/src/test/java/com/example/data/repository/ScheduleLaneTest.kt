package com.example.data.repository

import com.example.data.api.DeviceCalendarSync
import com.example.data.model.BriefingEvent
import com.example.data.model.EventSource
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduleLaneTest {
  private val lane = ScheduleLane()

  @Test
  fun `an edit does not wait for a read that has stalled`() = runTest {
    val network = CompletableDeferred<Unit>()
    var committedWith: Set<String>? = null
    val sync = launch {
      lane.sync(read = { network.await() }) { _, edited -> committedWith = edited.toSet() }
    }
    runCurrent()

    val edit = async { lane.edit { touch("device_1"); "saved" } }
    runCurrent()
    assertTrue(edit.isCompleted)
    assertNull(committedWith)

    network.complete(Unit)
    sync.join()
    assertEquals(setOf("device_1"), committedWith)
  }

  @Test
  fun `an edit finished before the read began is not held against it`() = runTest {
    lane.edit { touch("device_1") }

    val edited = lane.sync(read = {}) { _, ids -> ids.toSet() }

    assertEquals(emptySet<String>(), edited)
  }

  @Test
  fun `a sync that begins during an edit reads only after it`() = runTest {
    var stored = "old"
    launch {
      lane.edit {
        touch("device_1")
        delay(50)
        stored = "new"
      }
    }
    runCurrent()

    val seen = lane.sync(read = { stored }) { read, ids -> read to ids.toSet() }

    assertEquals("new" to emptySet<String>(), seen)
  }

  @Test
  fun `an older read can never commit after a newer one`() = runTest {
    val log = mutableListOf<String>()
    val first = launch {
      lane.sync(read = { log += "read 1"; delay(100) }) { _, _ -> log += "commit 1" }
    }
    runCurrent()
    val second = launch {
      lane.sync(read = { log += "read 2"; delay(1) }) { _, _ -> log += "commit 2" }
    }
    first.join()
    second.join()

    assertEquals(listOf("read 1", "commit 1", "read 2", "commit 2"), log)
  }

  @Test
  fun `a cancelled or failed read commits nothing and leaves the lane usable`() = runTest {
    var commits = 0
    val cancelled = launch { lane.sync(read = { delay(10_000) }) { _, _ -> commits++ } }
    runCurrent()
    lane.edit { touch("device_1") }
    cancelled.cancel()
    cancelled.join()
    val failure = runCatching { lane.sync(read = { error("offline") }) { _, _ -> commits++ } }

    assertTrue(failure.isFailure)
    assertEquals(0, commits)
    assertEquals(emptySet<String>(), lane.sync(read = {}) { _, ids -> ids.toSet() })
    assertTrue(currentTime < 10_000)
  }

  @Test
  fun `the caller's own lane is held for the commit but not for the read`() = runTest {
    val callers = Mutex()
    var duringRead = true
    var duringCommit = false

    lane.sync(commitLane = callers, read = { duringRead = callers.isLocked }) { _, _ ->
      duringCommit = callers.isLocked
    }

    assertFalse(duringRead)
    assertTrue(duringCommit)
    assertFalse(callers.isLocked)
  }

  /**
   * Edits, deletes, board moves, outside changes and overlapping syncs at random moments. Whatever
   * happened, the stored rows must be what the old design gave, where every edit waited: each
   * read committed whole first, then the edits made while it was under way.
   */
  @Test
  fun `any interleaving ends as if each read had finished before the edits made during it`() {
    var editsDuringReads = 0
    repeat(3_000) { seed -> editsDuringReads += Interleaving(seed).run() }
    // Guards the test itself: without overlaps it would prove nothing.
    assertTrue("only $editsDuringReads edits met a read", editsDuringReads > 3_000)
  }
}

@OptIn(ExperimentalCoroutinesApi::class)
private class Interleaving(private val seed: Int) {
  private val random = Random(seed)
  private val lane = ScheduleLane()

  /** The view model's lane: it reads a row and saves it back as two steps. */
  private val actions = Mutex()

  private val source = linkedMapOf<String, BriefingEvent>()
  private val stored = linkedMapOf<String, BriefingEvent>()
  private val deleted = mutableSetOf<String>()

  /** The same history replayed one step at a time, in the order the old lock forced. */
  private val serial = linkedMapOf<String, BriefingEvent>()
  private val waiting = mutableListOf<() -> Unit>()
  private var reading = false
  private var overlaps = 0

  private fun event(id: String) =
    BriefingEvent(
      id = id,
      title = "Source $id",
      startTime = 1_000L,
      endTime = 2_000L,
      source = if (id.startsWith("notion")) EventSource.NOTION else EventSource.DEVICE,
      description = null,
      isDeadline = false,
      isUrgent = false,
    )

  private fun BriefingEvent.at(time: Long) = copy(startTime = time, endTime = time + 1_000L)

  private suspend fun pause(most: Long) = delay(random.nextLong(0, most))

  private fun replay(step: () -> Unit) {
    if (reading) {
      overlaps++
      waiting += step
    } else {
      step()
    }
  }

  private fun merged(read: List<BriefingEvent>, rows: Map<String, BriefingEvent>, edited: Set<String>) =
    SyncMergePolicy.reconcile(
      read,
      rows.values.toList(),
      edited,
      DeviceCalendarSync::sameEntry,
    ) {
      DeviceCalendarSync.providerEventId(it.id)
    }

  private suspend fun sync() {
    pause(400)
    lane.sync(
      commitLane = actions,
      read = {
        reading = true
        // Page by page, so one read can hold some rows from before an edit and some from after.
        val ids = source.keys.toList().shuffled(random)
        ids.mapNotNull { id ->
          pause(40)
          source[id]
        }
      },
    ) { read, edited ->
      pause(5)
      val result = merged(read, stored, edited)
      stored.clear()
      (result.refreshed + result.kept).associateByTo(stored) { it.id }

      val before = merged(read, serial, emptySet())
      serial.clear()
      before.refreshed.associateByTo(serial) { it.id }
      waiting.forEach { it() }
      waiting.clear()
      reading = false
    }
  }

  private suspend fun save() {
    pause(600)
    actions.withLock {
      val row = stored.values.randomOrNull(random) ?: return
      pause(3)
      lane.edit {
        touch(row.id)
        val time = random.nextLong(10_000, 99_000)
        val mine = row.at(time).copy(title = "Mine $time", userEdited = true)
        stored[row.id] = mine
        replay { serial[mine.id] = mine }
        pause(10)
        // Notion is read-only and write-back can be off; then only the stored row moves.
        if (row.source == EventSource.DEVICE && random.nextInt(4) > 0) {
          source.computeIfPresent(row.id) { _, there -> there.at(time) }
        }
      }
    }
  }

  private suspend fun delete() {
    pause(600)
    actions.withLock {
      val row = stored.values.filter { it.source == EventSource.DEVICE }.randomOrNull(random) ?: return
      lane.edit {
        source.remove(row.id)
        touch(row.id)
        pause(10)
        stored.remove(row.id)
        deleted += row.id
        replay { serial.remove(row.id) }
      }
    }
  }

  /** Board renames are one UPDATE outside the lane. */
  private suspend fun moveBoard() {
    pause(600)
    val id = stored.keys.randomOrNull(random) ?: return
    val board = "Board ${random.nextInt(100)}"
    stored.computeIfPresent(id) { _, row -> row.copy(kanbanBoard = board) }
    replay { serial.computeIfPresent(id) { _, row -> row.copy(kanbanBoard = board) } }
  }

  private suspend fun changeAtSource() {
    pause(600)
    val id = source.keys.randomOrNull(random) ?: return
    if (random.nextInt(4) == 0) source.remove(id)
    else source[id] = source.getValue(id).at(random.nextLong(100_000, 200_000))
  }

  fun run(): Int {
    (1..4).map { event("device_$it") }.associateByTo(source) { it.id }
    (1..2).map { event("notion_$it") }.associateByTo(source) { it.id }
    stored.putAll(source)
    serial.putAll(source)
    runTest {
      val work =
        List(2) { async { sync() } } +
          List(4) { async { save() } } +
          List(2) { async { delete() } } +
          List(2) { async { moveBoard() } } +
          List(2) { async { changeAtSource() } }
      work.awaitAll()

      assertEquals("seed $seed", serial.toSortedMap(), stored.toSortedMap())
      assertTrue("seed $seed brought back a deleted row", stored.keys.none { it in deleted })

      // The rows a read had to leave alone are settled by the next one.
      sync()
      assertEquals(
        "seed $seed never settled",
        source.values.map { it.id to it.startTime }.toSet(),
        stored.values.map { it.id to it.startTime }.toSet(),
      )
    }
    return overlaps
  }
}
