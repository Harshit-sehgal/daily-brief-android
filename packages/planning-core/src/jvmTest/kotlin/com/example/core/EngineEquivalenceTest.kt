package com.example.core

import com.example.core.reference.ReferenceAutoPlan
import com.example.core.reference.ReferenceMultiSchedulePlanHealth
import com.example.core.reference.ReferencePlanHealth
import com.example.core.reference.ReferenceWorkingCalendar
import com.example.data.model.PlanBlock
import com.example.data.model.PlanDependency
import com.example.data.model.PlanItem
import java.time.LocalDate
import java.time.ZoneId
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The planner and Plan Health must answer exactly as they did before they were made fast: the same
 * proposals, sentences, order and exceptions, on tidy boards and on corrupt ones.
 *
 * Every case is generated from its own seed, printed on failure, so one can be replayed alone.
 */
class EngineEquivalenceTest {
  @Test
  fun `AutoPlan matches the reference`() {
    var placed = 0
    repeat(CASES) { seed ->
      val case = Case(seed)
      val schedules = if (case.random.nextInt(3) == 0) case.schedules else emptyMap()
      val order = case.preferredOrder()
      val policy = if (case.random.nextInt(3) == 0) DeadlinePolicy.SOFT else DeadlinePolicy.HARD
      val expected = outcome {
        ReferenceAutoPlan.propose(
          case.items, case.blocks, case.commitments, case.dependencies, case.spec, schedules,
          case.looseAssignments, case.start, case.end, case.now, order, policy)
      }
      val actual = outcome {
        AutoPlan.propose(
          case.items, case.blocks, case.commitments, case.dependencies, case.spec, schedules,
          case.looseAssignments, case.start, case.end, case.now, order, policy)
      }
      assertEquals("seed $seed", expected, actual)
      placed += (actual.getOrNull()?.proposals?.size ?: 0)
    }
    assertTrue("The cases must actually place work, not agree on nothing: $placed", placed > CASES)
  }

  @Test
  fun `PlanHealth matches the reference`() {
    val risks = mutableMapOf<PlanRiskKind, Int>()
    repeat(CASES) { seed ->
      val case = Case(seed)
      val expected = outcome {
        ReferencePlanHealth.evaluate(
          case.spec, case.start, case.end, case.now, case.items, case.blocks, case.commitments,
          case.dependencies)
      }
      val actual = outcome {
        PlanHealth.evaluate(
          case.spec, case.start, case.end, case.now, case.items, case.blocks, case.commitments,
          case.dependencies)
      }
      assertEquals("seed $seed", expected, actual)
      actual.getOrNull()?.risks?.forEach { risks[it.kind] = (risks[it.kind] ?: 0) + 1 }
    }
    assertTrue("Deadline risks must be exercised: $risks", (risks[PlanRiskKind.DEADLINE_CAPACITY] ?: 0) > CASES / 10)
  }

  @Test
  fun `MultiSchedulePlanHealth matches the reference`() {
    var risks = 0
    repeat(CASES) { seed ->
      val case = Case(seed)
      val expected = outcome {
        ReferenceMultiSchedulePlanHealth.evaluate(
          case.schedules, case.assignments, case.start, case.end, case.now, case.items, case.blocks,
          case.commitments, case.dependencies)
      }
      val actual = outcome {
        MultiSchedulePlanHealth.evaluate(
          case.schedules, case.assignments, case.start, case.end, case.now, case.items, case.blocks,
          case.commitments, case.dependencies)
      }
      assertEquals("seed $seed", expected, actual)
      risks += actual.getOrNull()?.risks.orEmpty().count { it.kind == PlanRiskKind.DEADLINE_CAPACITY }
    }
    assertTrue("Deadline risks must be exercised: $risks", risks > CASES / 10)
  }

