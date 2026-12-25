package com.example

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.AccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.lifecycle.ViewModelProvider
import androidx.room.withTransaction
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
import com.example.perf.MapBench
import com.example.ui.viewmodel.BriefingViewModel
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Measurement only. Main's map is the reference: the same plan and the same finger, on both maps in
 * one process, and every difference written down.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class MapReferenceBench {
  @get:Rule val rule = createAndroidComposeRule<MainActivity>()

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context get() = instrumentation.targetContext
  private val args = InstrumentationRegistry.getArguments()
  private val tasks = (args.getString("tasks") ?: "100").toInt()
  private val page = args.getString("page") == "true"
  private val config = args.getString("label") ?: "?"
  private val parts = (args.getString("parts") ?: "geometry,pixels,gestures,reader,keyboard").split(",")
  private val database by lazy { AppDatabase.getDatabase(context) }
  private val viewModel by lazy { ViewModelProvider(rule.activity)[BriefingViewModel::class.java] }
  private val today = ScheduleAnalysis.startOfDay(System.currentTimeMillis())
  private var same = 0
  private var different = 0

  private fun say(text: String) = text.chunked(3_500).forEach { Log.i("MAPREF", it) }

  private fun report(check: String, main: Any?, lazy: Any?) {
    if (main == lazy) {
      same++
      say("SAME|$config|$check|${main.toString().take(160)}")
    } else {
      different++
      say("DIFF|$config|$check|main=$main|lazy=$lazy")
    }
  }

  @Test fun seedOnly() {
    seed()
    runBlocking { BriefingRepository(context).writeSetting(SettingKeys.PLAN_VIEW, "Gantt") }
  }

  @Test
  fun compare() {
    seed()
    MapBench.rightToLeft = args.getString("rtl") == "true"
    open()
    fun part(name: String, run: () -> Unit) {
      if (name !in parts) return
      runCatching(run).onFailure {
        say("ERROR|$config|$name|$it|${it.stackTrace.take(12).joinToString(" < ")}")
        runCatching { closeEverything() }
      }
    }
    part("geometry", ::geometry)
    part("pixels", ::pixels)
    part("gestures", ::gestures)
    part("keyboard", ::keyboard)
    part("reader", ::reader)
    say("TOTAL|$config|same=$same|different=$different")
  }

  // ---- Both maps ----------------------------------------------------------

  private fun <T> onBoth(range: Int = 7, read: () -> T): Pair<T, T> {
    fresh(true, range)
    val main = read()
    fresh(false, range)
    return main to read()
  }

  /** A map nobody has touched yet. */
  private fun fresh(main: Boolean, range: Int = 7) {
    closeEverything()
    rule.runOnIdle {
      viewModel.setGanttRangeDays(range)
      viewModel.selectDay(today)
    }
    rule.waitUntil(20_000) { viewModel.ganttRangeDays.value == range && viewModel.selectedDay.value == today }
    rule.runOnIdle {
      MapBench.main = main
      MapBench.epoch++
    }
    rule.waitForIdle()
    rule.waitUntil(30_000) { exists("gantt_rows") }
    rule.waitForIdle()
  }

  private val sheets = listOf("gantt_block_editor", "task_editor", "event_editor", "gantt_block_delete_dialog")

  private fun exists(tag: String) = rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

  private fun closeEverything() {
    repeat(4) {
      if (sheets.any(::exists) || exists("gantt_move_mode") || exists("gantt_dependency_link_mode")) {
        when {
          exists("gantt_move_cancel") -> rule.onNodeWithTag("gantt_move_cancel").performClick()
          exists("gantt_dependency_link_cancel") && sheets.none(::exists) ->
            rule.onNodeWithTag("gantt_dependency_link_cancel").performClick()
          else -> instrumentation.uiAutomation.executeShellCommand("input keyevent 4").close()
        }
        Thread.sleep(900)
        rule.waitForIdle()
      }
    }
  }

  private fun open() {
    rule.waitUntil(30_000) {
      viewModel.activePlanBoardId.value == BOARD && viewModel.planItems.value.size == tasks
    }
    rule.onNodeWithTag("tab_Plan").performClick()
    rule.waitUntilExactlyOneExists(hasTestTag("plan_view_switcher"), 30_000)
    rule.onNodeWithText("Gantt").performClick()
    rule.waitUntil(30_000) { exists("gantt_rows") }
    if (page) {
      rule.onNodeWithTag("gantt_open_focus").performClick()
      rule.waitUntil(30_000) { exists("gantt_exit_focus") && exists("gantt_rows") }
    }
    rule.waitUntil(30_000) { viewModel.planDependencies.value.isNotEmpty() }
    rule.waitForIdle()
  }

  // ---- What is on the map -------------------------------------------------

  private data class Mark(val words: String, val x: Int, val width: Int, val height: Int)

  private fun everyNode(node: SemanticsNode): List<SemanticsNode> =
    // A lazy list keeps rows it is not showing. Nobody can see, touch or hear them.
    if (!node.layoutInfo.isPlaced) emptyList() else listOf(node) + node.children.flatMap(::everyNode)

  private fun words(node: SemanticsNode): String {
    val c = node.config
    val text = c.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
    val description = c.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()
    val state = c.getOrNull(SemanticsProperties.StateDescription)
    val tag = c.getOrNull(SemanticsProperties.TestTag)
    if (text == null && description == null && state == null && tag?.startsWith("gantt_dep") != true) return ""
    val actions =
      c.mapNotNull { (key, value) -> (value as? AccessibilityAction<*>)?.let { "${key.name}:${it.label}" } }
        .filterNot { it.startsWith("GetTextLayoutResult") }
        .sorted()
    val custom = c.getOrNull(SemanticsActions.CustomActions)?.map { it.label }
    val heading = c.getOrNull(SemanticsProperties.Heading) != null
    return "$text|$description|$state|$tag|${c.getOrNull(SemanticsProperties.Role)}|$actions|$custom|$heading"
  }

  /** Every mark in the rows as (what it says, across, size) with its distance down the window. */
  private fun marks(): List<Pair<Mark, Int>> {
    val list = rule.onNodeWithTag("gantt_rows").fetchSemanticsNode()
    val origin = list.positionInRoot
    return everyNode(list).mapNotNull { node ->
      val words = words(node)
      if (words.isEmpty()) return@mapNotNull null
      val at = node.positionInRoot
      Mark(words, Math.round(at.x - origin.x), node.size.width, node.size.height) to
        Math.round(at.y - origin.y)
    }
  }

  private fun scrollDown(pixels: Float) {
    val node = rule.onNodeWithTag("gantt_rows").fetchSemanticsNode()
    val scroll = node.config[SemanticsActions.ScrollBy].action!!
    rule.runOnIdle { scroll(0f, pixels) }
    rule.waitForIdle()
  }

  private fun geometry() {
    for (range in listOf(7, 30, 90)) {
      fresh(true, range)
      val main = marks()
      val height = rule.onNodeWithTag("gantt_rows").fetchSemanticsNode().size.height
      fresh(false, range)
      report("viewport height $range d", height, rule.onNodeWithTag("gantt_rows").fetchSemanticsNode().size.height)
      val byMark = main.groupBy({ it.first }, { it.second })
      val seen = HashSet<Pair<Mark, Int>>()
      val strangers = LinkedHashSet<Mark>()
      var offset = 0
      var slipped = 0
      var pages = 0
      while (pages < 400) {
        val now = marks()
        // How far down main's plan this window is, by a mark main has only once.
        val shift =
          now.mapNotNull { (mark, y) -> byMark[mark]?.singleOrNull()?.minus(y) }
            .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
        if (shift == null) { say("DIFF|$config|geometry $range d|nothing in common at page $pages"); break }
        now.forEach { (mark, y) ->
          val places = byMark[mark]
          when {
            places == null -> strangers += mark
            (y + shift) in places -> seen += mark to (y + shift)
            else -> slipped++
          }
        }
        if (pages > 0 && shift == offset) break
        offset = shift
        scrollDown(height * 0.8f)
        pages++
      }
      val missing = main.toSet() - seen
      report("marks in place $range d (${main.size} marks)", "missing=0 strange=0 slipped=0",
        "missing=${missing.size} strange=${strangers.size} slipped=$slipped")
      missing.take(4).forEach { say("  missing|$it") }
      strangers.take(4).forEach { say("  strange|$it") }
    }
  }

  // ---- Pixels -------------------------------------------------------------

  private fun picture(): Bitmap {
    rule.waitForIdle()
    Thread.sleep(150)
    if (Build.VERSION.SDK_INT >= 26) {
      return rule.onNodeWithTag("screen_gantt").captureToImage().asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, false)
    }
    repeat(20) {
      instrumentation.uiAutomation.takeScreenshot()?.let { return it.copy(Bitmap.Config.ARGB_8888, false) }
      Thread.sleep(200)
    }
    error("no screenshot")
  }

  private fun compare(a: Bitmap, b: Bitmap): String {
    if (a.width != b.width || a.height != b.height) return "sizes ${a.width}x${a.height} ${b.width}x${b.height}"
    val pa = IntArray(a.width * a.height).also { a.getPixels(it, 0, a.width, 0, 0, a.width, a.height) }
    val pb = IntArray(pa.size).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
    // The status bar has a clock in it, on versions where the whole screen has to be read.
    val top = if (Build.VERSION.SDK_INT >= 26) 0 else a.height / 12
    var count = 0
    var box = intArrayOf(Int.MAX_VALUE, Int.MAX_VALUE, -1, -1)
    val lines = java.util.TreeSet<Int>()
    for (i in top * a.width until pa.size) {
      val d = abs(Color.red(pa[i]) - Color.red(pb[i])) + abs(Color.green(pa[i]) - Color.green(pb[i])) +
        abs(Color.blue(pa[i]) - Color.blue(pb[i]))
      if (d > 24) {
        count++
        val x = i % a.width
        val y = i / a.width
        box = intArrayOf(minOf(box[0], x), minOf(box[1], y), maxOf(box[2], x), maxOf(box[3], y))
        lines += y
      }
    }
    return if (count == 0) "identical" else "$count px in ${box.toList()} on ${lines.size} lines ${lines.take(12)}"
  }

  private fun pixels() {
    for (range in listOf(7, 30)) for (down in listOf(0f, 1_500f, 1_000_000f)) for (across in listOf(0f, 400f)) {
      val place = {
        scrollDown(down)
        if (across > 0f) scrollAcross(across)
        picture()
      }
      MapBench.countDividers = true
      val (main, lazy) = onBoth(range, place)
      report("picture $range d down ${down.toInt()} across ${across.toInt()}", "identical", compare(main, lazy))
      if (range == 7 && across == 0f) {
        rule.runOnIdle { MapBench.countDividers = false }
        fresh(true, range)
        val asItIs = place()
        say("INFO|$config|main as it is against main with its links counted by divider, down ${down.toInt()}|${compare(asItIs, main)}")
        rule.runOnIdle { MapBench.countDividers = true }
      }
    }
  }

  /** The date axis scrolls the same way on both. */
  private fun scrollAcross(pixels: Float) {
    val sideways = SemanticsMatcher("scrolls sideways") {
      it.config.contains(SemanticsActions.ScrollBy) &&
        (it.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange)?.maxValue?.invoke() ?: 0f) > 0f
    }
    val node =
      everyNode(rule.onNodeWithTag("screen_gantt").fetchSemanticsNode())
        .filter(sideways::matches)
        .maxByOrNull { it.config[SemanticsProperties.HorizontalScrollAxisRange].maxValue() } ?: return
    rule.runOnIdle { node.config[SemanticsActions.ScrollBy].action!!(pixels, 0f) }
    rule.waitForIdle()
  }

  // ---- Fingers ------------------------------------------------------------

  /** Everything a gesture can have changed. */
  private fun outcome(): Map<String, Any?> {
    rule.waitForIdle()
    Thread.sleep(120)
    rule.waitForIdle()
    val out = LinkedHashMap<String, Any?>()
    out["range"] = viewModel.ganttRangeDays.value
    out["day"] = (viewModel.selectedDay.value - today) / 86_400_000L
    out["open"] = (sheets + listOf("gantt_move_mode", "gantt_dependency_link_mode")).filter(::exists)
    if (exists("gantt_rows")) {
      val window = rule.onNodeWithTag("gantt_rows").fetchSemanticsNode().size.height
      val shown = marks().filter { (mark, y) -> y + mark.height > 0 && y < window }
      out["window"] = window
      out["rows"] =
        shown.filter { "gantt_dependency_task" in it.first.words }
          .map { "${it.first.words.substringAfter("gantt_dependency_task_").substringBefore("|")}@${it.first.x},${it.second}" }
          .sorted()
    }
    if (exists("gantt_move_start")) {
      out["preview"] = listOf("gantt_move_start", "gantt_move_end").map { textOf(it) }
    }
    return out
  }

  private fun textOf(tag: String) =
    rule.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }

  private fun touch(block: TouchInjectionScope.(Offset) -> Unit) {
    val screen = rule.onNodeWithTag("screen_gantt")
    val origin = screen.fetchSemanticsNode().positionInRoot
    screen.performTouchInput { block(origin) }
  }

  private fun boundsOf(matcher: SemanticsMatcher) =
    rule.onAllNodes(matcher).fetchSemanticsNodes().filter { it.layoutInfo.isPlaced }.map { it.boundsInRoot }.first { it.width > 0f && it.height > 0f }

  private fun bar(n: Int) = hasTestTag("plan_gantt_item") and hasContentDescription("${title(n)},", substring = true)

  private fun label(n: Int) = hasText(title(n)) and hasClickAction() and !hasTestTag("plan_gantt_item")

  private fun TouchInjectionScope.path(from: Offset, dx: Float, dy: Float, steps: Int = 12, holdMs: Long = 0) {
    down(from)
    repeat(steps) { moveBy(Offset(dx / steps, dy / steps)) }
    if (holdMs > 0) repeat(6) { advanceEventTime(holdMs / 6); move() }
    up()
  }

  private fun check(name: String, range: Int = 7, act: () -> Unit) {
    val result = runCatching { onBoth(range) { act(); outcome() } }
    result.onSuccess { (main, lazy) ->
      val changed = main.keys + lazy.keys
      val diff = changed.filter { main[it] != lazy[it] }
      report("$name $range d", diff.associateWith { main[it] }, diff.associateWith { lazy[it] })
      if (diff.isEmpty()) say("  outcome|$name|${main.toString().take(260)}")
    }.onFailure { say("ERROR|$config|$name $range d|${it.toString().take(300)}") }
    runCatching { closeEverything() }
  }

  /** The bar the finger goes to: the first unlocked block fully on screen. */
  private val aBar = 2

  private fun gestures() {
    check("tap a bar") { touchNode(bar(aBar)) { o, c -> down(c - o); up() } }
    check("tap a name") { touchNode(label(2)) { o, c -> down(c - o); up() } }
    check("tap an event bar") { touchNode(hasTestTag("gantt_item")) { o, c -> down(c - o); up() } }
    check("tap add block") {
      touchNode(hasContentDescription("Add schedule block for ${title(2)}")) { o, c -> down(c - o); up() }
    }
    check("tap empty timeline") { onTimeline { at -> down(at); up() } }
    check("long press a bar") { longPress() }
    check("long press then drag it") {
      longPress()
      touchNode(hasTestTag("gantt_move_bar")) { o, c -> path(c - o, 160f, 0f) }
    }
    if (page) check("drag a bar outright") { touchNode(bar(aBar)) { o, c -> path(c - o, 180f, 0f) } }
    if (page) check("drag a bar outright, mostly downwards") { touchNode(bar(aBar)) { o, c -> path(c - o, 20f, 300f) } }
    check("drag the end handle") {
      longPress()
      touchNode(hasTestTag("gantt_move_end_handle")) { o, c -> path(c - o, 90f, 0f) }
    }
    check("drag the start handle") {
      longPress()
      touchNode(hasTestTag("gantt_move_start_handle")) { o, c -> path(c - o, 40f, 0f) }
    }
    check("drag a bar to the edge, scrolling along") {
      longPress()
      touchNode(hasTestTag("gantt_move_bar")) { o, c ->
        down(c - o)
        val right = width - 12f - (c - o).x
        repeat(10) { moveBy(Offset(right / 10, 0f)) }
        repeat(20) { moveBy(Offset(if (it % 2 == 0) 1f else -1f, 0f)) }
        up()
      }
    }
    check("scroll down while moving, then drag") {
      longPress()
      onNames { at -> path(at, 0f, -120f, holdMs = 300) }
    }
    check("apply a move") {
      longPress()
      touchNode(hasTestTag("gantt_move_bar")) { o, c -> path(c - o, 160f, 0f) }
      rule.onNodeWithTag("gantt_move_apply").performClick()
      rule.waitForIdle()
      Thread.sleep(800)
      // Put it back, so that the second map starts from the same plan.
      stored = runBlocking { database.planDao().getBlocksForItem(id(aBar)) }.map { it.startAt - start(aBar) }
      runBlocking { database.planDao().updateBlock(block(aBar)) }
      rule.waitForIdle()
      Thread.sleep(500)
      say("  applied|${if (MapBench.main) "main" else "lazy"}|$stored")
    }
    for (range in listOf(7, 90)) {
      check("pinch open", range) { onTimeline { at -> pinch(at, 60f, 260f) } }
      check("pinch closed", range) { onTimeline { at -> pinch(at, 260f, 60f) } }
    }
    check("pinch closed with one finger held still") {
      onTimeline { at ->
        down(0, at - Offset(260f, 0f)); down(1, at)
        repeat(20) { updatePointerBy(1, Offset(-10f, 0f)); move() }
        up(0); up(1)
      }
    }
    check("two fingers side by side, down") {
      onTimeline { at ->
        down(0, at); down(1, at + Offset(90f, 0f))
        repeat(12) { updatePointerBy(0, Offset(0f, -20f)); updatePointerBy(1, Offset(0f, -20f)); move() }
        up(0); up(1)
      }
    }
    check("two fingers side by side, across") {
      onTimeline { at ->
        down(0, at); down(1, at + Offset(0f, 90f))
        repeat(12) { updatePointerBy(0, Offset(-20f, 0f)); updatePointerBy(1, Offset(-20f, 0f)); move() }
        up(0); up(1)
      }
    }
    check("a resting second finger while swiping across") {
      onTimeline { at ->
        down(0, at)
        repeat(4) { updatePointerBy(0, Offset(-30f, 0f)); move() }
        down(1, at + Offset(0f, 120f))
        repeat(8) { updatePointerBy(0, Offset(-30f, 0f)); move() }
        up(0); up(1)
      }
    }
    check("slow swipe across") { onTimeline { at -> path(at, -240f, 0f, holdMs = 300) } }
    check("slow swipe across, 90 days", 90) { onTimeline { at -> path(at, -240f, 0f, holdMs = 300) } }
    check("fling across", 90) { onTimeline { at -> path(at, -300f, 0f, steps = 5) } }
    check("slow swipe down the names") { onNames { at -> path(at, 0f, -240f, holdMs = 300) } }
    check("fling down the names") { onNames { at -> path(at, 0f, -300f, steps = 5) } }
    check("slow swipe down the timeline") { onTimeline { at -> path(at, 0f, -240f, holdMs = 300) } }
    check("fling down the timeline") { onTimeline { at -> path(at, 0f, -300f, steps = 5) } }
    check("diagonal swipe on the timeline, more down") { onTimeline { at -> path(at, -90f, -240f, holdMs = 300) } }
    check("diagonal swipe on the timeline, more across") { onTimeline { at -> path(at, -240f, -90f, holdMs = 300) } }
    check("a swipe that starts on a bar") { touchNode(bar(6)) { o, c -> path(c - o, if (page) 0f else -200f, if (page) -200f else 0f, holdMs = 300) } }
    check("swipe the date axis", 90) {
      val list = boundsOf(hasTestTag("gantt_rows"))
      touch { o -> path(Offset(width * 0.8f, list.top - o.y - 20f), -200f, 0f, holdMs = 300) }
    }
    check("fling down, then go sideways") {
      onNames { at -> path(at, 0f, -300f, steps = 5) }
      onTimeline { at -> path(at, -200f, 0f, holdMs = 300) }
    }
    check("a tap that stops a fling") {
      rule.mainClock.autoAdvance = false
      try {
        onNames { at -> path(at, 0f, -300f, steps = 4) }
        rule.mainClock.advanceTimeBy(80)
        onNames { at -> down(at); up() }
        rule.mainClock.advanceTimeBy(50)
      } finally {
        rule.mainClock.autoAdvance = true
      }
    }
    check("scrolled down, then a wider range") {
      onNames { at -> path(at, 0f, -240f, holdMs = 300) }
      rule.runOnIdle { viewModel.setGanttRangeDays(30) }
      rule.waitUntil(10_000) { viewModel.ganttRangeDays.value == 30 }
    }
    check("scrolled down, then next week") {
      onNames { at -> path(at, 0f, -240f, holdMs = 300) }
      rule.runOnIdle { viewModel.selectDay(ScheduleAnalysis.startOfDayOffset(today, 7)) }
    }
    check("a task added while scrolled down") {
      onNames { at -> path(at, 0f, -900f, holdMs = 300) }
      runBlocking { database.planDao().insertItem(item(9_999).copy(rank = 500L)) }
      rule.waitUntil(10_000) { viewModel.planItems.value.size == tasks + 1 }
      rule.waitForIdle()
      outcomeBeforeRemoval = outcome()
      runBlocking { database.planDao().deleteItem(item(9_999).copy(rank = 500L)) }
      rule.waitUntil(10_000) { viewModel.planItems.value.size == tasks }
      say("  with the added task|${if (MapBench.main) "main" else "lazy"}|${outcomeBeforeRemoval["rows"].toString().take(200)}")
    }
    check("link two tasks on the map") {
      rule.onAllNodes(hasTestTag("gantt_map_menu"))[0].performClick()
      rule.onNodeWithTag("gantt_link_tasks").performClick()
      rule.waitForIdle()
      touchNode(bar(2)) { o, c -> down(c - o); up() }
      rule.waitForIdle()
      val source = textOf("gantt_dependency_link_source")
      say("  link source|${if (MapBench.main) "main" else "lazy"}|$source")
    }
  }

  private var stored: List<Long> = emptyList()
  private var outcomeBeforeRemoval: Map<String, Any?> = emptyMap()

  private fun touchNode(matcher: SemanticsMatcher, block: TouchInjectionScope.(Offset, Offset) -> Unit) {
    val centre = boundsOf(matcher).center
    touch { origin -> block(origin, centre) }
  }

  private fun longPress() {
    if (page) {
      // On the page a drag picks the bar up, so the smallest drag stands in for the press.
      touchNode(bar(aBar)) { o, c -> path(c - o, 40f, 0f, steps = 4) }
    } else {
      touchNode(bar(aBar)) { o, c -> down(c - o); advanceEventTime(900); move(); up() }
    }
    rule.waitUntil(10_000) { exists("gantt_move_mode") }
    rule.waitForIdle()
  }

  private fun listInScreen(origin: Offset): androidx.compose.ui.geometry.Rect =
    boundsOf(hasTestTag("gantt_rows")).translate(-origin.x, -origin.y)

  /** A spot on the timeline side with no bar under it. */
  private fun onTimeline(block: TouchInjectionScope.(Offset) -> Unit) {
    val list = boundsOf(hasTestTag("gantt_rows"))
    val bars = rule.onAllNodes(hasTestTag("plan_gantt_item") or hasTestTag("gantt_item") or hasClickAction())
      .fetchSemanticsNodes().map { it.boundsInRoot }.filter { it.width < list.width * 0.9f }
    val names = boundsOf(label(2))
    val fromRight = names.left > list.center.x
    var spot: Offset? = null
    for (down in listOf(0.75f, 0.7f, 0.8f, 0.65f, 0.6f, 0.85f, 0.5f, 0.9f)) for (across in listOf(0.8f, 0.75f, 0.85f, 0.7f, 0.65f, 0.9f)) {
      val x = if (fromRight) list.right - list.width * across else list.left + list.width * across
      val at = Offset(x, list.top + list.height * down)
      if (spot == null && bars.none { it.contains(at) }) spot = at
    }
    val chosen = requireNotNull(spot) { "no empty spot" }
    touch { origin -> block(chosen - origin) }
  }

  private fun onNames(block: TouchInjectionScope.(Offset) -> Unit) {
    val list = boundsOf(hasTestTag("gantt_rows"))
    val names = boundsOf(label(2))
    touch { origin -> block(Offset(names.center.x, list.top + list.height * 0.8f) - origin) }
  }

  private fun TouchInjectionScope.pinch(at: Offset, from: Float, to: Float) {
    down(0, at - Offset(from / 2, 0f)); down(1, at + Offset(from / 2, 0f))
    repeat(20) {
      val gap = from + (to - from) * (it + 1) / 20
      updatePointerTo(0, at - Offset(gap / 2, 0f)); updatePointerTo(1, at + Offset(gap / 2, 0f)); move()
    }
    up(0); up(1)
  }

  // ---- Keyboard -----------------------------------------------------------

  private fun focused(): String =
    rule.onAllNodes(isFocused()).fetchSemanticsNodes().joinToString { node ->
      val c = node.config
      (c.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()
        ?: c.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
        ?: c.getOrNull(SemanticsProperties.TestTag)).toString().take(60) +
        if (node.boundsInRoot.height > 0f) "" else " (out of sight)"
    }

  private fun keyboard() {
    instrumentation.setInTouchMode(false)
    try {
      fun walk(key: Key, count: Int) = {
        rule.onNode(label(1)).requestFocus()
        rule.waitForIdle()
        (1..count).map {
          rule.onNodeWithTag("screen_gantt").performKeyInput { pressKey(key) }
          rule.waitForIdle()
          focused()
        }
      }
      for ((name, key, count) in listOf(
        Triple("Tab", Key.Tab, 60),
        Triple("Down", Key.DirectionDown, 25),
        Triple("Right", Key.DirectionRight, 5),
      )) {
        val (main, lazy) = onBoth(7, walk(key, count))
        if (main == lazy) report("keyboard $name", main.size, lazy.size)
        else {
          report("keyboard $name", "first difference at ${main.indices.firstOrNull { main[it] != lazy[it] }}", "of ${lazy.size}")
          say("  keys main|$main")
          say("  keys lazy|$lazy")
          report("keyboard $name, everything reached", main.toSet().size, lazy.toSet().size)
        }
      }
      if (!page) check("Enter on a focused bar") {
        rule.onNode(bar(aBar)).requestFocus()
        rule.onNodeWithTag("screen_gantt").performKeyInput { pressKey(Key.Enter) }
      }
      check("arrow keys in move mode") {
        longPress()
        rule.onNodeWithTag("gantt_move_mode").performKeyInput {
          pressKey(Key.DirectionRight); pressKey(Key.DirectionRight); pressKey(Key.DirectionLeft)
        }
      }
      check("Escape in move mode") {
        longPress()
        rule.onNodeWithTag("gantt_move_mode").performKeyInput { pressKey(Key.Escape) }
      }
    } finally {
      instrumentation.setInTouchMode(true)
    }
  }

  // ---- The real TalkBack ---------------------------------------------------

  /** Keeps other accessibility services running, which a test normally switches off. */
  private val besideTalkBack by lazy {
    instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
  }

  private fun shellBeside(command: String): String =
    android.os.ParcelFileDescriptor.AutoCloseInputStream(besideTalkBack.executeShellCommand(command))
      .use { it.readBytes().decodeToString() }

  private fun inside(node: android.view.accessibility.AccessibilityNodeInfo): List<String> =
    (0 until node.childCount).mapNotNull { node.getChild(it) }.flatMap { child ->
      listOfNotNull((child.contentDescription ?: child.text)?.toString()) + inside(child)
    }

  private fun spokenNode(): String {
    val node = besideTalkBack.rootInActiveWindow?.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
      ?: return "(nothing)"
    val box = android.graphics.Rect().also(node::getBoundsInScreen)
    val own = (node.contentDescription ?: node.text)?.toString()
    return (own ?: ("[" + inside(node).joinToString(" + ").ifEmpty { node.viewIdResourceName ?: node.className.toString() } + "]"))
      .replace('\n', ' ').take(44) + "@${box.left},${box.top}"
  }

  private fun find(node: android.view.accessibility.AccessibilityNodeInfo?, words: String): android.view.accessibility.AccessibilityNodeInfo? {
    if (node == null) return null
    if ((node.contentDescription ?: node.text)?.toString()?.startsWith(words) == true) return node
    for (i in 0 until node.childCount) find(node.getChild(i), words)?.let { return it }
    return null
  }

  /** Swipes a finger on the glass itself, below the point where TalkBack listens. */
  private fun gesture(name: String) = shellBeside("sh /data/local/tmp/$name.sh")

  @Test
  fun talkBack() {
    seed()
    besideTalkBack
    Thread.sleep(4_000)
    say("TALKBACK|$config|enabled=" + shellBeside("settings get secure enabled_accessibility_services").trim() +
      "|exploring=" + context.getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled)
    for (name in listOf("main", "lazy", "outline")) {
      MapBench.main = name == "main"
      if (exists("gantt_exit_focus")) rule.onNodeWithTag("gantt_exit_focus").performClick()
      rule.waitForIdle()
      if (name == "outline") {
        // A plain LazyColumn of the same tasks, to know what TalkBack does with one of those.
        rule.onNodeWithTag("tab_Plan").performClick()
        rule.waitUntilExactlyOneExists(hasTestTag("plan_view_switcher"), 30_000)
        rule.onNodeWithText("Outline").performClick()
      } else {
        rule.onNodeWithTag("tab_Calendar").performClick()
        rule.waitForIdle()
        open()
        fresh(name == "main")
      }
      Thread.sleep(2_500)
      for (direction in listOf("right", "left")) {
        if (direction == "left" && name != "outline") {
          fresh(name == "main")
          Thread.sleep(1_000)
          rule.onNodeWithTag("gantt_rows").performTouchInput { down(Offset(40f, height * 0.8f)); repeat(8) { moveBy(Offset(0f, -height * 0.08f), 20) }; up() }
          Thread.sleep(2_000)
        }
        val shownFirst = (1..tasks).firstOrNull { n -> find(besideTalkBack.rootInActiveWindow, title(n)) != null } ?: 0
        val from = if (direction == "right") shownFirst else shownFirst + 2
        val focused = find(besideTalkBack.rootInActiveWindow, title(from))
          ?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
        Thread.sleep(1_500)
        val heard = mutableListOf(spokenNode())
        repeat(if (direction == "right") 40 else 24) {
          gesture(direction)
          Thread.sleep(1_300)
          heard += spokenNode()
        }
        val lowest = (1..tasks).filter { n -> find(besideTalkBack.rootInActiveWindow, title(n)) != null }
        say("TALKBACK|$config|$name|$direction from Ref $from focused=$focused|now on screen=${lowest.take(12)}")
        heard.chunked(8).forEach { say("  $direction|$name|" + it.joinToString(" > ")) }
      }
    }
  }

  // ---- Screen reader order ------------------------------------------------

  private fun reader() {
    if (Build.VERSION.SDK_INT < 26) return
    instrumentation.uiAutomation
    val manager = context.getSystemService(AccessibilityManager::class.java)
    rule.waitUntil(10_000) { manager.isEnabled }
    val (main, lazy) = onBoth(7) { readingOrder() }
    report("the reader finds the same things on screen", main.toSet().sorted(), lazy.toSet().sorted())
    if (main == lazy) report("reading order", main.size, lazy.size)
    else {
      say("DIFF|$config|reading order")
      say("  order main|" + main.joinToString(" > "))
      say("  order lazy|" + lazy.joinToString(" > "))
    }
  }

  private fun readingOrder(): List<String> {
    val root = rule.onNode(isRoot()).fetchSemanticsNode()
    val owner = root.root as ViewRootForTest
    rule.runOnIdle { owner.forceAccessibilityForTesting(true) }
    rule.waitForIdle()
    val provider: AccessibilityNodeProvider = owner.view.accessibilityNodeProvider
    val list = rule.onNodeWithTag("gantt_rows").fetchSemanticsNode().boundsInRoot
    val nodes = everyNode(rule.onNodeWithTag("gantt_rows").fetchSemanticsNode())
    // Main has rows far outside the window in its tree; a reader only meets what is on screen.
    val spoken =
      nodes.filter {
        val c = it.config
        (c.getOrNull(SemanticsProperties.Text) != null || c.getOrNull(SemanticsProperties.ContentDescription) != null) &&
          it.boundsInRoot.height > 0f && it.boundsInRoot.width > 0f && it.boundsInRoot.center.y < list.bottom
      }.associate { node ->
        val c = node.config
        node.id to (c.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()
          ?: c.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }).toString().take(70)
      }
    val everything = everyNode(rule.onNode(isRoot()).fetchSemanticsNode())
    val next =
      rule.runOnIdle {
        everything.mapNotNull { node ->
          val info = provider.createAccessibilityNodeInfo(node.id) ?: return@mapNotNull null
          provider.addExtraDataToAccessibilityNodeInfo(node.id, info, BEFORE, Bundle())
          val before = info.extras.getInt(BEFORE, -1)
          if (before == -1) null else node.id to before
        }.toMap()
      }
    val starts = next.keys - next.values.toSet()
    val order = starts.flatMap { s -> generateSequence(s) { next[it] }.take(5_000).toList() }
    return order.mapNotNull { spoken[it] }
  }

  // ---- The plan -----------------------------------------------------------

  private fun id(n: Int) = "ref_$n"
  private fun title(n: Int) = "Ref %04d".format(java.util.Locale.ROOT, n) + if (n % 8 == 0) " with a much longer name than fits on one line" else ""
  private fun start(n: Int) = ScheduleAnalysis.startOfDayOffset(today, if (n == 2) 1 else n % 6) + (9 + n % 7) * 3_600_000L
  private val made = today

  private fun block(n: Int) =
    PlanBlock(id = "block_$n", planItemId = id(n), startAt = start(n), endAt = start(n) + (6 + n % 5) * 3_600_000L,
      locked = n % 17 == 0, createdAt = made, updatedAt = made)

  private fun item(n: Int) =
    PlanItem(
      id = id(n), boardId = BOARD,
      columnId = when { n > tasks * 2 / 3 -> "ref_doing"; n > tasks / 3 -> "ref_todo"; else -> null },
      parentId = if (n % 5 == 0) id(n - 1) else null,
      title = title(n), rank = n * 1_000L, effortMinutes = 60, progress = (n * 7) % 100,
      priority = when (n % 6) { 0 -> PlanPriority.URGENT; 1 -> PlanPriority.HIGH; else -> PlanPriority.NORMAL },
      locked = n % 23 == 0, isMilestone = n % 11 == 0,
      dueAt = if (n % 11 == 0) start(n) else null,
      createdAt = made, updatedAt = made,
    )

  private fun seed() = runBlocking {
    val repository = BriefingRepository(context)
    PlanRepository(context).ensureCatalog()
    val dao = database.planDao()
    database.withTransaction {
      dao.insertBoard(PlanBoard(BOARD, "Reference", "reference", dao.maxBoardRank() + 10_000L, createdAt = made, updatedAt = made))
      dao.insertColumns(listOf(
        PlanColumn("ref_todo", BOARD, "To do", "to do", 1_000L, createdAt = made, updatedAt = made),
        PlanColumn("ref_doing", BOARD, "Doing", "doing", 2_000L, createdAt = made, updatedAt = made),
      ))
      for (n in 1..tasks) {
        dao.insertItem(item(n))
        when {
          n % 11 == 0 || n % 7 == 0 -> Unit
          n % 13 == 0 -> dao.insertBlock(block(n).let { it.copy(startAt = it.startAt + 200 * 86_400_000L, endAt = it.endAt + 200 * 86_400_000L) })
          else -> {
            dao.insertBlock(block(n))
            // Two that overlap, so the row is taller.
            if (n % 9 == 0) dao.insertBlock(block(n).let { it.copy(id = it.id + "b", startAt = it.startAt + 3_600_000L, endAt = it.endAt + 7_200_000L, position = 1) })
          }
        }
      }
      for (n in 1..tasks - 3 step 4) {
        dao.insertDependency(PlanDependency("dep_$n", BOARD, id(n), id(n + 3), createdAt = made, updatedAt = made))
      }
      database.eventDao().insertEvents((1..1).map {
        val s = ScheduleAnalysis.startOfDayOffset(today, it - 1) + 12 * 3_600_000L
        BriefingEvent(id = "ref_event_$it", title = "Commitment $it", startTime = s, endTime = s + 5_400_000L,
          source = EventSource.MANUAL, description = null, isDeadline = false, isUrgent = false, kanbanBoard = "Reference")
      })
    }
    repository.writeSetting(SettingKeys.ACTIVE_PLAN_BOARD_ID, BOARD)
    repository.writeSetting(SettingKeys.GANTT_RANGE_DAYS, "7")
  }

  private companion object {
    const val BOARD = "ref_board"
    const val BEFORE = "android.view.accessibility.extra.EXTRA_DATA_TEST_TRAVERSALBEFORE_VAL"
  }
}
