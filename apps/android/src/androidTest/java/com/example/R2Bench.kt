package com.example

import android.content.Intent
import android.os.Build
import android.os.Debug
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Printer
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.core.BaselineComparison
import com.example.core.ScheduleAnalysis
import com.example.core.TaskVariance
import com.example.core.TimeFormatter
import com.example.data.backup.BackupManager
import com.example.data.database.AppDatabase
import com.example.data.model.BriefingEvent
import com.example.data.model.EventSource
import com.example.data.model.PlanBlock
import com.example.data.model.PlanBoard
import com.example.data.model.PlanColumn
import com.example.data.model.PlanDependency
import com.example.data.model.PlanItem
import com.example.data.prefs.SettingKeys
import com.example.data.repository.BriefingRepository
import com.example.data.repository.PlanRepository
import com.example.export.ImagePlanExporter
import com.example.export.PdfPlanLayout
import com.example.export.PdfRow
import com.example.ui.components.PlanDependencyManager
import com.example.ui.components.TaskEditorSheet
import com.example.ui.screens.BaselineComparisonDialog
import com.example.ui.theme.DailyBriefTheme
import com.example.ui.viewmodel.BaselineComparisonUiState
import com.example.ui.viewmodel.BriefingViewModel
import com.example.ui.viewmodel.PlanItemDraft
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

/** Measurement only. One invocation is one cell, so a crash in one cannot take the others along. */
@RunWith(AndroidJUnit4::class)
class R2Bench {
  private class Tape : Printer {
    private val spans = ArrayList<LongArray>()
    private val started = AtomicLong(0)

    override fun println(line: String) {
      if (line.startsWith(">")) started.set(System.nanoTime())
      else {
        val t = started.getAndSet(0)
        if (t != 0L) synchronized(spans) { spans += longArrayOf(t, System.nanoTime()) }
      }
    }

    fun since(t0: Long) = synchronized(spans) { spans.filter { it[1] >= t0 } }

    fun running() = started.get().let { it != 0L && System.nanoTime() - it > 8_000_000L }
  }

  private val inst = InstrumentationRegistry.getInstrumentation()
  private val ctx = inst.targetContext
  private val args = InstrumentationRegistry.getArguments()
  private val n = args.getString("n", "200").toInt()
  private val cell = args.getString("cell", "history")
  private val variant = args.getString("variant", "base")
  private val db by lazy { AppDatabase.getDatabase(ctx) }
  private val dao by lazy { db.planDao() }
  private val plans by lazy { PlanRepository(ctx) }
  private val repo by lazy { BriefingRepository(ctx) }
  private val tape = Tape()
  private val roots = Collections.synchronizedList(mutableListOf<ViewRootForTest>())
  private val board = "r2_$n"
  private val now = System.currentTimeMillis()
  private val today = ScheduleAnalysis.startOfDay(now)

  private fun out(s: String) {
    Log.i("R2", "R2B api=${Build.VERSION.SDK_INT} variant=$variant cell=$cell n=$n $s")
  }

  private inline fun ms(block: () -> Unit): Double {
    val t = System.nanoTime()
    block()
    return (System.nanoTime() - t) / 1e6
  }

  private fun report(name: String, v: List<Double>, extra: String = "") {
    val s = v.sorted()
    out(
      "$name median=%.1f min=%.1f max=%.1f samples=%d %s"
        .format(Locale.US, s[s.size / 2], s.first(), s.last(), s.size, extra)
    )
  }

  private inline fun bench(name: String, reps: Int = 10, warm: Int = 3, block: () -> Unit) {
    repeat(warm) { block() }
    report(name, List(reps) { ms(block) })
  }

  private fun outcome(name: String, block: () -> String) {
    val t = System.nanoTime()
    val text =
      try {
        "ok " + block()
      } catch (e: Throwable) {
        "THREW ${e.javaClass.simpleName}: ${e.message?.take(160)}"
      }
    out("$name after=%.0fms %s".format(Locale.US, (System.nanoTime() - t) / 1e6, text))
  }

