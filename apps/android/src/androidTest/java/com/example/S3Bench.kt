package com.example

import android.content.Intent
import android.os.Build
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.util.Printer
import android.view.InputDevice
import android.view.MotionEvent
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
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
import com.example.data.model.PlanItem
import com.example.data.model.PlanPriority
import com.example.data.prefs.SettingKeys
import com.example.data.repository.BriefingRepository
import com.example.data.repository.PlanRepository
import com.example.ui.viewmodel.AgendaGrouping
import com.example.ui.viewmodel.BriefingViewModel
import com.example.ui.viewmodel.HomeCard
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

/** Measurement only. One invocation is one screen, so a crash in one cannot take the others along. */
@RunWith(AndroidJUnit4::class)
class S3Bench {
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

    fun clear() = synchronized(spans) { spans.clear() }

    fun running() = started.get().let { it != 0L && System.nanoTime() - it > 8_000_000L }
  }

  private class Sample(val settled: Double, val busy: Double, val longest: Double, val cpu: Double)

  private val inst = InstrumentationRegistry.getInstrumentation()
  private val ctx = inst.targetContext
  private val args = InstrumentationRegistry.getArguments()
  private val n = args.getString("n", "100").toInt()
  private val busyDay = args.getString("day", "15").toInt()
  private val perDay = args.getString("per", "15").toInt()
  private val cell = args.getString("cell", "home")
  private val variant = args.getString("variant", "base")
  private val reps = args.getString("reps", "10").toInt()
  private val db by lazy { AppDatabase.getDatabase(ctx) }
  private val repo by lazy { BriefingRepository(ctx) }
  private val tape = Tape()
  private val roots = Collections.synchronizedList(mutableListOf<ViewRootForTest>())
  private val board = "s3_$n"
  private val now = System.currentTimeMillis()
  private val today = ScheduleAnalysis.startOfDay(now)
  private lateinit var vm: BriefingViewModel
  private lateinit var scenario: ActivityScenario<MainActivity>

  private fun out(s: String) {
    Log.i("S3", "S3B api=${Build.VERSION.SDK_INT} variant=$variant cell=$cell n=$n day=$busyDay $s")
  }

  @Test
  fun run() {
    runBlocking {
      PlanRepository(ctx).ensureCatalog()
      seed()
    }
    val home =
      when (cell) {
        "home", "settings", "rotate" -> "Home"
        "agenda", "timeline", "week" -> "Calendar"
        else -> "Plan"
      }
    set(SettingKeys.HOME_DESTINATION, home)
    set(SettingKeys.CALENDAR_VIEW, if (cell == "week") "Week" else "Agenda")
    set(SettingKeys.PLAN_VIEW, if (cell == "board") "Board" else "Outline")
    set(SettingKeys.PLAN_OUTLINE_QUERY, "")
    set(SettingKeys.PLAN_OUTLINE_COLLAPSED, SettingKeys.encodeList(emptyList()))
    set(SettingKeys.WEEK_SPAN_DAYS, "7")
    set(SettingKeys.HOME_CARDS, SettingKeys.encodeList(HomeCard.Defaults.map { it.key }))
    ViewRootForTest.onViewCreatedCallback = { roots += it }
    inst.runOnMainSync { Looper.getMainLooper().setMessageLogging(tape) }
    val t0 = System.nanoTime()
    scenario = ActivityScenario.launch(Intent(ctx, MainActivity::class.java))
    scenario.onActivity { vm = ViewModelProvider(it)[BriefingViewModel::class.java] }
    report("launch", listOf(settle(t0, Process.getElapsedCpuTime(), 2_500)))
    if (home == "Plan") waitFor { vm.planItems.value.size == n }
    when (cell) {
      "home" -> home()
      "agenda" -> agenda()
      "timeline" -> timeline()
      "week" -> week()
      "outline" -> outline()
      "board" -> board()
      "palette" -> palette()
      "editors" -> editors()
      "settings" -> settings()
      "rotate" -> rotate()
      "typing" -> typing()
      "fields" -> fields()
      "scrolls" -> scrolls()
      "busy" -> whileSyncing()
      else -> error("no such cell")
    }
    inst.runOnMainSync { Looper.getMainLooper().setMessageLogging(null) }
    out("done")
  }

  // --- screens ---------------------------------------------------------------------------------

  private fun home() {
    repeated("tab_to_calendar_agenda", { click("tab_Calendar") }) { click("tab_Home") }
    repeated("tab_to_home", { click("tab_Home") }) { click("tab_Calendar") }
    act { click("tab_Home") }
    repeated("event_changed", { touchEvent() })
    repeated("task_changed", { touchTask() })
    set(SettingKeys.HOME_CARDS, SettingKeys.encodeList(listOf("focus", "progress", "actions", "upnext", "attention", "health", "board")))
    pause()
    repeated("event_changed_all_cards", { touchEvent() })
    scroll("scroll_all_cards")
  }

  private fun agenda() {
    waitFor { vm.selectedDayEvents.value.size == busyDay }
    repeated("next_day", { vm.shiftDay(1) }) { vm.shiftDay(-1) }
    repeated("timeline_to_agenda", { vm.setCalendarView("Agenda") }) { vm.setCalendarView("Timeline") }
    act { vm.setCalendarView("Agenda") }
    repeated("tab_away_and_back", { click("tab_Calendar") }) { click("tab_Home") }
    repeated("event_changed", { touchEvent() })
    repeated("group_changed", { vm.setAgendaGrouping(AgendaGrouping.Priority) }) {
      vm.setAgendaGrouping(AgendaGrouping.Time)
    }
    repeated("unfold_agenda", { vm.toggleSection("agenda") }) { vm.toggleSection("agenda") }
    scroll("scroll")
  }

  private fun timeline() {
    repeated("agenda_to_timeline", { vm.setCalendarView("Timeline") }) { vm.setCalendarView("Agenda") }
    act { vm.setCalendarView("Timeline") }
    repeated("next_day", { vm.shiftDay(1) }) { vm.shiftDay(-1) }
    repeated("event_changed", { touchEvent() })
    scroll("scroll")
    drag("drag_block", "timeline_block", dx = 0f, dy = 300f)
    dismiss("timeline_move_cancel")
  }

  private fun week() {
    waitFor { vm.weekEvents.value.isNotEmpty() }
    repeated("timeline_to_week_7", { vm.setCalendarView("Week") }) { vm.setCalendarView("Timeline") }
    act { vm.setCalendarView("Week") }
    repeated("event_changed_7", { touchEvent() })
    scroll("scroll_7")
    set(SettingKeys.WEEK_SPAN_DAYS, "30")
    pause()
    repeated("timeline_to_week_30", { vm.setCalendarView("Week") }) { vm.setCalendarView("Timeline") }
    act { vm.setCalendarView("Week") }
    repeated("event_changed_30", { touchEvent() })
    scroll("scroll_30")
  }

  private fun outline() {
    repeated("board_to_outline", { vm.setPlanView("Outline") }) { vm.setPlanView("Board") }
    act { vm.setPlanView("Outline") }
    val text = "quarterly review"
    var typed = 0
    repeated("filter_key", { vm.setOutlineQuery(text.take(++typed)) })
    act { vm.setOutlineQuery("") }
    repeated("tick", { click("plan_item_complete") })
    repeated("unfold", { click("plan_item_fold") }) { click("plan_item_fold") }
    scroll("scroll")
    repeated("tab_away_and_back", { click("tab_Plan") }) { click("tab_Home") }
    repeated("select", { longClick("plan_item") })
  }

  private fun board() {
    repeated("outline_to_board", { vm.setPlanView("Board") }) { vm.setPlanView("Outline") }
    act { vm.setPlanView("Board") }
    repeated("tick", { vm.planItems.value.first().let(vm::togglePlanItemComplete) })
    scroll("scroll")
    act { vm.setPlanView("Outline") }
    act { vm.setPlanView("Board") }
    drag("drag_card", "plan_board_item", dx = 200f, dy = 200f)
    dismiss("board_batch_move_cancel")
    act { click("board_select") }
    repeated("select_all", { click("board_select_all") }) { click("board_clear_selection") }
    report("open_move_menu", listOf(act { click("board_batch_move") }))
    report("move_preview", listOf(act { click("board_move_destination_inbox") }))
  }

  private fun palette() {
    repeated("open", { click("global_search") }) { back("palette_query") }
    act { click("global_search") }
    val text = "quarterly review"
    var typed = 0
    repeated("key", { type("palette_query", text.take(++typed)) })
  }

  private fun editors() {
    repeated("open_task", { click("plan_item") }) { back("task_title") }
    act { click("plan_item") }
    val title =
      onMain {
        nodes("task_title").flatMap(::all)
          .firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.EditableText)?.text }.orEmpty()
      }
    var i = 0
    repeated("task_title_key", { type("task_title", "Prepare the review ".repeat(2).take(8 + i++)) })
    // Put the title back, so closing the sheet does not ask about unsaved work.
    act { type("task_title", title) }
    act { back("task_title") }
    pause()
    act { click("tab_Calendar") }
    repeated("open_event", { click("add_event") }) { back("editor_title") }
    act { click("add_event") }
    i = 0
    repeated("event_title_key", { type("editor_title", "Meet with the team ".repeat(2).take(8 + i++)) })
  }

  private fun settings() {
    repeated("open", { click("open_settings") }) { click("tab_Home") }
    act { click("open_settings") }
    for (c in listOf("connections", "planning", "brief", "notifications", "data", "customize")) {
      val first = act { click("settings_category_$c") }
      report("expand_$c", listOf(first))
    }
    repeated("density", { vm.setDensity(com.example.ui.theme.UiDensity.entries[(k++) % com.example.ui.theme.UiDensity.entries.size]) })
    repeated("accent", { vm.setThemeAccent(com.example.ui.theme.Accents.all[(k++) % com.example.ui.theme.Accents.all.size].key) })
    scroll("scroll")
  }

  private var k = 0

  /** Real key presses into the Outline filter, at the pace of a slow, a normal and a fast typist. */
  private fun typing() {
    act { click("plan_overflow") }
    act { click("plan_menu_view_options") }
    for (load in listOf("idle", "sync")) for (gap in listOf(250L, 120L, 60L)) typeInto("outline_query", load, gap, "outlineQuery")
    // The sheet was closed right after the last key: what the list is filtered by must be the word.
    back("outline_query")
    pause()
    // Controls: other boxes, typed by the same hand.
    act { click("plan_item") }
    for (gap in listOf(120L, 60L)) typeInto("task_title", "idle", gap, null)
  }

  private fun fields() {
    act { click("open_settings") }
    // Customize starts open and pushes the rest off the screen.
    act { click("settings_category_customize") }
    pause()
    act { click("settings_category_connections") }
    pause()
    for (gap in listOf(120L, 60L)) typeInto("notion_db", "idle", gap, null)
    act { click("settings_category_brief") }
    pause()
    for (gap in listOf(120L, 60L)) typeInto("key_name", "idle", gap, null)
    act { click("settings_category_customize") }
    pause()
    for (gap in listOf(120L, 60L)) typeInto("profile_name", "idle", gap, null)
  }

  private fun typeInto(tag: String, load: String, gap: Long, stored: String?) {
    val text = "quarterly review"
    var intact = 0
    var kept = 0
    val got = mutableListOf<String>()
    repeat(10) {
      act { type(tag, "") }
      act { nodes(tag).flatMap(::all).firstNotNullOfOrNull { n -> n.config.getOrNull(SemanticsActions.RequestFocus)?.action } }
      pause()
      val writer = if (load == "sync") rewriteWindow() else null
      for (c in text) {
        val t = SystemClock.uptimeMillis()
        inst.sendStringSync(c.toString())
        val left = gap - (SystemClock.uptimeMillis() - t)
        if (left > 0) SystemClock.sleep(left)
      }
      writer?.join()
      SystemClock.sleep(700)
      val shown =
        onMain { nodes(tag).flatMap(::all).firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.EditableText)?.text } }
      if (shown == text) intact++ else got += "'$shown'"
      if (stored != null && vm.outlineQuery.value == text) kept++
    }
    out("R typed_${tag}_${load}_${gap}ms intact=$intact/10 " + (if (stored != null) "stored=$kept/10 " else "") + "got=${got.take(3)}")
  }

  /** What a sync commits: every calendar row in its window read, deleted and written again. */
  private fun rewriteWindow(): Thread {
    val sources = listOf(EventSource.GOOGLE)
    val from = ScheduleAnalysis.startOfDayOffset(today, -7)
    val to = ScheduleAnalysis.startOfDayOffset(today, 30)
    return Thread {
        runBlocking {
          val t = System.nanoTime()
          var rows = 0
          db.withTransaction {
            val old = db.eventDao().getEventsBySourcesInRange(sources, from, to)
            rows = old.size
            db.eventDao().clearEventsBySourcesInRange(sources, from, to)
            db.eventDao().insertEvents(old)
          }
          if (k++ < 6) out("sync_commit rows=$rows ms=${(System.nanoTime() - t) / 1_000_000}")
        }
      }
      .also { it.start() }
  }

  private fun scrolls() {
    act { vm.setPlanView("Outline") }
    scroll("scroll_outline")
    act { vm.setPlanView("Board") }
    scroll("scroll_board")
    drag("drag_card", "plan_board_item", dx = 200f, dy = 200f)
    dismiss("board_batch_move_cancel")
    act { click("tab_Home") }
    set(SettingKeys.HOME_CARDS, SettingKeys.encodeList(listOf("focus", "progress", "actions", "upnext", "attention", "health", "board")))
    pause()
    scroll("scroll_home")
    act { click("tab_Calendar") }
    act { vm.setCalendarView("Agenda") }
    scroll("scroll_agenda")
  }

  /** How long a view switch takes to show while a sync is committing, against an idle one. */
  private fun whileSyncing() {
    for (load in listOf("idle", "sync")) {
      val waits =
        List(10) {
          act { vm.setCalendarView("Agenda") }
          val writer = if (load == "sync") rewriteWindow() else null
          if (writer != null) SystemClock.sleep(5)
          val t = System.nanoTime()
          inst.runOnMainSync { vm.setCalendarView("Timeline") }
          while (vm.calendarView.value != "Timeline") SystemClock.sleep(1)
          val waited = (System.nanoTime() - t) / 1e6
          writer?.join()
          pause()
          waited
        }
          .sorted()
      out("R switch_wait_$load longest=%.0f[%.0f..%.0f]".format(Locale.US, waits[5], waits.first(), waits.last()))
    }
  }

  private fun rotate() {
    for (tab in listOf("tab_Home", "tab_Calendar", "tab_Plan")) {
      act { click(tab) }
      pause()
      val samples =
        List(8) {
          tape.clear()
          val cpu = Process.getElapsedCpuTime()
          val t0 = System.nanoTime()
          scenario.recreate()
          settle(t0, cpu, 700)
        }
      report("recreate_$tab", samples.drop(2))
    }
  }

  // --- driving ---------------------------------------------------------------------------------

  private fun set(key: String, value: String) = runBlocking { repo.writeSetting(key, value) }

  private fun pause() = SystemClock.sleep(1_500)

  private fun touchEvent() {
    Thread {
        runBlocking {
          val e = db.eventDao().getEventById("s3_e_0_${busyDay / 2}")
          if (e == null) out("no_event") else db.eventDao().insertEvents(listOf(e.copy(title = "Changed ${k++}")))
        }
      }
      .start()
  }

  private fun touchTask() {
    vm.planItems.value.firstOrNull()?.let(vm::togglePlanItemComplete) ?: out("no_task")
  }

  private fun all(node: SemanticsNode): Sequence<SemanticsNode> =
    sequenceOf(node) + node.children.asSequence().flatMap(::all)

  private fun nodes(tag: String) =
    roots.toList().asReversed().asSequence()
      .filter { it.view.isAttachedToWindow && it.view.isShown }
      .flatMap { all(it.semanticsOwner.unmergedRootSemanticsNode) }
      .filter { it.config.getOrNull(SemanticsProperties.TestTag) == tag }

  private fun <T> onMain(block: () -> T): T {
    var value: T? = null
    inst.runOnMainSync { value = block() }
    @Suppress("UNCHECKED_CAST") return value as T
  }


  /**
   * Finds the node now and returns the action a tap would run, so that [act] can start its clock
   * after the search.
   */
  private fun click(tag: String): Any? {
    val action =
      nodes(tag).flatMap(::all).firstNotNullOfOrNull { it.config.getOrNull(SemanticsActions.OnClick)?.action }
    if (action == null) out("MISSING $tag")
    return action
  }

  private fun longClick(tag: String): Any? {
    val action = nodes(tag).firstNotNullOfOrNull { it.config.getOrNull(SemanticsActions.OnLongClick)?.action }
    if (action == null) out("MISSING long $tag")
    return action
  }

  private fun type(tag: String, text: String): Any? {
    val action = nodes(tag).flatMap(::all).firstNotNullOfOrNull { it.config.getOrNull(SemanticsActions.SetText)?.action }
    if (action == null) {
      out("MISSING text $tag")
      return null
    }
    return { action(AnnotatedString(text)) }
  }

  /** Through the input queue, so a dialog's own window gets it; a keyboard may eat the first one. */
  private fun back(tag: String) {
    Thread {
        var tries = 0
        while (tries++ < 3 && onMain { nodes(tag).any() }) {
          inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
          SystemClock.sleep(200)
        }
      }
      .start()
  }

  private fun dismiss(tag: String) {
    act { if (nodes(tag).any()) click(tag) else null }
  }

  private fun act(block: () -> Any?): Sample {
    tape.clear()
    var cpu = Process.getElapsedCpuTime()
    var t0 = System.nanoTime()
    var action: Any? = null
    inst.runOnMainSync { action = block() }
    (action as? Function0<*>)?.let {
      tape.clear()
      cpu = Process.getElapsedCpuTime()
      t0 = System.nanoTime()
      inst.runOnMainSync { it() }
    }
    return settle(t0, cpu, 250)
  }

  private fun repeated(name: String, block: () -> Any?) = repeated(name, block) {}

  /** Two warm-up rounds, then the samples, then one more under the stack sampler. */
  private fun repeated(name: String, block: () -> Any?, between: () -> Any?) {
    val samples = mutableListOf<Sample>()
    repeat(reps + 2) {
      act(between)
      val s = act(block)
      if (it >= 2) samples += s
    }
    report(name, samples)
    act(between)
    profiled(name) { act(block) }
  }

  private fun settle(t0: Long, cpu0: Long, minimumMs: Long): Sample {
    val begun = SystemClock.uptimeMillis()
    val deadline = begun + 60_000
    var quiet = begun
    while (SystemClock.uptimeMillis() < deadline) {
      SystemClock.sleep(20)
      val t = SystemClock.uptimeMillis()
      val busy =
        tape.running() ||
          tape.since(System.nanoTime() - 50_000_000L).any { it[1] - it[0] > 6_000_000L }
      if (busy) quiet = t
      if (t - quiet > 400 && t - begun > minimumMs) break
    }
    val cpu = (Process.getElapsedCpuTime() - cpu0).toDouble()
    val spans = tape.since(t0)
    val end = spans.filter { it[1] - it[0] > 2_000_000L }.maxOfOrNull { it[1] } ?: t0
    return Sample(
      (end - t0) / 1e6,
      spans.sumOf { it[1] - it[0] } / 1e6,
      (spans.maxOfOrNull { it[1] - it[0] } ?: 0L) / 1e6,
      cpu,
    )
  }

  private fun report(name: String, samples: List<Sample>) {
    fun f(label: String, pick: (Sample) -> Double): String {
      val v = samples.map(pick).sorted()
      return "$label=%.0f[%.0f..%.0f]".format(Locale.US, v[v.size / 2], v.first(), v.last())
    }
    out(
      "R $name samples=${samples.size} ${f("busy") { it.busy }} ${f("longest") { it.longest }} " +
        "${f("settled") { it.settled }} ${f("cpu") { it.cpu }}"
    )
  }

  /** Which of the app's own functions the main thread was in, by share of samples. */
  private fun profiled(name: String, block: () -> Unit) {
    val main = Looper.getMainLooper().thread
    val hits = HashMap<String, Int>()
    val leaves = HashMap<String, Int>()
    var total = 0
    var on = true
    val sampler = Thread {
      while (on) {
        SystemClock.sleep(2)
        if (tape.running()) {
          total++
          val stack = main.stackTrace
          val names = stack.map { it.className.substringAfterLast('.') + "." + it.methodName }
          val phase =
            when {
              names.any { "nSyncAndDrawFrame" in it || "nDrawRenderNode" in it } -> "gpuWait"
              names.any { "Recomposer" in it && "ecompose" in it || "ComposerImpl.recompose" in it } -> "compose"
              names.any { "measureAndLayout" in it } -> "layout"
              names.any { "updateRootDisplayList" in it || "updateDisplayList" in it } -> "draw"
              names.any { "InputMethod" in it || "InputConnection" in it } -> "ime"
              names.any { "dispatchTouchEvent" in it || "dispatchKeyEvent" in it } -> "input"
              else -> "other"
            }
          leaves[phase] = (leaves[phase] ?: 0) + 1
          names.firstOrNull()?.let { leaves["@$it"] = (leaves["@$it"] ?: 0) + 1 }
          stack
            .filter { it.className.startsWith("com.example") && !it.className.contains("S3Bench") }
            .map { it.className.substringAfterLast('.').substringBefore("Kt$") + "." + it.methodName.substringBefore("$") }
            .toSet()
            .forEach { hits[it] = (hits[it] ?: 0) + 1 }
        }
      }
    }
    sampler.start()
    block()
    on = false
    sampler.join()
    if (total < 5) return
    out("L $name samples=$total " + leaves.entries.sortedByDescending { it.value }.take(14).joinToString { "${it.key}=${it.value * 100 / total}%" })
    val top = hits.entries.sortedByDescending { it.value }.filterNot { it.key.contains("DailyBriefApp") || it.key.contains("MainActivity") || it.key.contains("Theme") }
    out("P $name samples=$total " + top.take(12).joinToString { "${it.key}=${it.value * 100 / total}%" })
  }

  private fun scroll(name: String) {
    val m = ctx.resources.displayMetrics
    val x = m.widthPixels * 0.6f
    val bottom = m.heightPixels * 0.62f
    val travel = m.heightPixels * 0.35f
    val frames = mutableListOf<Double>()
    val longest = mutableListOf<Double>()
    repeat(10) {
      tape.clear()
      val t0 = System.nanoTime()
      val down = SystemClock.uptimeMillis()
      send(down, MotionEvent.ACTION_DOWN, x, bottom)
      for (step in 1..12) {
        SystemClock.sleep(8)
        send(down, MotionEvent.ACTION_MOVE, x, bottom - travel * step / 12f)
      }
      send(down, MotionEvent.ACTION_UP, x, bottom - travel)
      SystemClock.sleep(1_000)
      val spans = tape.since(t0).map { (it[1] - it[0]) / 1e6 }
      frames += spans
      longest += spans.maxOrNull() ?: 0.0
    }
    val s = longest.sorted()
    out(
      "R $name samples=10 longest=%.0f[%.0f..%.0f] over16=%d over50=%d busy=%.0f"
        .format(Locale.US, s[5], s.first(), s.last(), frames.count { it > 16.7 }, frames.count { it > 50 }, frames.sum())
    )
  }

  /** A held finger: the long press, then 60 small moves at display rate. */
  private fun drag(name: String, tag: String, dx: Float, dy: Float) {
    val m = ctx.resources.displayMetrics
    val at =
      onMain {
        nodes(tag)
          .map { node ->
            val origin = IntArray(2)
            roots.first { it.view.isAttachedToWindow }.view.getLocationOnScreen(origin)
            node.boundsInRoot.translate(origin[0].toFloat(), origin[1].toFloat())
          }
          .firstOrNull { it.height > 20 && it.center.y > m.heightPixels * 0.3f && it.center.y < m.heightPixels * 0.6f }
      }
    if (at == null) return out("MISSING drag $tag")
    val x = at.left + minOf(at.width / 3, 200f)
    val y = at.center.y
    val down = SystemClock.uptimeMillis()
    send(down, MotionEvent.ACTION_DOWN, x, y)
    SystemClock.sleep(900)
    tape.clear()
    val t0 = System.nanoTime()
    repeat(60) {
      SystemClock.sleep(16)
      send(down, MotionEvent.ACTION_MOVE, x + dx * it / 60, y + dy * it / 60)
    }
    val spans = tape.since(t0).map { (it[1] - it[0]) / 1e6 }
    profiled(name) {
      repeat(60) {
        SystemClock.sleep(16)
        send(down, MotionEvent.ACTION_MOVE, x + dx * (60 - it) / 60, y + dy * (60 - it) / 60)
      }
    }
    send(down, MotionEvent.ACTION_UP, x + 8, y + 40)
    pause()
    out(
      "R $name moves=60 busy=%.0f longest=%.0f over16=%d over8=%d"
        .format(Locale.US, spans.sum(), spans.maxOrNull() ?: 0.0, spans.count { it > 16.7 }, spans.count { it > 8 })
    )
  }

  private fun send(down: Long, action: Int, x: Float, y: Float) {
    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
    event.source = InputDevice.SOURCE_TOUCHSCREEN
    runCatching { inst.sendPointerSync(event) }.onFailure { out("touch_failed ${it.message}") }
    event.recycle()
  }

  private fun waitFor(condition: () -> Boolean) {
    val deadline = SystemClock.uptimeMillis() + 30_000
    while (!condition()) {
      if (SystemClock.uptimeMillis() > deadline) return out("timeout_waiting")
      SystemClock.sleep(50)
    }
  }

  // --- rows ------------------------------------------------------------------------------------

  private suspend fun seed() {
    val dao = db.planDao()
    db.openHelper.writableDatabase.execSQL("DELETE FROM briefing_events")
    val events = mutableListOf<BriefingEvent>()
    // Today and tomorrow are the crowded days; the rest of the year is ordinary.
    val days = if (n >= 1_000) 350 else 60
    for (d in -days / 2 until days / 2) {
      val start = ScheduleAnalysis.startOfDayOffset(today, d)
      val count = if (d == 0 || d == 1) busyDay else perDay
      for (i in 0 until count) {
        val from = start + 7 * HOUR + (i * 840L / count) * 60_000L
        events +=
          BriefingEvent(
            id = "s3_e_${d}_$i",
            title = "Meeting $i with the planning team",
            startTime = from,
            endTime = from + (if (count > 20) 20 else 45) * 60_000L,
            source = if (i % 3 == 0) EventSource.MANUAL else EventSource.GOOGLE,
            description = if (i % 2 == 0) "Agenda and notes for meeting $i" else null,
            isDeadline = i % 12 == 5,
            isUrgent = i % 9 == 4,
            location = "Room ${i % 7}",
          )
      }
    }
    events.chunked(500).forEach { db.eventDao().insertEvents(it) }
    if (dao.getBoard(board) == null) {
      db.withTransaction {
        dao.insertBoard(
          PlanBoard(
            id = board, name = "Bench $n", nameKey = "bench $n",
            rank = dao.maxBoardRank() + 10_000L, createdAt = now, updatedAt = now,
          )
        )
        val columns =
          listOf("To do", "Doing", "Review", "Done").mapIndexed { i, name ->
            PlanColumn(
              id = "${board}_c$i", boardId = board, name = name, nameKey = name.lowercase(),
              rank = i * 1_000L, createdAt = now, updatedAt = now,
            )
          }
        dao.insertColumns(columns)
        val priorities = PlanPriority.All.toList()
        for (i in 0 until n) {
          val lead = i - i % 5
          dao.insertItem(
            PlanItem(
              id = "${board}_i$i", boardId = board,
              columnId = if ((lead / 5) % 10 == 0) null else columns[(lead / 5) % 4].id,
              parentId = if (i % 5 == 4) "${board}_i$lead" else null,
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
                id = "${board}_b$i", planItemId = "${board}_i$i",
                startAt = start, endAt = start + HOUR, createdAt = now, updatedAt = now,
              )
            )
          }
        }
      }
    }
    repo.writeSetting(SettingKeys.ACTIVE_PLAN_BOARD_ID, board)
    out("seeded events=${events.size} tasks=$n")
  }

  private companion object {
    const val HOUR = 3_600_000L
    const val DAY = 86_400_000L
  }
}
