package com.example

import android.app.Activity
import android.app.UiAutomation
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performCustomAccessibilityActionWithLabel
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.lifecycle.ViewModelProvider
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.example.core.ScheduleAnalysis
import com.example.data.database.AppDatabase
import com.example.data.model.PlanBlock
import com.example.data.model.PlanBoard
import com.example.data.model.PlanItem
import com.example.data.prefs.SettingKeys
import com.example.data.repository.BriefingRepository
import com.example.data.repository.PlanRepository
import com.example.ui.viewmodel.BriefingViewModel
import java.io.FileInputStream
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What a map of lazily composed rows still owes the person using it.
 *
 * A row that leaves the window is disposed of, so anything that used to rely on every row being
 * there is checked here: a drag in progress, the order a screen reader reads in, the keyboard's
 * way down the plan, the place kept through a rotation, and the links, whose ends are computed.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ScheduleMapRowsInstrumentedTest {
  @get:Rule val composeRule = createAndroidComposeRule<MainActivity>()

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context
    get() = instrumentation.targetContext

  private val database by lazy { AppDatabase.getDatabase(context) }
  private val planRepository by lazy { PlanRepository(context) }
  private val briefingRepository by lazy { BriefingRepository(context) }
  private val token = System.nanoTime().toString(16)
  private val boardId = "gantt_rows_$token"
  private var settingsSnapshot: Map<String, String?> = emptyMap()

  @After
  fun cleanUp() {
    shell("wm size reset")
    shell("wm density reset")
    shell("settings put system font_scale 1.0")
    instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0)
    instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_UNFREEZE)
    if (Build.VERSION.SDK_INT >= 33) shell("cmd locale set-app-locales ${context.packageName}")
    runBlocking {
      settingsSnapshot.forEach { (key, value) ->
        if (value == null) briefingRepository.deleteSetting(key) else briefingRepository.writeSetting(key, value)
      }
      database.planDao().getDependenciesForBoard(boardId).forEach {
        database.planDao().deleteDependency(it)
      }
      val writable = database.openHelper.writableDatabase
      // Blocks go with their items, through the foreign key.
      writable.execSQL("DELETE FROM plan_items WHERE boardId = ?", arrayOf(boardId))
      writable.execSQL("DELETE FROM plan_mutations WHERE boardId = ?", arrayOf(boardId))
      database.planDao().getBoard(boardId)?.let { database.planDao().deleteBoard(it) }
    }
  }

  @Test
  fun aDragThatPushesItsOwnRowOffTheScreenKeepsGoing() {
    seed()
    openMap(asPage = true)
    dragTheLowestBar()
  }

  @Test
  fun aDragThatPushesItsOwnRowOffTheScreenKeepsGoingOnSmallPhones() {
    seed()
    setWindow(widthDp = 360, heightDp = 640)
    openMap(asPage = true)
    dragTheLowestBar()

    setWindow(widthDp = 308, heightDp = 685)
    dragTheLowestBar()
  }

  @Test
  fun aDragSurvivesTheListScrollingAwayUnderIt() {
    seed()
    openMap()
    composeRule.onNode(bar(1)).performTouchInput { longClick() }
    waitForTag("gantt_move_mode")
    val grab = composeRule.onNodeWithTag("gantt_move_bar").fetchSemanticsNode().boundsInRoot.center
    val origin = screenOrigin()
    val screen = composeRule.onNodeWithTag("screen_gantt")

    screen.performTouchInput {
      down(grab - origin)
      repeat(4) { moveBy(Offset(30f, 0f)) }
    }
    composeRule.waitForIdle()
    val before = previewStart()

    composeRule.onNodeWithTag("gantt_rows").performScrollToIndex(TASKS / 2)
    composeRule.waitForIdle()
    screen.performTouchInput { repeat(4) { moveBy(Offset(30f, 0f)) } }
    composeRule.waitForIdle()
    val after = previewStart()
    screen.performTouchInput { up() }
    composeRule.waitForIdle()

    assertNotEquals("the drag stopped when its row scrolled away", before, after)
    // Release keeps the preview, and the bar is where the list left it.
    assertEquals(after, previewStart())
    composeRule.onNodeWithTag("gantt_rows").performScrollToIndex(0)
    composeRule.onNodeWithTag("gantt_move_bar").assertIsDisplayed()
    assertEquals(after, previewStart())
    assertNothingWritten()
  }

  @Test
  fun rotatingKeepsThePlaceInThePlanAndTheMoveInProgress() {
    seed()
    // A phone short enough to stay one pane on its side. A longer one gains the ledger beside the
    // map, and the Plan does not carry an open move into that layout.
    setWindow(widthDp = 360, heightDp = 640)
    openMap()
    composeRule.onNodeWithTag("gantt_rows").performScrollToIndex(PLACE)
    composeRule.waitForIdle()
    composeRule.onNode(bar(PLACE)).performTouchInput { longClick() }
    waitForTag("gantt_move_mode")
    composeRule
      .onNodeWithTag("gantt_move_mode")
      .performCustomAccessibilityActionWithLabel("Move 15 minutes later")
    composeRule.waitForIdle()
    val preview = previewStart()

    changeDevice({ it.orientation == Configuration.ORIENTATION_LANDSCAPE }) {
      instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_90)
    }
    waitForTag("gantt_move_mode")
    assertEquals(preview, previewStart())

    changeDevice({ it.orientation == Configuration.ORIENTATION_PORTRAIT }) {
      instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0)
    }
    waitForTag("gantt_move_mode")
    assertEquals(preview, previewStart())
    composeRule.onNodeWithTag("gantt_move_cancel").performClick()
    composeRule.waitForIdle()
    composeRule.onNode(label(PLACE)).assertIsDisplayed()
    assertNothingWritten()
  }

  @Test
  fun linksMeetTheirBarsAtAnyFontSizeAndAnyDepth() {
    seed()
    openMap(asPage = true)
    assertLinksMeetTheirRows()

    changeDevice({ it.fontScale == 2f }) { shell("settings put system font_scale 2.0") }
    waitForTag("gantt_rows")
    assertLinksMeetTheirRows()
  }

  @Test
  @SdkSuppress(minSdkVersion = 33) // A per-app language, which is how one app is turned around.
  fun linksMeetTheirBarsFromRightToLeft() {
    seed()
    changeDevice({ it.layoutDirection == View.LAYOUT_DIRECTION_RTL }) {
      shell("cmd locale set-app-locales ${context.packageName} --locales ar")
    }
    openMap(asPage = true)
    assertLinksMeetTheirRows(rightToLeft = true)
  }

  @Test
  fun aScreenReaderFindsOneListReadInOrderToTheLastTask() {
    seed()
    openMap()
    val root = composeRule.onNode(isRoot()).fetchSemanticsNode()
    val rootForTest = root.root as ViewRootForTest
    // Asking for this connects it, which is what turns accessibility on for the whole device.
    // Older versions throw when a view announces a scroll without it.
    instrumentation.uiAutomation
    val manager = context.getSystemService(AccessibilityManager::class.java)
    composeRule.waitUntil(timeoutMillis = 10_000) { manager.isEnabled }
    composeRule.runOnIdle { rootForTest.forceAccessibilityForTesting(true) }
    composeRule.waitForIdle()
    val provider = rootForTest.view.accessibilityNodeProvider

    val list = provider.describe("gantt_rows")
    assertEquals("every row is counted, on screen or not", TASKS + 1, list.collectionInfo.rowCount)

    // A screen reader pages the closest sideways scroller before it moves on, so the rows are one
    // scroller together. One each would shift the timeline at every bar.
    val rowsTop = composeRule.onNodeWithTag("gantt_rows").fetchSemanticsNode().boundsInRoot.top
    val sideways =
      composeRule.runOnIdle {
        everyNode(root)
          .filter { it.boundsInRoot.top >= rowsTop }
          .mapNotNull { provider.createAccessibilityNodeInfo(it.id) }
          .count { it.className?.toString() == "android.widget.HorizontalScrollView" }
      }
    assertEquals("sideways scrollers under the date axis", 1, sideways)

    val move = provider.describe(bar(1)).actionList.map { it.label?.toString() }
    assertTrue("the bar offers its actions: $move", "Move Plan block" in move)

    if (Build.VERSION.SDK_INT >= 26) {
      val following = traversalOrder(provider, root)
      val name = composeRule.onNode(label(1)).fetchSemanticsNode().id
      val block = composeRule.onNode(bar(1)).fetchSemanticsNode().id
      val next = composeRule.onNode(label(2)).fetchSemanticsNode().id
      val order = generateSequence(name) { following[it] }.take(200).toList()
      assertTrue("task 1's bar comes after its name: $order", block in order)
      assertTrue(
        "task 1's bar ($block) is read before task 2 ($next): $order",
        order.indexOf(block) < order.indexOf(next),
      )
    }

    // Paging the list, the way a screen reader leaves the last visible row, reaches the end.
    val listId = composeRule.onNodeWithTag("gantt_rows").fetchSemanticsNode().id
    var pages = 0
    while (shown(label(TASKS)).isEmpty() && pages < TASKS) {
      composeRule.runOnIdle {
        provider.performAction(listId, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null)
      }
      composeRule.waitForIdle()
      pages += 1
    }
    composeRule.onNode(label(TASKS)).assertIsDisplayed()
  }

  @Test
  fun theKeyboardWalksPastTheLastRowOnScreenAndBringsAFarBarIntoView() {
    instrumentation.setInTouchMode(false)
    try {
      seed()
      openMap()
      val onScreen = (1..TASKS).last { shown(label(it)).isNotEmpty() }
      composeRule.onNode(label(1)).requestFocus()
      composeRule.waitForIdle()
      var reached = 1
      var presses = 0
      while (reached < onScreen + 5 && presses < 200) {
        composeRule.onNodeWithTag("screen_gantt").performKeyInput { pressKey(Key.Tab) }
        composeRule.waitForIdle()
        presses += 1
        focusedRow()?.let { reached = it }
      }
      assertTrue("Tab stopped at row $reached; $onScreen were on screen", reached >= onScreen + 5)

      // This one is planned for the last day of the range, past the right edge of a phone.
      composeRule.onNodeWithTag("gantt_rows").performScrollToIndex(FAR_TASK)
      composeRule.waitForIdle()
      composeRule.onNode(bar(FAR_TASK)).requestFocus()
      composeRule.waitForIdle()
      val timeline = composeRule.onNodeWithTag("gantt_link_overlay").fetchSemanticsNode().boundsInRoot
      val far = composeRule.onNode(bar(FAR_TASK)).fetchSemanticsNode().boundsInRoot
      assertTrue(
        "the focused bar $far should be inside the timeline $timeline",
        far.width > 0f && far.left >= timeline.left - 1f && far.right <= timeline.right + 1f,
      )
    } finally {
      instrumentation.setInTouchMode(true)
    }
  }

  @Test
  fun aSidewaysSwipeOnOneRowMovesEveryRow() {
    seed()
    openMap()
    val before = listOf(1, 2, 3).map { leftOfRow(it) }
    val row = composeRule.onNode(bar(1)).fetchSemanticsNode().boundsInRoot
    val origin = screenOrigin()
    composeRule.onNodeWithTag("screen_gantt").performTouchInput {
      down(Offset(row.right + 60f, row.center.y) - origin)
      repeat(6) { moveBy(Offset(-25f, 0f)) }
      up()
    }
    composeRule.waitForIdle()
    val moved = listOf(1, 2, 3).mapIndexed { index, number -> before[index] - leftOfRow(number) }
    assertTrue("the swipe moved nothing: $moved", moved[0] > 50f)
    assertEquals("rows came apart: $moved", 1, moved.toSet().size)
  }

  @Test
  fun aSwipeCarriesOnWhenAnotherFingerComesToRestOnTheMap() {
    seed()
    openMap()
    val pitch = rowPitch()
    // On the same row, and on the next one: every row listens for swipes of its own.
    for ((rowsBelow, step) in listOf(0 to -20f, 1 to 20f)) {
      val before = leftOfRow(1)
      touchEmptyTimeline { at ->
        down(0, at)
        repeat(4) { moveBy(0, Offset(step, 0f)) }
        down(1, at + Offset(0f, 30f + rowsBelow * pitch))
        repeat(6) { moveBy(0, Offset(step, 0f)) }
        advanceEventTime(300)
        up(0)
        up(1)
      }
      val moved = abs(before - leftOfRow(1))
      assertTrue("a finger $rowsBelow rows below stopped the swipe after $moved px", moved > 140f)
    }
    assertRange(RANGE_DAYS)
  }

  @Test
  fun aTouchOnAnotherRowStopsAFling() {
    seed()
    openMap()
    // Ninety days leave a fling far more room than it needs.
    val viewModel = ViewModelProvider(composeRule.activity)[BriefingViewModel::class.java]
    composeRule.runOnIdle { viewModel.setGanttRangeDays(90) }
    assertRange(90)
    composeRule.waitForIdle()
    val pitch = rowPitch()

    composeRule.mainClock.autoAdvance = false
    touchEmptyTimeline(settle = false) { at ->
      down(at)
      repeat(4) { moveBy(Offset(-40f, 0f), delayMillis = 8) }
      up()
    }
    composeRule.mainClock.advanceTimeBy(32)
    val letGo = leftOfRow(1)
    composeRule.mainClock.advanceTimeBy(32)
    val flying = leftOfRow(1)
    touchEmptyTimeline(settle = false) { at -> down(at + Offset(0f, pitch)) }
    composeRule.mainClock.advanceTimeBy(48)
    val caught = leftOfRow(1)
    composeRule.mainClock.advanceTimeBy(1_000)
    val later = leftOfRow(1)
    touchEmptyTimeline(settle = false) { up() }
    composeRule.mainClock.autoAdvance = true
    composeRule.waitForIdle()
    assertTrue("the timeline was not flung: $letGo then $flying", flying < letGo)
    assertEquals("the fling carried on under the finger", caught, later, 1f)
  }

  @Test
  fun twoFingersMovingTogetherScrollInsteadOfZooming() {
    seed()
    openMap()
    val before = leftOfRow(1)
    touchEmptyTimeline { at ->
      down(0, at)
      down(1, at + Offset(0f, 60f))
      repeat(8) {
        updatePointerBy(0, Offset(-20f, 0f))
        updatePointerBy(1, Offset(-20f, 0f))
        move()
      }
      up(0)
      up(1)
    }
    val moved = before - leftOfRow(1)
    assertTrue("two fingers moved the timeline by $moved px", moved > 80f)
    assertRange(RANGE_DAYS)
  }

  @Test
  fun aPinchZoomsWithBothFingersMovingOrWithOneHeldStill() {
    seed()
    openMap()
    touchEmptyTimeline { at ->
      down(0, at - Offset(90f, 0f))
      down(1, at + Offset(90f, 0f))
      repeat(10) {
        updatePointerBy(0, Offset(7f, 0f))
        updatePointerBy(1, Offset(-7f, 0f))
        move()
      }
      up(0)
      up(1)
    }
    assertRange(30)

    touchEmptyTimeline { at ->
      down(0, at - Offset(50f, 0f))
      down(1, at)
      repeat(8) { moveBy(1, Offset(8f, 0f)) }
      up(0)
      up(1)
    }
    assertRange(RANGE_DAYS)
  }

  /** Fingers land in the first row, near the right edge, days after its only bar has ended. */
  private fun touchEmptyTimeline(
    settle: Boolean = true,
    gesture: TouchInjectionScope.(Offset) -> Unit,
  ) {
    val rows = composeRule.onNodeWithTag("gantt_rows").fetchSemanticsNode().boundsInRoot
    val name = composeRule.onNode(label(1)).fetchSemanticsNode().boundsInRoot
    val at = Offset(rows.right - 160f, name.center.y)
    val origin = screenOrigin()
    composeRule.onNodeWithTag("screen_gantt").performTouchInput { gesture(at - origin) }
    if (settle) composeRule.waitForIdle()
  }

  /** From one task's row to the next. */
  private fun rowPitch(): Float =
    composeRule.onNode(label(2)).fetchSemanticsNode().positionInRoot.y -
      composeRule.onNode(label(1)).fetchSemanticsNode().positionInRoot.y

  private fun assertRange(days: Int) {
    val viewModel = ViewModelProvider(composeRule.activity)[BriefingViewModel::class.java]
    composeRule.waitUntil(timeoutMillis = 10_000) { viewModel.ganttRangeDays.value == days }
  }

  /** Drags the bottom bar far enough to open the panel, then carries on with the same finger. */
  private fun dragTheLowestBar() {
    val window = composeRule.onNodeWithTag("gantt_rows").fetchSemanticsNode().boundsInRoot
    val number =
      (1..TASKS).last { candidate ->
        shown(bar(candidate)).any { it.height > 0f && it.bottom < window.bottom - 1f }
      }
    val grab = shown(bar(number)).first().center
    val origin = screenOrigin()
    val screen = composeRule.onNodeWithTag("screen_gantt")
    screen.performTouchInput {
      down(grab - origin)
      repeat(4) { moveBy(Offset(20f, 0f)) }
    }
    composeRule.waitForIdle()
    waitForTag("gantt_move_mode")
    val covered = composeRule.onNodeWithTag("gantt_rows").fetchSemanticsNode().boundsInRoot
    assertTrue(
      "the panel should have pushed the bar at $grab out of the list, now $covered",
      grab.y > covered.bottom,
    )

    val before = previewStart()
    screen.performTouchInput { repeat(4) { moveBy(Offset(20f, 0f)) } }
    composeRule.waitForIdle()
    val after = previewStart()
    screen.performTouchInput { up() }
    composeRule.waitForIdle()
    assertNotEquals("the drag stopped when the panel opened", before, after)
    assertEquals("release keeps the preview", after, previewStart())
    assertNothingWritten()

    composeRule.onNodeWithTag("gantt_move_cancel").performClick()
    composeRule.waitUntil(timeoutMillis = 10_000) {
      composeRule.onAllNodes(hasTestTag("gantt_move_mode")).fetchSemanticsNodes().isEmpty()
    }
  }

  /**
   * Looks at the pixels: a link leaves its first row, and enters its second, at mid-height.
   *
   * Everything else drawn in a row's empty stretch runs from its top to its bottom, so in one
   * column of pixels the only odd ones out are the link's.
   */
  private fun assertLinksMeetTheirRows(rightToLeft: Boolean = false) {
    LINKS.forEach { (from, to) ->
      assertLinkCrosses(from, atDay = 1.2f, rightToLeft)
      assertLinkCrosses(to, atDay = 2.6f, rightToLeft)
    }
  }

  private fun assertLinkCrosses(number: Int, atDay: Float, rightToLeft: Boolean) {
    composeRule.onNodeWithTag("gantt_rows").performScrollToIndex(number)
    composeRule.waitForIdle()
    val row = composeRule.onNodeWithTag("gantt_dependency_task_${taskId(number)}").fetchSemanticsNode()
    val fromStart = row.size.width * atDay / RANGE_DAYS
    val across = if (rightToLeft) row.size.width - fromStart else fromStart
    val expected = row.size.height / 2
    var marked: List<Int> = emptyList()
    // The picture can be a frame behind the composition.
    repeat(10) {
      Thread.sleep(200)
      // Read from the app's own window where the version allows it: a picture of the screen also
      // has whatever the system has put on top, such as "System UI isn't responding".
      val ownWindow = Build.VERSION.SDK_INT >= 26
      val picture =
        if (ownWindow) composeRule.onNode(isRoot()).captureToImage().asAndroidBitmap()
        else screenshot()
      val corner = if (ownWindow) row.positionInRoot else row.positionOnScreen
      val column =
        (2 until row.size.height - 2).map {
          picture.getPixel((corner.x + across).toInt(), corner.y.toInt() + it)
        }
      val plain = column.groupingBy { it }.eachCount().maxBy { it.value }.key
      marked = column.indices.filter { difference(column[it], plain) > 40 }.map { it + 2 }
      if (marked.isNotEmpty() && marked.all { abs(it - expected) <= 2 }) return
    }
    throw AssertionError("row $number: link expected at $expected px, drawn at $marked")
  }

  private fun difference(a: Int, b: Int): Int =
    abs(Color.red(a) - Color.red(b)) +
      abs(Color.green(a) - Color.green(b)) +
      abs(Color.blue(a) - Color.blue(b))

  private fun screenshot(): Bitmap {
    repeat(20) {
      instrumentation.uiAutomation.takeScreenshot()?.let {
        return it.copy(Bitmap.Config.ARGB_8888, false)
      }
      Thread.sleep(250)
    }
    error("device screenshot was unavailable after retries")
  }

  private fun AccessibilityNodeProvider.describe(tag: String) = describe(hasTestTag(tag))

  private fun AccessibilityNodeProvider.describe(matcher: SemanticsMatcher): AccessibilityNodeInfo {
    val id = composeRule.onNode(matcher).fetchSemanticsNode().id
    return composeRule.runOnIdle { requireNotNull(createAccessibilityNodeInfo(id)) }
  }

  /** Each node's successor in reading order, which Compose publishes for tests alone. */
  private fun traversalOrder(provider: AccessibilityNodeProvider, root: SemanticsNode) =
    composeRule.runOnIdle {
      everyNode(root)
        .mapNotNull { node ->
          val info = provider.createAccessibilityNodeInfo(node.id) ?: return@mapNotNull null
          provider.addExtraDataToAccessibilityNodeInfo(node.id, info, TRAVERSAL_BEFORE, Bundle())
          val before = info.extras.getInt(TRAVERSAL_BEFORE, -1)
          if (before == -1) null else node.id to before
        }
        .toMap()
    }

  private fun everyNode(node: SemanticsNode): List<SemanticsNode> =
    listOf(node) + node.children.flatMap(::everyNode)

  private fun focusedRow(): Int? =
    composeRule.onAllNodes(isFocused()).fetchSemanticsNodes().firstNotNullOfOrNull { node ->
      val words =
        node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
          node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
      words.firstNotNullOfOrNull { Regex("Row (\\d{4})").find(it)?.groupValues?.get(1)?.toInt() }
    }

  private fun leftOfRow(number: Int): Float =
    composeRule
      .onNodeWithTag("gantt_dependency_task_${taskId(number)}")
      .fetchSemanticsNode()
      .positionInRoot
      .x

  private fun screenOrigin(): Offset =
    composeRule.onNodeWithTag("screen_gantt").fetchSemanticsNode().positionInRoot

  private fun previewStart(): String =
    composeRule
      .onNodeWithTag("gantt_move_start")
      .fetchSemanticsNode()
      .config[SemanticsProperties.Text]
      .joinToString("") { it.text }

  private fun assertNothingWritten() {
    val stored = runBlocking { database.planDao().getBlocksForBoard(boardId) }
    assertEquals((1..TASKS).associate { blockId(it) to startOf(it) }, stored.associate { it.id to it.startAt })
  }

  private fun bar(number: Int) =
    hasTestTag("plan_gantt_item") and
      hasContentDescription("${title(number)},", substring = true)

  private fun label(number: Int) =
    hasText(title(number)) and hasClickAction() and !hasTestTag("plan_gantt_item")

  private fun shown(matcher: SemanticsMatcher): List<Rect> =
    composeRule.onAllNodes(matcher).fetchSemanticsNodes().map { it.boundsInRoot }.filter {
      it.width > 0f && it.height > 0f
    }

  private fun title(number: Int) = "Row %04d %s".format(Locale.ROOT, number, token)

  private fun taskId(number: Int) = "task_${token}_$number"

  private fun blockId(number: Int) = "block_${token}_$number"

  /** Today, except the far end of each link and one bar on the last day in range. */
  private fun startOf(number: Int): Long {
    val day =
      when (number) {
        in LINKS.map { it.second } -> 3
        FAR_TASK -> RANGE_DAYS - 1
        else -> 0
      }
    return ScheduleAnalysis.startOfDayOffset(today, day) + 10 * 3_600_000L
  }

  private val today = ScheduleAnalysis.startOfDay(System.currentTimeMillis())

  private fun openMap(asPage: Boolean = false) {
    val viewModel = ViewModelProvider(composeRule.activity)[BriefingViewModel::class.java]
    composeRule.runOnIdle {
      viewModel.setGanttRangeDays(RANGE_DAYS)
      viewModel.selectDay(today)
    }
    composeRule.waitUntil(timeoutMillis = 30_000) {
      viewModel.activePlanBoardId.value == boardId &&
        viewModel.planItems.value.size == TASKS &&
        viewModel.ganttRangeDays.value == RANGE_DAYS
    }
    composeRule.onNodeWithTag("tab_Plan").performClick()
    composeRule.waitUntilExactlyOneExists(hasTestTag("plan_view_switcher"), timeoutMillis = 30_000)
    composeRule.onNodeWithText("Gantt").performClick()
    composeRule.waitUntil(timeoutMillis = 30_000) { shown(bar(1)).isNotEmpty() }
    if (asPage) {
      composeRule.onNodeWithTag("gantt_open_focus").performClick()
      waitForTag("gantt_exit_focus")
      composeRule.waitUntil(timeoutMillis = 30_000) { shown(bar(1)).isNotEmpty() }
    }
  }

  private fun waitForTag(tag: String) {
    composeRule.waitUntilExactlyOneExists(hasTestTag(tag), timeoutMillis = 15_000)
  }

  private fun setWindow(widthDp: Int, heightDp: Int) {
    changeDevice({ it.densityDpi == 320 && it.smallestScreenWidthDp == widthDp }) {
      shell("wm density 320")
      shell("wm size ${widthDp * 2}x${heightDp * 2}")
    }
  }

  /**
   * Changes a device setting, and waits for the activity that is rebuilt to match it.
   *
   * The wait is for the activity itself. Asking the compose rule to go idle while one activity is
   * being replaced by the next can leave it polling a screen that is already gone, for good.
   */
  private fun changeDevice(expected: (Configuration) -> Boolean, change: () -> Unit) {
    change()
    val deadline = SystemClock.uptimeMillis() + 20_000
    var matchedSince = 0L
    var last: Activity? = null
    while (matchedSince == 0L || SystemClock.uptimeMillis() - matchedSince < 1_000) {
      check(SystemClock.uptimeMillis() < deadline) { "the activity never took on the new setting" }
      Thread.sleep(100)
      val current = resumedActivity()?.takeIf { expected(it.resources.configuration) }
      // A size and a density arrive as two changes, so it has to stay the same one for a while.
      if (current == null || current !== last) {
        matchedSince = if (current == null) 0L else SystemClock.uptimeMillis()
        last = current
      }
    }
    composeRule.waitForIdle()
  }

  private fun resumedActivity(): Activity? {
    var found: Activity? = null
    instrumentation.runOnMainSync {
      found =
        ActivityLifecycleMonitorRegistry.getInstance()
          .getActivitiesInStage(Stage.RESUMED)
          .firstOrNull { it.window.decorView.isLaidOut }
    }
    return found
  }

  private fun shell(command: String) {
    val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
    FileInputStream(descriptor.fileDescriptor).use { stream -> stream.readBytes() }
  }

  private fun seed() {
    runBlocking {
      planRepository.ensureCatalog()
      settingsSnapshot =
        listOf(SettingKeys.ACTIVE_PLAN_BOARD_ID, SettingKeys.PLAN_VIEW, SettingKeys.GANTT_RANGE_DAYS)
          .associateWith { briefingRepository.readSetting(it) }
      val now = System.currentTimeMillis()
      database.withTransaction {
        val dao = database.planDao()
        dao.insertBoard(
          PlanBoard(
            id = boardId,
            name = "Rows $token",
            nameKey = "rows $token",
            rank = dao.maxBoardRank() + 10_000L,
            createdAt = now,
            updatedAt = now,
          )
        )
        for (number in 1..TASKS) {
          dao.insertItem(
            PlanItem(
              id = taskId(number),
              boardId = boardId,
              title = title(number),
              rank = number * 1_000L,
              effortMinutes = 60,
              createdAt = now,
              updatedAt = now,
            )
          )
          dao.insertBlock(
            PlanBlock(
              id = blockId(number),
              planItemId = taskId(number),
              startAt = startOf(number),
              endAt = startOf(number) + 3_600_000L,
              createdAt = now,
              updatedAt = now,
            )
          )
        }
      }
      LINKS.forEach { (from, to) -> planRepository.addDependency(taskId(from), taskId(to)) }
      briefingRepository.writeSetting(SettingKeys.ACTIVE_PLAN_BOARD_ID, boardId)
    }
  }

  private companion object {
    const val TASKS = 60
    const val RANGE_DAYS = 7
    const val PLACE = 30
    const val FAR_TASK = 20

    /** Near the top, and deep enough that a pixel of error a row would show. */
    val LINKS = listOf(3 to 6, 45 to 48)

    const val TRAVERSAL_BEFORE = "android.view.accessibility.extra.EXTRA_DATA_TEST_TRAVERSALBEFORE_VAL"
  }
}