  @Test
  fun `WorkingCalendar propose matches the reference`() {
    repeat(CASES) { seed ->
      val case = Case(seed)
      val effort = case.random.nextInt(-5, 900)
      val notBefore = case.items.firstNotNullOfOrNull(PlanItem::startConstraint)
      val dueAt = case.items.firstNotNullOfOrNull(PlanItem::dueAt)
      assertEquals(
        "seed $seed",
        outcome { ReferenceWorkingCalendar.propose(case.spec, case.start, case.end, effort, case.commitments, notBefore, dueAt) },
        outcome { WorkingCalendar.propose(case.spec, case.start, case.end, effort, case.commitments, notBefore, dueAt) },
      )
    }
  }

  /** The value, or what was thrown, in a form that compares. */
  private data class Outcome<T>(val value: T?, val error: String?) {
    fun getOrNull(): T? = value
  }

  private fun <T : Any> outcome(block: () -> T): Outcome<T> =
    try {
      Outcome(block(), null)
    } catch (error: Exception) {
      Outcome(null, "${error::class.simpleName}: ${error.message}")
    }

  /** One random board. Small and crowded on purpose, so that every rule gets in another's way. */
  private class Case(seed: Int) {
    val random = Random(seed)

    /** One case in four carries the corruption a healthy database cannot hold. */
    private val corrupt = random.nextInt(4) == 0
    private val awkward = AWKWARD_DAYS[random.nextInt(AWKWARD_DAYS.size)]
    private val zone = if (random.nextInt(3) == 0) "UTC" else awkward.first
    private val firstDay = LocalDate.parse(awkward.second).minusDays(random.nextLong(0, 4))
    private val days = random.nextInt(1, 12)
    val start =
      firstDay.atStartOfDay(ZoneId.of(zone)).toInstant().toEpochMilli() +
        if (random.nextInt(3) == 0) random.nextLong(0, DAY) else 0L
    val end = if (random.nextInt(60) == 0) start - random.nextInt(2) else start + days * DAY + random.nextInt(3) * 7 * MINUTE
    val now = start + random.nextLong(-DAY, days * DAY / 2 + 1)

    val schedules: Map<String, WorkingCalendarSpec> =
      (0 until random.nextInt(1, 5)).associate { "s$it" to spec() }
    val spec = if (random.nextInt(4) == 0) spec() else schedules.values.random(random)

    val items = (0 until random.nextInt(0, 45)).map(::item)
    val blocks = (0 until random.nextInt(0, 40)).map(::block)
    val commitments = (0 until random.nextInt(0, 14)).map { interval(random.nextInt(5, 400)) }
    val dependencies = (0 until random.nextInt(0, 30)).map(::dependency)
    val assignments = items.associate { it.id to schedules.keys.random(random) }
    val looseAssignments =
      assignments.filterKeys { random.nextInt(4) != 0 }.mapValues { (_, id) -> if (random.nextInt(9) == 0) "gone" else id }

    fun preferredOrder(): List<String> =
      if (random.nextBoolean()) emptyList()
      else (items.map(PlanItem::id) + items.take(5).map(PlanItem::id) + "missing").shuffled(random).drop(random.nextInt(6))

    private fun time(): Long {
      val at = start + random.nextLong(-2 * DAY, (days + 2) * DAY)
      return if (random.nextInt(5) == 0) at else at - at.mod(15 * MINUTE)
    }

    private fun interval(minutes: Int): WorkingInterval = time().let { WorkingInterval(it, it + minutes * MINUTE) }

    private fun spec(): WorkingCalendarSpec {
      val minimum = listOf(1, 15, 30, 30, 45).random(random)
      return WorkingCalendarSpec(
        zoneId = if (random.nextInt(80) == 0) "Nowhere/Nothing" else if (random.nextInt(5) == 0) "UTC" else zone,
        weeklyWindows =
          (1..7).filter { random.nextInt(5) != 0 }.flatMap { day ->
            windows().map { WorkingWeekWindow(day, it.startMinute, it.endMinute) }
          },
        overrides =
          (0 until random.nextInt(3)).map {
            WorkingDateOverride(firstDay.plusDays(it * 2L).toString(), if (random.nextBoolean()) emptyList() else windows())
          },
        minimumChunkMinutes = minimum,
        maximumChunkMinutes = minimum + listOf(0, 15, 90).random(random),
        bufferMinutes = listOf(0, 0, 5, 10, 45).random(random),
      )
    }