  @Test
  fun run() {
    when (cell) {
      "parent" -> parent()
      "depPicker", "depRows" -> dependencies()
      "compare" -> compare()
      "unplanned" -> unplanned()
      "history" -> history()
      "baselines" -> baselines()
      "bigBaseline" -> bigBaseline()
      "bigUndo" -> bigUndo()
      "png" -> png()
      "misc" -> misc()
      "export" -> export()
      "pngTail" -> pngTail()
      "bigHistory" -> bigHistory()
      "backup" -> backup()
      else -> error("no such cell")
    }
  }

  // --- screens ---------------------------------------------------------------------------------

  private val tasks by lazy { (0 until n).map(::item) }

  private fun item(i: Int, notes: String? = "Notes for task $i, long enough to be realistic.") =
    PlanItem(
      id = "${board}_i%06d_aaaa-bbbb".format(i),
      boardId = board,
      title = "Task $i: prepare the quarterly review",
      notes = notes,
      rank = (i + 1) * 1_000L,
      effortMinutes = 45,
      createdAt = 1L + i,
      updatedAt = 1L + i,
    )

  private fun block(i: Int) =
    PlanBlock(
      id = "${board}_b%06d_aaaa-bbbb".format(i),
      planItemId = item(i).id,
      startAt = today - 90 * DAY + i * 60_000L,
      endAt = today - 90 * DAY + i * 60_000L + 2_700_000L,
      createdAt = 1,
      updatedAt = 1,
    )

  private fun launch(): ActivityScenario<MainActivity> {
    ViewRootForTest.onViewCreatedCallback = { roots += it }
    val scenario =
      ActivityScenario.launch<MainActivity>(Intent(ctx, MainActivity::class.java))
    inst.runOnMainSync { Looper.getMainLooper().setMessageLogging(tape) }
    return scenario
  }

  private fun show(content: @Composable () -> Unit) {
    val scenario = launch()
    SystemClock.sleep(2_000)
    scenario.onActivity { it.setContent { DailyBriefTheme(content = content) } }
    SystemClock.sleep(1_500)
  }

  private fun all(node: SemanticsNode): Sequence<SemanticsNode> =
    sequenceOf(node) + node.children.asSequence().flatMap(::all)

