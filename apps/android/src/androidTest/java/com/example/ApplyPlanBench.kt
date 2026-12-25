package com.example

import android.os.Build
import android.util.Log
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.core.AutoPlan
import com.example.core.PlanProposal
import com.example.core.ScheduleAnalysis
import com.example.core.WorkingInterval
import com.example.data.database.AppDatabase
import com.example.data.model.BriefingEvent
import com.example.data.model.EventSource
import com.example.data.model.PlanBlock
import com.example.data.model.PlanBoard
import com.example.data.model.PlanDependency
import com.example.data.model.PlanItem
import com.example.data.repository.PlanRepository
import com.example.data.repository.PlanUndoStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Measurement only. Same data as the original DataBench, plus a calendar and a dense variant. */
@RunWith(AndroidJUnit4::class)
class ApplyPlanBench {
  private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
  private val db by lazy { AppDatabase.getDatabase(ctx) }
  private val plans by lazy { PlanRepository(ctx) }
  private val now = System.currentTimeMillis()
  private val rangeStart = ScheduleAnalysis.startOfDayOffset(ScheduleAnalysis.startOfDay(now), 1)
  private val rangeEnd = ScheduleAnalysis.startOfDayOffset(rangeStart, 7)

  private inline fun ms(block: () -> Unit): Double {
    val t = System.nanoTime()
    block()
    return (System.nanoTime() - t) / 1e6
  }

  private fun report(name: String, samples: List<Double>, extra: String) {
    val s = samples.sorted()
    Log.i(
      "DBENCH",
      "RESULT|api${Build.VERSION.SDK_INT}|$name|median=%.2f|min=%.2f|max=%.2f|n=%d|%s"
        .format(java.util.Locale.US, s[s.size / 2], s.first(), s.last(), s.size, extra),
    )
  }

  /** Links: one in five tasks (as before), or [links] per task when dense. */
  private suspend fun seedBoard(id: String, n: Int, links: Int, events: Int) {
    db.withTransaction {
      val dao = db.planDao()
      dao.insertBoard(
        PlanBoard(id = id, name = id, nameKey = id, rank = 9_000_000L + n, createdAt = 1, updatedAt = 1)
      )
      val items =
        (0 until n).map { i ->
          PlanItem(
            id = "item_${id}_%06d_aaaa-bbbb-cccc-dddddddd".format(i),
            boardId = id,
            title = "Task number $i with a normal length title",
            notes = "Some notes a person might type about this task, about eighty characters in all.",
            rank = (i + 1) * 1_000_000L,
            effortMinutes = 45,
            createdAt = 1L + i,
            updatedAt = 1L + i,
          )
        }
      items.forEach { dao.insertItem(it) }
      val past = now - 60L * 86_400_000L
      items.filterIndexed { i, _ -> i % 2 == 1 }.forEachIndexed { i, item ->
        dao.insertBlock(
          PlanBlock(
            id = "blk_${id}_%06d_aaaa-bbbb-cccc-dddddddd".format(i),
            planItemId = item.id,
            startAt = past + i * 60_000L,
            endAt = past + i * 60_000L + 45 * 60_000L,
            createdAt = 1,
            updatedAt = 1,
          )
        )
      }
      val pairs =
        if (links == 0) (0 until n / 5).map { (it * 4 + 1) to (it * 4 + 2) }
        else (0 until n).flatMap { i -> (1..links).map { i to i + it } }.filter { it.second < n }
      pairs.forEachIndexed { i, (from, to) ->
        dao.insertDependency(
          PlanDependency(
            id = "dep_${id}_$i",
            boardId = id,
            predecessorId = items[from].id,
            successorId = items[to].id,
            // Start-to-start with a long lead, so a dense board can still be planned.
            type = if (links == 0) "finish_to_start" else "start_to_start",
            lagMinutes = if (links == 0) 0 else -525_600,
            createdAt = 1,
            updatedAt = 1,
          )
        )
      }
      db.eventDao().insertEvents(
        (0 until events).map { i ->
          val start = rangeStart + (i % 7) * 86_400_000L + 20 * 3_600_000L + (i / 7) * 60_000L
          BriefingEvent(
            id = "ev_${id}_$i",
            title = "Evening $i",
            startTime = start,
            endTime = start + 30 * 60_000L,
            source = EventSource.MANUAL,
            description = "Agenda and notes for the meeting",
            isDeadline = false,
            isUrgent = false,
            kanbanBoard = id,
          )
        }
      )
    }
  }

  private suspend fun measure(name: String, n: Int, links: Int = 0, events: Int = 0) {
    val board = "bench-$name"
    seedBoard(board, n, links, events)
    val items = db.planDao().getAllItems(board)
    val calendar = requireNotNull(plans.observeDefaultWorkingCalendar().first())
    val proposals: List<PlanProposal> =
      AutoPlan.propose(
          items = items,
          blocks = db.planDao().getBlocksForBoard(board),
          fixedCommitments =
            db.eventDao().getEventsInRangeSync(rangeStart, rangeEnd)
              .filter { it.kanbanBoard == board }
              .map { WorkingInterval(it.startTime, it.endTime) },
          dependencies = db.planDao().getDependenciesForBoard(board),
          schedule = calendar.spec,
          rangeStartMs = rangeStart,
          rangeEndMs = rangeEnd,
          nowMs = now,
        )
        .proposals
    suspend fun shape() =
      db.planDao().getBlocksForBoard(board).map { listOf(it.planItemId, it.startAt, it.endAt, it.position) }.toSet()

    val before = mutableListOf<Double>()
    val after = mutableListOf<Double>()
    val reps = if (n == 5_000) 6 else 12
    repeat(reps + 1) { i ->
      val t1 = ms { plans.oldApplyPlanProposals(proposals, board) }
      val a = shape()
      assertEquals(PlanUndoStatus.UNDONE, plans.undoLatest(board).status)
      val t2 = ms { plans.applyPlanProposals(proposals, board) }
      assertEquals(a, shape())
      assertEquals(PlanUndoStatus.UNDONE, plans.undoLatest(board).status)
      if (i > 0) {
        before += t1
        after += t2
      } else {
        report("first.before.$name", listOf(t1), "first call")
        report("first.after.$name", listOf(t2), "first call, after one old call")
      }
    }
    report("apply.before.$name", before, "proposals=${proposals.size}")
    report("apply.after.$name", after, "proposals=${proposals.size}")
  }

  @Test
  fun applyPlan() = runBlocking {
    plans.ensureCatalog()
    measure("100", 100)
    measure("1000", 1_000)
    measure("5000", 5_000)
    measure("1000-dense-calendar", 1_000, links = 3, events = 500)
  }
}
