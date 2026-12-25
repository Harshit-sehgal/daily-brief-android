package com.example.server

import com.example.contract.PlanHealthWire
import com.example.contract.PlanProposalWire
import com.example.contract.PlanningResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class RecentPlansTest {
  private val held = ConcurrentHashMap<String, PlanningResult>()

  @Test
  fun `memory stops growing however many plans are asked for`() {
    val recent = RecentPlans(held)
    repeat(5_000) { recent.getOrPut("plan-$it") { plan(100) } }

    assertTrue("kept ${held.size} plans", held.values.sumOf { 1 + it.proposals.size } <= RecentPlans.MAX_LINES)
    assertTrue("the last ones are still there", (4_900 until 5_000).all { "plan-$it" in held.keys })
  }

  @Test
  fun `the same question is answered from memory and a forgotten one is planned again`() {
    val recent = RecentPlans(held, maxLines = 25)
    var planned = 0
    fun ask(key: String) = recent.getOrPut(key) { planned++; plan(9) }

    val first = ask("a")
    ask("b")
    assertSame(first, ask("a"))
    assertEquals(2, planned)

    ask("c") // the third does not fit, and "b" is the one longest unused
    assertEquals(setOf("a", "c"), held.keys.toSet())
    assertSame(first, ask("a"))
    assertEquals(first, ask("b"))
    assertEquals(4, planned)
  }

  @Test
  fun `a plan bigger than the whole allowance is still answered from memory next time`() {
    val recent = RecentPlans(held, maxLines = 25)
    recent.getOrPut("small") { plan(3) }
    val big = recent.getOrPut("big") { plan(500) }

    assertSame(big, recent.getOrPut("big") { error("planned twice") })
    assertEquals(setOf("big"), held.keys.toSet())
  }

  @Test
  fun `requests side by side neither lose count nor hold each other up`() {
    val recent = RecentPlans(held, maxLines = 100)
    val together = CyclicBarrier(8)
    val failures = ConcurrentHashMap.newKeySet<Throwable>()
    (0 until 8).map { t ->
      thread {
        runCatching {
          // Every planner is inside its own plan at once, so none may be holding the lock.
          recent.getOrPut("own-$t") { together.await(10, TimeUnit.SECONDS); plan(9) }
          repeat(2_000) { recent.getOrPut("shared-${(it * (t + 1)) % 40}") { plan(it % 12) } }
        }.onFailure { failures += it }
      }
    }.forEach { it.join(30_000) }

    assertEquals(emptySet<Throwable>(), failures.toSet())
    // Eight empty questions of one line each fill nothing; a hundred push everything else out.
    repeat(100) { recent.getOrPut("last-$it") { plan(0) } }
    assertEquals((0 until 100).map { "last-$it" }.toSet(), held.keys.toSet())
  }

  private fun plan(size: Int) =
    PlanningResult(
      proposals = (0 until size).map { PlanProposalWire("t$it", it * 60_000L, (it + 1) * 60_000L, "Fits before lunch") },
      unplaced = emptyList(),
      explanation = "",
      health = PlanHealthWire("fits", 0, 0, 0, 0, 0),
    )
}