  /** Runs on the main thread. */
  private fun click(tag: String): Boolean {
    val node =
      roots.toList().asReversed().asSequence()
        .filter { it.view.isAttachedToWindow }
        .flatMap { all(it.semanticsOwner.unmergedRootSemanticsNode) }
        .firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag } ?: return false
    return node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() ?: false
  }

  /** Main-thread time from the action until the app has been quiet for 600 ms. */
  private fun act(name: String, block: () -> Unit) {
    val t0 = System.nanoTime()
    inst.runOnMainSync(block)
    settle(name, t0)
  }

  private fun settle(name: String, t0: Long) {
    val deadline = SystemClock.uptimeMillis() + 120_000
    var quiet = SystemClock.uptimeMillis()
    while (SystemClock.uptimeMillis() < deadline) {
      SystemClock.sleep(20)
      val t = SystemClock.uptimeMillis()
      val busy =
        tape.running() ||
          tape.since(System.nanoTime() - 50_000_000L).any { it[1] - it[0] > 8_000_000L }
      if (busy) quiet = t
      if (t - quiet > 600) break
    }
    val spans = tape.since(t0)
    val end = spans.filter { it[1] - it[0] > 2_000_000L }.maxOfOrNull { it[1] } ?: t0
    out(
      "$name settled=%.0f busy=%.0f longest=%.0f"
        .format(
          Locale.US,
          (end - t0) / 1e6,
          spans.sumOf { it[1] - it[0] } / 1e6,
          (spans.maxOfOrNull { it[1] - it[0] } ?: 0L) / 1e6,
        )
    )
  }

  private fun parent() {
    show {
      TaskEditorSheet(
        draft = PlanItemDraft(boardId = board, title = "New"),
        original = PlanItemDraft(boardId = board),
        isBusy = false,
        boards = listOf(boardRow()),
        columns = emptyList(),
        items = tasks,
        workSchedules = emptyList(),
        workScheduleDataLoaded = true,
        assignedWorkScheduleId = null,
        workScheduleAssignmentBusy = false,
        formatter = formatter,
        onDraftChange = {},
        onSwitchToEvent = null,
        onDismiss = {},
        onSave = {},
        onAssignWorkSchedule = {},
      )
    }
    openThrice("task_parent")
  }

  /** The first open is what a person feels; the next two say how much of it was warm-up. */
  private fun openThrice(tag: String) {
    act("open") { if (!click(tag)) out("CLICK_MISSED $tag") }
    out("windows=${roots.count { it.view.isAttachedToWindow }}")
    repeat(2) {
      inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
      SystemClock.sleep(1_500)
      act("reopen") { if (!click(tag)) out("CLICK_MISSED $tag") }
    }
  }

  private fun dependencies() {
    val rows = cell == "depRows"
    var open by mutableStateOf(!rows)
    val links =
      if (rows) {
        (1 until n).map { i ->
          PlanDependency(
            id = "d$i",
            boardId = board,
            predecessorId = tasks[i - 1].id,
            successorId = tasks[i].id,
            createdAt = 1,
            updatedAt = 1,
          )
        }
      } else emptyList()
    show {
      if (open) {
        AlertDialog(
          onDismissRequest = { open = false },
          title = { Text("Plan dependencies") },
          confirmButton = {},
          text = {
            // As GanttScreen hosts it in each variant.
            val bounded = Modifier.heightIn(max = 520.dp)
            PlanDependencyManager(
              boardId = board,
              items = tasks,
              dependencies = links,
              onAdd = {},
              onUpdate = { _, _ -> },
              onDelete = {},
              modifier =
                if (variant == "base") bounded.verticalScroll(rememberScrollState()) else bounded,
            )
          },
        )
      }
    }
    if (rows) {
      act("open") { open = true }
      repeat(2) {
        inst.runOnMainSync { open = false }
        SystemClock.sleep(1_500)
        act("reopen") { open = true }
      }
    } else {
      inst.runOnMainSync { if (!click("dependency_add")) out("CLICK_MISSED add") }
      SystemClock.sleep(1_500)
      openThrice("dependency_predecessor")
    }
  }

  private fun compare() {
    var open by mutableStateOf(false)
    val state =
      BaselineComparisonUiState(
        "b", "Before", now,
        BaselineComparison(
          tasks.map { TaskVariance(it.id, it.title, now, now + DAY, 45, 45) },
          "$n tasks moved later.",
        ),
      )
    show {
      if (open) BaselineComparisonDialog(state, tasks, formatter, {}, { open = false })
    }
    act("open") { open = true }
    repeat(2) {
      inst.runOnMainSync { open = false }
      SystemClock.sleep(1_500)
      act("reopen") { open = true }
    }
  }

  /** The real screen: "Plan my week" over a backlog. */
  private fun unplanned() {
    runBlocking {
      seed(blocks = false)
      activate()
    }
    val scenario = launch()
    var vm: BriefingViewModel? = null
    scenario.onActivity { vm = ViewModelProvider(it)[BriefingViewModel::class.java] }
    val model = vm!!
    SystemClock.sleep(3_000)
    waitFor { model.planItems.value.size == n }
    repeat(3) { i ->
      val t0 = System.nanoTime()
      inst.runOnMainSync { model.proposePlan() }
      waitFor { model.autoPlan.value != null }
      out("proposal after=%.0f".format(Locale.US, (System.nanoTime() - t0) / 1e6))
      settle(if (i == 0) "open" else "reopen", t0)
      out("unplaced=${model.autoPlan.value?.unplaced?.size}")
      inst.runOnMainSync { model.dismissPlanProposal() }
      SystemClock.sleep(1_500)
    }
  }

  private fun waitFor(condition: () -> Boolean) {
    val deadline = SystemClock.uptimeMillis() + 60_000
    while (!condition() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(10)
    if (!condition()) out("TIMED_OUT")
  }

  // --- data ------------------------------------------------------------------------------------

  private fun history() = runBlocking {
    seed(count = 50, blocks = false)
    val s = db.openHelper.writableDatabase
    // Half the journal belongs to this board, as with two plans in use. A one-task edit is ~1 kB.
    val state = "x".repeat(450)
    db.withTransaction {
      for (i in 0 until n) {
        s.execSQL(
          "INSERT INTO plan_mutations (id, boardId, mutationType, targetType, targetIdsJson, " +
            "summary, beforeJson, afterJson, status, origin, schemaVersion, createdAt, updatedAt, " +
            "expiresAt) VALUES (?, ?, 'item_edit', 'item', ?, 'Changed a task', ?, ?, 'applied', " +
            "'user', 1, ?, ?, 1)",
          arrayOf<Any?>(
            "mutation_%06d-aaaa-bbbb".format(i), if (i % 2 == 0) board else null,
            "[\"${item(i % 50).id}\"]", state, state, 1_000L + i, 1_000L + i,
          ),
        )
      }
    }
    bench("history200") { plans.observeMutationHistory(board, 200).first().size }
    bench("history30") { plans.observeMutationHistory(board, 30).first().size }
    bench("undoLatest_none") { plans.undoLatest(board) }
    s.query(
      "EXPLAIN QUERY PLAN SELECT id FROM plan_mutations WHERE boardId IS ? " +
        "ORDER BY createdAt DESC, id DESC LIMIT 200",
      arrayOf(board),
    ).use { c -> while (c.moveToNext()) out("plan ${c.getString(3)}") }
  }

  private fun baselines() = runBlocking {
    seed(blocks = true)
    repeat(3) { plans.captureBaseline(board, "Baseline $it") }
    bench("listBaselines") { plans.observeBaselines(board).first().size }
    val id = plans.observeBaselines(board).first().first().id
    bench("readBaseline", reps = 5, warm = 1) { plans.readBaseline(id) }
    report("restoreBaseline", List(3) { ms { plans.restoreBaselineWithUndo(id, board) } })
  }

  /** Ordinary notes, a long plan: is the baseline it takes one it can read again? */
  private fun bigBaseline() {
    runBlocking {
      seed(blocks = true, notes = "n".repeat(if (n >= 6_000) 60 else 500))
      activate()
    }
    var id = ""
    outcome("capture") { runBlocking { plans.captureBaseline(board, "Big").also { id = it.id }.name } }
    db.openHelper.readableDatabase
      .query("SELECT length(itemsJson) + length(blocksJson) FROM plan_baselines WHERE boardId = '$board'")
      .use { c -> if (c.moveToFirst()) out("rowBytes=${c.getLong(0)}") }
    outcome("list") { runBlocking { "${plans.observeBaselines(board).first().size}" } }
    outcome("read") { runBlocking { "${plans.readBaseline(id)?.first?.size}" } }
    val scenario = launch()
    SystemClock.sleep(8_000)
    scenario.onActivity { out("app survived opening the plan") }
  }

  private fun bigUndo() {
    runBlocking {
      seed(blocks = false, notes = "n".repeat(120))
      dao.insertColumn(
        PlanColumn("${board}_c", board, "Doing", "doing", 1_000L, null, 1, 1)
      )
    }
    outcome("bulkMove") {
      runBlocking {
        "${plans.moveItemsToColumnAtomicallyWithUndo(tasks.map { it.id }, "${board}_c", board).mutationId != null}"
      }
    }
    outcome("history") { runBlocking { "${plans.observeMutationHistory(board, 30).first().size}" } }
    outcome("undo") { runBlocking { "${plans.undoLatest(board).status}" } }
  }

  private fun png() {
    val rows = tasks.map { PdfRow(it.title, "45 min · 0% · 1 block") }
    val pages = PdfPlanLayout.pages("Plan", "now", rows)
    repeat(3) {
      outcome("render") {
        val native0 = Debug.getNativeHeapAllocatedSize()
        val bytes = ImagePlanExporter.render(pages)
        "bytes=${bytes.size} native0=${native0 / 1_048_576}MB maxHeap=${Runtime.getRuntime().maxMemory() / 1_048_576}MB"
      }
    }
    if (n == 100) {
      val mine = decode(ImagePlanExporter.render(pages))
      val old = decode(OldImagePlanExporter.render(pages))
      out("samePixelsAsMain=${mine.contentEquals(old)} pixels=${mine.size}")
    }
  }

  /** Pressing "Export as image": how long the screen is stuck, and when the picture is ready. */
  private fun export() {
    runBlocking {
      seed(blocks = false)
      activate()
    }
    val scenario = launch()
    var vm: BriefingViewModel? = null
    scenario.onActivity { vm = ViewModelProvider(it)[BriefingViewModel::class.java] }
    val model = vm!!
    val watching =
      kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main)
        .launch { model.planGanttItems.collect {} }
    waitFor { model.planGanttItems.value.size == n }
    SystemClock.sleep(4_000)
    repeat(3) {
      val ready = AtomicLong(0)
      val t0 = System.nanoTime()
      act("export") { model.exportActivePlanPng { ready.set(System.nanoTime()) } }
      waitFor { ready.get() != 0L }
      out("exportReady after=%.0fms ok".format(Locale.US, (ready.get() - t0) / 1e6))
    }
    watching.cancel()
  }

  /** Is every row of the plan in the picture? */
  private fun pngTail() {
    val png =
      ImagePlanExporter.render(
        PdfPlanLayout.pages("Plan", "now", tasks.map { PdfRow(it.title, "45 min") })
      )
    @Suppress("DEPRECATION")
    val decoder =
      requireNotNull(android.graphics.BitmapRegionDecoder.newInstance(png, 0, png.size, false))
    var drawn = 0
    var last = -1
    // Decoding a region starts from the top of the picture each time, so look at every 100th row.
    val looked = (99 until n step 100).toList()
    for (i in looked) {
      val y = 160 + 44 * i
      val part = decoder.decodeRegion(android.graphics.Rect(0, y - 34, 1400, y + 10), null)
      val pixels = IntArray(part.width * part.height)
      part.getPixels(pixels, 0, part.width, 0, 0, part.width, part.height)
      if (pixels.any { it != -1 }) {
        drawn++
        last = i
      }
      part.recycle()
    }
    out("rowsDrawn=$drawn of ${looked.size} looked at, last=$last height=${decoder.height}")
  }

  /** Moving a project of [n] subtasks from the task editor, then opening the plan. */
  private fun bigHistory() {
    runBlocking {
      seed(blocks = false, notes = "n".repeat(4_000))
      dao.insertColumn(PlanColumn("${board}_c", board, "Doing", "doing", 1_000L, null, 1, 1))
      db.openHelper.writableDatabase.execSQL(
        "UPDATE plan_items SET parentId = ? WHERE id <> ?",
        arrayOf(item(0).id, item(0).id),
      )
      activate()
    }
    outcome("moveProject") {
      runBlocking {
        val first = requireNotNull(dao.getItem(item(0).id))
        plans.saveItemWithUndo(
          com.example.data.repository.PlanItemInput(
            id = first.id, boardId = board, columnId = "${board}_c", title = first.title,
            notes = first.notes.orEmpty(), effortMinutes = first.effortMinutes,
          )
        )
        "moved"
      }
    }
    db.openHelper.readableDatabase
      .query("SELECT length(beforeJson) + length(afterJson) FROM plan_mutations")
      .use { c -> if (c.moveToFirst()) out("rowBytes=${c.getLong(0)}") }
    outcome("history") { runBlocking { "${plans.observeMutationHistory(board, 30).first().size}" } }
    val scenario = launch()
    SystemClock.sleep(8_000)
    scenario.onActivity { out("app survived opening the plan") }
  }

  /** Can a backup be read again by the phone that just wrote it? */
  private fun backup() {
    runBlocking { seed(blocks = true) }
    val manager = BackupManager(ctx)
    var bytes = ByteArray(0)
    outcome("backupWrite") {
      bytes = manager.exportBackup()
      "bytes=${bytes.size}"
    }
    outcome("backupRead") { "${manager.previewBackup(bytes)}".take(80) }
  }

  private fun decode(png: ByteArray): IntArray {
    val b = android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size)
    return IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
  }

  /** Leads that are measured on main only, to be kept or ruled out. */
  private fun misc() {
    runBlocking {
      seed(blocks = true)
      dao.insertColumn(PlanColumn("${board}_c", board, "Doing", "doing", 1_000L, null, 1, 1))
      activate()
      bench("bulkMove", reps = 3, warm = 1) {
        plans.moveItemsToColumnAtomicallyWithUndo(tasks.map { it.id }, "${board}_c", board)
        plans.undoLatest(board)
      }
      val events =
        (0 until n * 2).map { i ->
          BriefingEvent(
            id = "e$i", title = "Meeting $i", startTime = today - 300 * DAY + i * 3_600_000L,
            endTime = today - 300 * DAY + i * 3_600_000L + 1_800_000L, source = EventSource.DEVICE,
            description = "Agenda", isDeadline = false, isUrgent = false, kanbanBoard = board,
          )
        }
      bench("insertEvents x2", reps = 5, warm = 1) { db.eventDao().insertEvents(events) }
      bench("eventsForBoard x2") { repo.eventsForBoard(board).first().size }
      bench("writeSetting") { repo.writeSetting("r2_probe", System.nanoTime().toString()) }
      val backup = BackupManager(ctx)
      var bytes = ByteArray(0)
      bench("backupExport", reps = 3, warm = 1) { bytes = backup.exportBackup() }
      bench("backupPreview", reps = 3, warm = 1) { backup.previewBackup(bytes) }
      report("backupRestore", List(2) { ms { backup.restoreBackup(bytes) } }, "bytes=${bytes.size}")
    }
    val scenario = launch()
    var vm: BriefingViewModel? = null
    scenario.onActivity { vm = ViewModelProvider(it)[BriefingViewModel::class.java] }
    waitFor { vm!!.planItems.value.size == n }
    SystemClock.sleep(4_000)
    repeat(3) {
      act("settingWriteWithAppOpen") { vm!!.setPlanView("Outline") }
      act("completeOneTask") { vm!!.togglePlanItemComplete(vm!!.planItems.value.first()) }
    }
  }

  // --- seeding ---------------------------------------------------------------------------------

  private fun boardRow() =
    PlanBoard(id = board, name = board, nameKey = board, rank = 9_000_000L, createdAt = 1, updatedAt = 1)

  private suspend fun activate() {
    repo.writeSetting(SettingKeys.ACTIVE_PLAN_BOARD_ID, board)
    repo.writeSetting(SettingKeys.PLAN_VIEW, "Outline")
    repo.writeSetting(SettingKeys.HOME_DESTINATION, "Plan")
  }

  private suspend fun seed(count: Int = n, blocks: Boolean, notes: String? = null) {
    plans.ensureCatalog()
    val s = db.openHelper.writableDatabase
    // Every cell starts from an app with one seeded plan and nothing else in the way.
    s.execSQL("DELETE FROM plan_baselines")
    s.execSQL("DELETE FROM plan_mutations")
    s.execSQL("DELETE FROM plan_dependencies")
    s.execSQL("DELETE FROM plan_blocks")
    s.execSQL("DELETE FROM plan_items")
    s.execSQL("DELETE FROM briefing_events")
    s.execSQL("DELETE FROM plan_columns WHERE boardId LIKE 'r2_%'")
    s.execSQL("DELETE FROM plan_boards WHERE id LIKE 'r2_%'")
    dao.insertBoard(boardRow())
    db.withTransaction {
      for (i in 0 until count) {
        dao.insertItem(if (notes == null) item(i) else item(i, notes))
        if (blocks) dao.insertBlock(block(i))
      }
    }
  }

  private val formatter = TimeFormatter(true, Locale.US)

  private companion object {
    const val DAY = 86_400_000L
  }
}
