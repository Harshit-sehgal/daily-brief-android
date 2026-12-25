package com.example

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Debug
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Printer
import android.view.InputDevice
import android.view.MotionEvent
import androidx.lifecycle.ViewModelProvider
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.core.ScheduleAnalysis
import com.example.data.database.AppDatabase
import com.example.data.model.BriefingEvent
import com.example.data.model.EventSource
import com.example.data.model.PlanBlock
import com.example.data.model.PlanBoard
import com.example.data.model.PlanColumn
import com.example.data.model.PlanDependency
import com.example.data.model.PlanItem
import com.example.data.model.PlanPriority
import com.example.data.prefs.SettingKeys
import com.example.data.repository.BriefingRepository
import com.example.data.repository.PlanRepository
import com.example.perf.PerfLab
import com.example.ui.viewmodel.BriefingViewModel
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Measurement only, no assertions. One invocation measures one screen, one size and one variant, so
 * a crash or an out-of-memory in one cell cannot take the others with it.
 *
 * No Compose test rule on purpose: that rule replaces the frame clock, and the frame clock is the
 * thing being measured. Main-thread time is every message the main Looper dispatches.
 */
@RunWith(AndroidJUnit4::class)
class PerfBenchTest {
  private class Message(val start: Long, val end: Long, val frame: Boolean) {
    val ms = (end - start) / 1e6
  }

  /** Records how long each main-thread message ran. */
  private class LooperTape : Printer {
    private val messages = ArrayList<Message>()
    private val startedAt = AtomicLong(0)
    @Volatile private var frame = false

    override fun println(line: String) {
      if (line.startsWith(">")) {
        frame = line.contains("FrameDisplayEventReceiver")
        startedAt.set(System.nanoTime())
      } else {
        val start = startedAt.getAndSet(0)
        if (start != 0L) synchronized(messages) { messages += Message(start, System.nanoTime(), frame) }
      }
    }

    fun runningMs(): Double = startedAt.get().let { if (it == 0L) 0.0 else (System.nanoTime() - it) / 1e6 }

    fun since(t0: Long): List<Message> = synchronized(messages) { messages.filter { it.end >= t0 } }

    fun clear() = synchronized(messages) { messages.clear() }
  }

  private data class Result(
    val settledMs: Double,
    val busyMs: Double,
    val longestMs: Double,
    val frames: List<Double>,
    val engine: List<PerfLab.Sample>,
  )

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context = instrumentation.targetContext
  private val args = InstrumentationRegistry.getArguments()
  private val n = args.getString("n", "100").toInt()
  private val variant = args.getString("variant", "base")
  private val screen = args.getString("screen", "outline")
  private val database by lazy { AppDatabase.getDatabase(context) }
  private val repository by lazy { BriefingRepository(context) }
  private val tape = LooperTape()
  private val boardId = "perf_board_$n"
  private lateinit var viewModel: BriefingViewModel

  private fun out(line: String) {
    val text = "PERFLAB api=${Build.VERSION.SDK_INT} n=$n variant=$variant screen=$screen $line"
    Log.i("PERFLAB", text)
  }

