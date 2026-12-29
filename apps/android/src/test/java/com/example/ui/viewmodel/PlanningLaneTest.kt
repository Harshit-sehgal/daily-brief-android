package com.example.ui.viewmodel

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlanningLaneTest {
  @Test
  fun `the plan is read by the caller and worked out somewhere else`() = runTest {
    val caller = Thread.currentThread()
    var readOn: Thread? = null
    var computedOn: Thread? = null

    val result =
      PlanningLane(this).compute(
        read = {
          readOn = Thread.currentThread()
          20
        }
      ) {
        computedOn = Thread.currentThread()
        it + 1
      }

    assertEquals(21, result)
    assertSame(caller, readOn)
    assertNotSame(caller, computedOn)
  }

  @Test
  fun `a second tap on the same request does not run it twice`() = runTest {
    val lane = PlanningLane(this)
    val gate = CompletableDeferred<Unit>()
    var started = 0
    var shown = 0

    repeat(3) {
      lane.request("propose") {
        started += 1
        gate.await()
        shown += 1
      }
      runCurrent()
    }
    gate.complete(Unit)
    runCurrent()
    assertEquals(1, shown)
    // Nor does it start over, or tapping impatiently would keep putting the answer off.
    assertEquals(1, started)

    // Finished is finished: asking again afterwards is a new request.
    lane.request("propose") { shown += 1 }
    runCurrent()
    assertEquals(2, shown)
  }

  @Test
  fun `a different request replaces the one in flight`() = runTest {
    val lane = PlanningLane(this)
    val gate = CompletableDeferred<Unit>()
    val shown = mutableListOf<String>()

    lane.request("propose") {
      gate.await()
      shown += "propose"
    }
    runCurrent()
    lane.request("compare") {
      gate.await()
      shown += "compare"
    }
    gate.complete(Unit)
    runCurrent()

    assertEquals(listOf("compare"), shown)
  }

  @Test
  fun `an answer is worked out again when the plan changed underneath it`() = runTest {
    val lane = PlanningLane(this, StandardTestDispatcher(testScheduler))
    var plan = "before"
    val computed = mutableListOf<String>()

    val result =
      lane.compute(read = { plan }) { seen ->
        computed += seen
        plan = "after"
        "planned from $seen"
      }

    assertEquals("planned from after", result)
    assertEquals(listOf("before", "after"), computed)
  }

  @Test
  fun `a plan that never stops changing still gets an answer`() = runTest {
    val lane = PlanningLane(this, StandardTestDispatcher(testScheduler))
    var revision = 0

    lane.compute(read = { revision }) { revision += 1 }

    assertEquals(PlanningLane.MAX_ATTEMPTS, revision)
  }

  @Test
  fun `the same question about another board is another question`() = runTest {
    val lane = PlanningLane(this)
    val gate = CompletableDeferred<Unit>()
    val shown = mutableListOf<String>()

    listOf("home", "work").forEach { board ->
      lane.request("propose 7 $board") {
        gate.await()
        shown += board
      }
      runCurrent()
    }
    gate.complete(Unit)
    runCurrent()

    assertEquals(listOf("work"), shown)
  }

  @Test
  fun `a cancelled request shows nothing and the next one starts`() = runTest {
    val lane = PlanningLane(this, StandardTestDispatcher(testScheduler))
    val shown = mutableListOf<String>()

    // Cancelled while the planner is working, which is when the person leaves the screen.
    lane.request("propose") {
      lane.compute(read = { 1 }) { lane.cancel() }
      shown += "abandoned"
    }
    runCurrent()
    lane.request("propose") { shown += "asked again" }
    runCurrent()

    assertEquals(listOf("asked again"), shown)
  }

  @Test
  fun `a planner that fails reports it once and the lane still works`() = runTest {
    val lane = PlanningLane(this)
    val done = CompletableDeferred<Unit>()
    val messages = mutableListOf<String?>()

    lane.request("propose") {
      try {
        lane.compute(read = { 1 }) { error("no room") }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        messages += e.message
      }
      done.complete(Unit)
    }
    done.await()
    runCurrent()
    assertEquals(listOf<String?>("no room"), messages)

    var answered = false
    lane.request("propose") { answered = true }
    runCurrent()
    assertTrue(answered)
  }

  @Test
  fun `a planner that fails after being cancelled says nothing`() = runTest {
    val lane = PlanningLane(this, StandardTestDispatcher(testScheduler))
    val messages = mutableListOf<String?>()

    lane.request("propose") {
      try {
        lane.compute(read = { 1 }) {
          lane.cancel()
          error("no room")
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        messages += e.message
      }
    }
    runCurrent()

    assertEquals(emptyList<String?>(), messages)
  }

  @Test
  fun `the replaced planner finishes before the next one starts`() = runTest {
    val lane = PlanningLane(this)
    val firstRunning = CompletableDeferred<Unit>()
    val release = CountDownLatch(1)
    val secondStarted = CountDownLatch(1)
    val answer = CompletableDeferred<String>()

    lane.request("propose") {
      lane.compute(read = { 1 }) {
        firstRunning.complete(Unit)
        release.await(10, TimeUnit.SECONDS)
      }
    }
    firstRunning.await()
    lane.request("compare") {
      answer.complete(
        lane.compute(read = { 1 }) {
          secondStarted.countDown()
          "compared"
        }
      )
    }
    runCurrent()

    assertFalse(secondStarted.await(200, TimeUnit.MILLISECONDS))
    release.countDown()
    assertEquals("compared", answer.await())
  }

  @Test
  fun `a plan that changes while it is being read again is planned as it became`() = runTest {
    val lane = PlanningLane(this, StandardTestDispatcher(testScheduler))
    val commitments = mutableListOf(listOf(9), listOf(9, 11), listOf(9, 11))

    // The read suspends, as a database read does.
    val result =
      lane.compute(read = { CompletableDeferred(commitments.removeAt(0)).await() }) { it.size }

    assertEquals(2, result)
    assertTrue(commitments.isEmpty())
  }

  @Test
  fun `rows of the board that was left are never planned`() = runTest {
    val active = MutableStateFlow<String?>("work")
    val rows = MutableStateFlow(listOf("home"))
    val read = async { rows.rowsOf("work", active) { it } }
    runCurrent()
    assertFalse(read.isCompleted)

    rows.value = listOf("work", "work")
    assertEquals(listOf("work", "work"), read.await())
  }

  @Test
  fun `waiting for a board ends when the person leaves it`() = runTest {
    val active = MutableStateFlow<String?>("work")
    val rows = MutableStateFlow(listOf("home"))
    val read = async { rows.rowsOf("work", active) { it } }
    runCurrent()
    assertFalse(read.isCompleted)

    // Back to the board whose rows are already on show, so no new rows ever arrive.
    active.value = "home"
    runCurrent()
    assertTrue(read.isCompleted)
  }

  @Test
  fun `an empty board is an answer and is not waited for`() = runTest {
    val rows = MutableStateFlow(emptyList<String>())
    assertEquals(emptyList<String>(), rows.rowsOf("work", MutableStateFlow("work")) { it })
  }
}