    private fun windows(): List<WorkingDayWindow> =
      when (random.nextInt(6)) {
        0 -> listOf(WorkingDayWindow(0, 1440))
        1 -> listOf(WorkingDayWindow(0, 150), WorkingDayWindow(1320, 1440))
        2 -> listOf(WorkingDayWindow(540, 720), WorkingDayWindow(720, 1020))
        3 -> listOf(WorkingDayWindow(780, 1020), WorkingDayWindow(540, 737))
        else -> listOf(WorkingDayWindow(540, 1020))
      }

    private fun item(index: Int): PlanItem =
      PlanItem(
        id = if (corrupt && random.nextInt(8) == 0) "t0" else "t$index",
        boardId = "board",
        title = "Task $index",
        rank = random.nextLong(0, 6),
        startConstraint = if (random.nextInt(4) == 0) time() else null,
        dueAt = if (random.nextInt(4) != 0) time() else null,
        effortMinutes =
          when {
            random.nextInt(12) == 0 -> null
            corrupt && random.nextInt(12) == 0 -> random.nextInt(-60, 1)
            corrupt && random.nextInt(40) == 0 -> Int.MAX_VALUE
            else -> random.nextInt(1, 260)
          },
        progress = if (corrupt && random.nextInt(12) == 0) 140 else listOf(0, 0, 0, 35, 100).random(random),
        priority = listOf("low", "normal", "high", "urgent", "odd").random(random),
        locked = random.nextInt(12) == 0,
        isMilestone = random.nextInt(14) == 0,
        archivedAt = if (random.nextInt(14) == 0) 1L else null,
        createdAt = 1,
        updatedAt = 1,
      )

    private fun block(index: Int): PlanBlock {
      val at = time()
      val length = if (corrupt && random.nextInt(25) == 0) random.nextLong(-30, 1) else random.nextLong(1, 300)
      return PlanBlock(
        id = "b$index",
        planItemId = if (corrupt && random.nextInt(12) == 0) "missing" else "t${random.nextInt(0, 45)}",
        startAt = at,
        endAt = at + length * MINUTE + if (random.nextInt(8) == 0) 17_000L else 0L,
        createdAt = 1,
        updatedAt = 1,
      )
    }

    /** Healthy boards link forwards only; a corrupt one may loop, repeat or point at itself. */
    private fun dependency(index: Int): PlanDependency {
      val a = random.nextInt(0, 45)
      val b = random.nextInt(0, 45)
      return PlanDependency(
        id = "d$index",
        boardId = "board",
        predecessorId = "t${if (corrupt) a else minOf(a, b)}",
        successorId = "t${if (corrupt) b else maxOf(a, b) + 1}",
        type = (listOf("finish_to_start", "start_to_start", "finish_to_finish", "start_to_finish") + if (corrupt) listOf("odd") else emptyList()).random(random),
        lagMinutes = listOf(0, 0, 30, -45, 1500).random(random),
        createdAt = 1,
        updatedAt = 1,
      )
    }
  }

  private companion object {
    const val CASES = 6_000
    const val MINUTE = 60_000L
    const val DAY = 24 * 60 * MINUTE

    /** Ordinary weeks, clock changes at midnight and at 00:01, a half-hour one, a skipped date. */
    val AWKWARD_DAYS =
      listOf(
        "Asia/Kolkata" to "2026-01-05",
        "America/New_York" to "2026-03-08",
        "America/New_York" to "2026-11-01",
        "America/Havana" to "2025-11-02",
        "America/Havana" to "2026-03-08",
        "America/Sao_Paulo" to "2018-02-18",
        "America/Sao_Paulo" to "2018-11-04",
        "Asia/Beirut" to "2025-10-26",
        "America/St_Johns" to "2006-10-29",
        "Australia/Lord_Howe" to "2026-04-05",
        "Pacific/Apia" to "2011-12-30",
      )
  }
}