  @Test
  fun measure() {
    PerfLab.flowFix = variant == "flow" || variant == "both"
    PerfLab.lazyMap = variant == "lazy" || variant == "both"
    val reps = args.getString("reps", "10").toInt()
    runBlocking {
      PlanRepository(context).ensureCatalog()
      reset()
      seed()
      repository.writeSetting(SettingKeys.ACTIVE_PLAN_BOARD_ID, boardId)
      repository.writeSetting(SettingKeys.PLAN_VIEW, "Outline")
      repository.writeSetting(SettingKeys.GANTT_RANGE_DAYS, "30")
      repository.writeSetting(SettingKeys.CALENDAR_VIEW, "Timeline")
      repository.writeSetting(
        SettingKeys.HOME_DESTINATION,
        if (screen == "day") "Calendar" else "Plan",
      )
    }
    instrumentation.runOnMainSync { Looper.getMainLooper().setMessageLogging(tape) }
    val started = System.nanoTime()
    val scenario =
      ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java))
    scenario.onActivity { viewModel = ViewModelProvider(it)[BriefingViewModel::class.java] }
    report("launch", listOf(settle(started, minimumMs = 2_500)))
    out("debuggable=${context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0}")
    if (screen != "day") {
      waitFor { viewModel.planGanttItems.value.size == n && viewModel.planItems.value.size == n }
      out("loaded health=${viewModel.planHealth.value.unavailableReason}")
    }

    when (screen) {
      "outline" -> {
        ticks(reps)
        scroll()
      }
      "board" -> {
        report("open", listOf(act { viewModel.setPlanView("Board") }))
        ticks(reps)
        scroll()
      }
      "map" -> {
        val opens = mutableListOf<Result>()
        for (i in 0 until reps) {
          val result = act { viewModel.setPlanView("Gantt") }
          opens += result
          if (opens.size == 1) report("open_first", opens.toList())
          if (opens.size >= 3 && result.settledMs > 6_000) break
          if (i < reps - 1) act { viewModel.setPlanView("Outline") }
        }
        report("open", opens)
        if (viewModel.planView.value != "Gantt") act { viewModel.setPlanView("Gantt") }
        memory()
        ticks(if (opens.last().settledMs > 6_000) 3 else reps)
        scroll()
        // The map refreshes "now" every thirty seconds; this is what doing nothing costs.
        if (n == 1000) {
          tape.clear()
          PerfLab.samples.clear()
          val t0 = System.nanoTime()
          SystemClock.sleep(31_000)
          report("idle31s", listOf(settle(t0, minimumMs = 0)))
        }
      }
      "planner" -> {
        var proposed = -1
        report(
          "propose",
          (0 until reps.coerceAtMost(10)).map {
            act { viewModel.proposePlan(days = 14) }
              .also {
                proposed = viewModel.autoPlan.value?.proposals?.size ?: -1
                act { viewModel.dismissPlanProposal() }
              }
          },
        )
        out("proposed=$proposed")
        report(
          "compare",
          (0 until reps.coerceAtMost(10)).map {
            act { viewModel.comparePlanScenarios(days = 14) }
              .also { act { viewModel.dismissPlanScenarios() } }
          },
        )
      }
      "day" -> scroll()
    }
    instrumentation.runOnMainSync { Looper.getMainLooper().setMessageLogging(null) }
    scenario.close()
    out("done")
  }

  private fun ticks(reps: Int) {
    val ids = viewModel.planItems.value.take(reps).map { it.id }
    report(
      "tick",
      ids.map { id ->
        act {
          viewModel.planItems.value.firstOrNull { it.id == id }?.let(viewModel::togglePlanItemComplete)
        }
      },
    )
  }

  private fun act(block: () -> Unit): Result {
    tape.clear()
    PerfLab.samples.clear()
    val t0 = System.nanoTime()
    instrumentation.runOnMainSync(block)
    return settle(t0, minimumMs = 500)
  }

  /** Waits until nothing heavy has run anywhere for 700 ms, then reads the tape. */
  private fun settle(t0: Long, minimumMs: Long): Result {
    val deadline = SystemClock.uptimeMillis() + 150_000
    var quietSince = SystemClock.uptimeMillis()
    val begun = SystemClock.uptimeMillis()
    var seen = PerfLab.samples.size
    while (SystemClock.uptimeMillis() < deadline) {
      SystemClock.sleep(25)
      val now = SystemClock.uptimeMillis()
      val nowNs = System.nanoTime()
      val heavy = tape.since(nowNs - 60_000_000L).any { it.ms > 8 }
      val count = PerfLab.samples.size
      if (tape.runningMs() > 8 || heavy || PerfLab.inFlight.get() > 0 || count != seen) quietSince = now
      seen = count
      if (now - quietSince > 700 && now - begun > minimumMs) break
    }
    val messages = tape.since(t0)
    val engine = PerfLab.samples.toList()
    val last = messages.filter { it.ms > 8 }.maxOfOrNull { it.end } ?: t0
    return Result(
      settledMs = (last - t0) / 1e6,
      busyMs = messages.sumOf { it.ms },
      longestMs = messages.maxOfOrNull { it.ms } ?: 0.0,
      frames = messages.filter { it.frame }.map { it.ms },
      engine = engine,
    )
  }

  private fun scroll() {
    val metrics = context.resources.displayMetrics
    val x = metrics.widthPixels * 0.8f
    val bottom = metrics.heightPixels * 0.78f
    val travel = metrics.heightPixels * 0.35f
    val frames = mutableListOf<Double>()
    val longest = mutableListOf<Double>()
    repeat(8) {
      tape.clear()
      val t0 = System.nanoTime()
      val down = SystemClock.uptimeMillis()
      send(down, MotionEvent.ACTION_DOWN, x, bottom)
      for (step in 1..12) {
        SystemClock.sleep(8)
        send(down, MotionEvent.ACTION_MOVE, x, bottom - travel * step / 12f)
      }
      send(down, MotionEvent.ACTION_UP, x, bottom - travel)
      SystemClock.sleep(1_200)
      val messages = tape.since(t0)
      frames += messages.filter { it.frame }.map { it.ms }
      longest += messages.maxOfOrNull { it.ms } ?: 0.0
    }
    out(
      "scroll frames=${frames.size} p50=${p(frames, .5)} p95=${p(frames, .95)} " +
        "max=${p(frames, 1.0)} over16=${frames.count { it > 16.7 }} longestMedian=${p(longest, .5)}"
    )
  }

  private fun send(down: Long, action: Int, x: Float, y: Float) {
    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
    event.source = InputDevice.SOURCE_TOUCHSCREEN
    runCatching { instrumentation.sendPointerSync(event) }.onFailure { out("touch_failed ${it.message}") }
    event.recycle()
  }

  private fun report(name: String, results: List<Result>) {
    fun line(label: String, pick: (Result) -> Double): String {
      val v = results.map(pick)
      return "$label=${p(v, .5)}[${p(v, 0.0)}..${p(v, 1.0)}]"
    }
    out(
      "$name samples=${results.size} ${line("settled", Result::settledMs)} " +
        "${line("busy", Result::busyMs)} ${line("longest", Result::longestMs)} " +
        line("slowFrames") { r -> r.frames.count { it > 16.7 }.toDouble() }
    )
    results.flatMap { it.engine }.groupBy { it.name }.forEach { (engine, samples) ->
      val v = samples.map { it.ms }
      out(
        "$name engine=$engine runsPerAction=${"%.1f".format(samples.size / results.size.toDouble())} " +
          "ms=${p(v, .5)}[${p(v, 0.0)}..${p(v, 1.0)}] " +
          "threads=${samples.map { it.thread.substringBefore("-worker") }.distinct()}"
      )
    }
  }

  private fun memory() {
    Runtime.getRuntime().gc()
    SystemClock.sleep(500)
    val used = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() } / 1_048_576
    out("memory javaMb=$used nativeMb=${Debug.getNativeHeapAllocatedSize() / 1_048_576}")
  }

  private fun p(values: List<Double>, q: Double): String {
    if (values.isEmpty()) return "-"
    val sorted = values.sorted()
    return "%.1f".format(sorted[((sorted.size - 1) * q).toInt()])
  }

  private fun waitFor(condition: () -> Boolean) {
    val deadline = SystemClock.uptimeMillis() + 60_000
    while (!condition()) {
      if (SystemClock.uptimeMillis() > deadline) {
        out("timeout_waiting items=${viewModel.planItems.value.size} board=${viewModel.activePlanBoardId.value}")
        return
      }
      SystemClock.sleep(50)
    }
  }

  /** Every cell starts from the same rows, whatever the one before it ticked. */
  private fun reset() {
    val db = database.openHelper.writableDatabase
    db.execSQL("DELETE FROM plan_dependencies WHERE boardId = ?", arrayOf<Any>(boardId))
    db.execSQL("UPDATE plan_items SET parentId = NULL WHERE boardId = ?", arrayOf<Any>(boardId))
    db.execSQL("DELETE FROM plan_items WHERE boardId = ?", arrayOf<Any>(boardId))
    db.execSQL("DELETE FROM plan_mutations WHERE boardId = ?", arrayOf<Any>(boardId))
    db.execSQL("DELETE FROM plan_boards WHERE id = ?", arrayOf<Any>(boardId))
  }

  private suspend fun seed() {
    val dao = database.planDao()
    val now = System.currentTimeMillis()
    val today = ScheduleAnalysis.startOfDay(now)
    if (dao.getBoard(boardId) == null) {
      database.withTransaction {
        dao.insertBoard(
          PlanBoard(
            id = boardId, name = "Perf $n", nameKey = "perf $n",
            rank = dao.maxBoardRank() + 10_000L, createdAt = now, updatedAt = now,
          )
        )
        val columns =
          listOf("To do", "Doing", "Review", "Done").mapIndexed { index, name ->
            PlanColumn(
              id = "${boardId}_c$index", boardId = boardId, name = name, nameKey = name.lowercase(),
              rank = index * 1_000L, createdAt = now, updatedAt = now,
            )
          }
        dao.insertColumns(columns)
        val priorities = PlanPriority.All.toList()
        for (i in 0 until n) {
          // One task in five sits under the previous fifth; one in ten waits in the Inbox.
          val lead = i - i % 5
          val column = if ((lead / 5) % 10 == 0) null else columns[(lead / 5) % 4].id
          dao.insertItem(
            PlanItem(
              id = "${boardId}_i$i", boardId = boardId, columnId = column,
              parentId = if (i % 5 == 4) "${boardId}_i$lead" else null,
              title = "Task $i: prepare the quarterly review",
              notes = if (i % 3 == 0) "Notes for task $i, long enough to be realistic." else null,
              rank = i * 1_000L,
              dueAt = if (i % 2 == 0) today + (i % 30 + 1) * DAY else null,
              effortMinutes = 30 + (i % 4) * 30,
              priority = priorities[i % priorities.size],
              createdAt = now + i, updatedAt = now + i,
            )
          )
          if (i % 2 == 0) {
            val start = ScheduleAnalysis.startOfDayOffset(today, i % 30) + (9 + i % 8) * HOUR
            dao.insertBlock(
              PlanBlock(
                id = "${boardId}_b$i", planItemId = "${boardId}_i$i",
                startAt = start, endAt = start + HOUR, createdAt = now, updatedAt = now,
              )
            )
          }
          // Chains of ten, as a real plan has: half the tasks depend on the one two before.
          if (i % 20 >= 2 && i % 2 == 0) {
            dao.insertDependency(
              PlanDependency(
                id = "${boardId}_d$i", boardId = boardId, predecessorId = "${boardId}_i${i - 2}",
                successorId = "${boardId}_i$i", createdAt = now, updatedAt = now,
              )
            )
          }
        }
      }
    }
    if (screen == "day") {
      database.eventDao().insertEvents(
        (0 until n).map { i ->
          val start = today + 7 * HOUR + (i * 15L % 840) * 60_000L
          BriefingEvent(
            id = "perf_event_$i", title = "Meeting $i", startTime = start, endTime = start + HOUR,
            source = EventSource.MANUAL, description = null, isDeadline = false, isUrgent = false,
          )
        }
      )
    }
  }

  private companion object {
    const val HOUR = 3_600_000L
    const val DAY = 86_400_000L
  }
}
