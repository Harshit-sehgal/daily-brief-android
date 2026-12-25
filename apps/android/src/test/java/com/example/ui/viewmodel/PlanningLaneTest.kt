package com.example.ui.viewmodel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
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
    var shown = 0

    repeat(3) {
      lane.request("propose") {
        gate.await()
        shown += 1
      }
      runCurrent()
    }
    gate.complete(Unit)
    runCurrent()
    assertEquals(1, shown)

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
}
