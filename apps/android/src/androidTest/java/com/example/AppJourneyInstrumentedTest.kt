package com.example

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.lifecycle.ViewModelProvider
import com.example.core.ScheduleAnalysis
import com.example.ui.viewmodel.BriefingViewModel
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppJourneyInstrumentedTest {
  @get:Rule val composeRule = createAndroidComposeRule<MainActivity>()

  @Test
  fun primaryNavigationIsMinimalAndSettingsRemainsEasyToReach() {
    composeRule.onNodeWithTag("tab_Home").performClick()
    composeRule.onNodeWithTag("home_title").assertTextEquals("Today")

    listOf("Home", "Calendar", "Plan").forEach { destination ->
      composeRule.onNodeWithTag("tab_$destination").assertIsDisplayed()
    }
    composeRule.onNodeWithTag("tab_Settings").assertDoesNotExist()

    composeRule.onNodeWithTag("open_settings").performClick()
    composeRule.onNodeWithText("Settings").assertIsDisplayed()
    composeRule.activity.onBackPressedDispatcher.onBackPressed()
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("home_focus").assertIsDisplayed()
  }

  @Test
  fun calendarMakesEveryDateViewAndGlobalActionVisible() {
    composeRule.onNodeWithTag("tab_Calendar").performClick()

    composeRule.onNodeWithTag("calendar_view_switcher").assertIsDisplayed()
    composeRule.onNodeWithText("Agenda").assertIsDisplayed()
    composeRule.onNodeWithText("Timeline").assertIsDisplayed().performClick()
    waitUntilDisplayed("timeline_grid")
    composeRule.onNodeWithContentDescription("Search and commands").assertIsDisplayed()
    composeRule.onNodeWithContentDescription("Open settings").assertIsDisplayed()
  }

  @Test
  fun paletteSettingsReturnsToTheRootThatOpenedIt() {
    composeRule.onNodeWithTag("tab_Calendar").performClick()
    composeRule.onNodeWithContentDescription("Search and commands").performClick()
    composeRule.onNodeWithTag("palette_query").performTextInput("Go to Settings")
    composeRule.onNodeWithTag("palette_query").performImeAction()
    composeRule.onNodeWithText("Settings").assertIsDisplayed()

    composeRule.activity.onBackPressedDispatcher.onBackPressed()
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("screen_calendar").assertIsDisplayed()
  }

  @Test
  fun planKeepsBoardAndScheduleMapTogether() {
    composeRule.onNodeWithTag("tab_Plan").performClick()

    composeRule.onNodeWithTag("plan_view_switcher").assertIsDisplayed()
    composeRule.onNodeWithText("Gantt").assertIsDisplayed().performClick()
    waitUntilDisplayed("screen_gantt")
    listOf(7, 30, 90).forEach { days ->
      composeRule.onNodeWithTag("gantt_range_$days").assertIsDisplayed()
    }
  }

  @Test
  fun creatingFlexibleWorkFromGanttReturnsToItsVisibleOutlineRow() {
    val title = "Gantt capture ${System.nanoTime()}"

    composeRule.onNodeWithTag("tab_Plan").performClick()
    composeRule.onNodeWithText("Gantt").performClick()
    waitUntilDisplayed("screen_gantt")
    composeRule.onNodeWithTag("add_task").performClick()
    composeRule.onNodeWithTag("task_title").performTextInput(title)
    composeRule.onNodeWithTag("task_save").performScrollTo().assertIsEnabled().performClick()

    waitUntilDisplayed("screen_plan_outline")
    composeRule.onNode(hasTestTag("plan_item") and hasText(title)).assertIsDisplayed().performClick()
    composeRule.onNodeWithTag("task_delete").performScrollTo().performClick()
    composeRule.onNodeWithTag("task_delete_confirm").performClick()
    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule
        .onAllNodes(hasTestTag("plan_item") and hasText(title))
        .fetchSemanticsNodes()
        .isEmpty()
    }
  }

  @Test
  fun taskCapturePersistsInPlanInboxWithoutCreatingACalendarEvent() {
    val title = "Plan task ${System.nanoTime()}"

    composeRule.onNodeWithTag("tab_Plan").performClick()
    composeRule.onNodeWithText("Outline").performClick()
    waitUntilDisplayed("screen_plan_outline")

    composeRule.onNodeWithTag("add_task").performClick()
    composeRule.onNodeWithTag("task_editor").assertIsDisplayed()
    composeRule.onNodeWithTag("task_title").performTextInput(title)
    composeRule.onNodeWithTag("task_effort").performTextInput("45")
    composeRule.onNodeWithTag("task_save").performScrollTo().assertIsEnabled().performClick()

    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule.onAllNodes(hasTestTag("task_editor")).fetchSemanticsNodes().isEmpty()
    }
    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule
        .onAllNodes(hasTestTag("plan_item") and hasText(title))
        .fetchSemanticsNodes()
        .size == 1
    }

    composeRule.onNodeWithText("Board").performClick()
    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule
        .onAllNodes(hasTestTag("plan_board_item") and hasText(title))
        .fetchSemanticsNodes()
        .size == 1
    }

    // The Board's "Schedule" button duplicated the Gantt tab directly above it, so the tab is the
    // only way now — which is also the way a person would look for it.
    composeRule.onNodeWithText("Gantt").performClick()
    waitUntilDisplayed("screen_gantt")
    composeRule
      .onNodeWithContentDescription("Add schedule block for $title")
      .performScrollTo()
      .performClick()
    composeRule.onNodeWithTag("gantt_block_duration").assertTextContains("45")
    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule
        .onAllNodes(
          hasTestTag("gantt_block_work_schedule") and
            hasText("Default working week", substring = true)
        )
        .fetchSemanticsNodes()
        .size == 1 &&
        composeRule
          .onAllNodes(
            hasText(
              "Ready to schedule within working time and fixed commitments.",
              substring = true,
            )
          )
          .fetchSemanticsNodes()
          .size == 1
    }
    composeRule
      .onNodeWithTag("gantt_block_save")
      .assertIsEnabled()
      .performClick()
    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule
        .onAllNodes(
          hasTestTag("plan_gantt_item") and
            hasContentDescription(title, substring = true)
        )
        .fetchSemanticsNodes()
        .size == 1
    }

    composeRule.onNodeWithTag("tab_Calendar").performClick()
    composeRule.onNodeWithText("Agenda").performClick()
    composeRule.onNode(hasTestTag("agenda_item") and hasText(title)).assertDoesNotExist()

    composeRule.onNodeWithTag("tab_Plan").performClick()
    composeRule.onNodeWithText("Outline").performClick()
    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule
        .onAllNodes(hasTestTag("plan_item") and hasText(title))
        .fetchSemanticsNodes()
        .size == 1
    }
    composeRule.onNode(hasTestTag("plan_item") and hasText(title)).performClick()
    composeRule.onNodeWithTag("task_delete").performScrollTo().performClick()
    composeRule.onNodeWithTag("task_delete_confirm").performClick()
    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule
        .onAllNodes(hasTestTag("plan_item") and hasText(title))
        .fetchSemanticsNodes()
        .isEmpty()
    }
  }

  @Test
  fun taskSaveSurvivesActivityRecreationWithoutStrandingTheEditor() {
    val title = "Recreated task save ${System.nanoTime()}"

    composeRule.onNodeWithTag("tab_Plan").performClick()
    composeRule.onNodeWithText("Outline").performClick()
    composeRule.onNodeWithTag("add_task").performClick()
    composeRule.onNodeWithTag("task_title").performTextInput(title)
    composeRule.onNodeWithTag("task_save").performScrollTo().assertIsEnabled().performClick()
    composeRule.activityRule.scenario.recreate()

    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule.onAllNodes(hasTestTag("task_editor")).fetchSemanticsNodes().isEmpty()
    }
    composeRule.onNodeWithTag("tab_Plan").performClick()
    composeRule.onNodeWithText("Outline").performClick()
    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule
        .onAllNodes(hasTestTag("plan_item") and hasText(title))
        .fetchSemanticsNodes()
        .size == 1
    }

    composeRule.onNode(hasTestTag("plan_item") and hasText(title)).performClick()
    composeRule.onNodeWithTag("task_delete").performScrollTo().performClick()
    composeRule.onNodeWithTag("task_delete_confirm").performClick()
    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule
        .onAllNodes(hasTestTag("plan_item") and hasText(title))
        .fetchSemanticsNodes()
        .isEmpty()
    }
  }

  @Test
  fun taskAndEventCaptureSwitchWithoutLosingTheTitle() {
    val title = "Capture handoff ${System.nanoTime()}"

    composeRule.onNodeWithTag("tab_Plan").performClick()
    composeRule.onNodeWithText("Outline").performClick()
    composeRule.onNodeWithTag("add_task").performClick()
    composeRule.onNodeWithTag("task_title").performTextInput(title)

    val captureTab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
    composeRule.onNode(hasText("Event") and captureTab).performScrollTo().performClick()
    waitUntilDisplayed("event_editor")
    composeRule.onNodeWithTag("editor_title").assertTextContains(title)

    composeRule.onNode(hasText("Task") and captureTab).performClick()
    waitUntilDisplayed("task_editor")
    composeRule.onNodeWithTag("task_title").assertTextContains(title)
  }

  @Test
  fun cancellingEventAfterTaskOnlyEditsRequiresDiscardConfirmation() {
    composeRule.onNodeWithTag("tab_Plan").performClick()
    composeRule.onNodeWithText("Outline").performClick()
    composeRule.onNodeWithTag("add_task").performClick()
    composeRule.onNodeWithTag("task_editor").assertIsDisplayed()

    // Effort has no Event equivalent. The capture session must therefore remain
    // dirty after switching types even when the shared title and notes are blank.
    composeRule.onNodeWithTag("task_effort").performTextInput("45")
    val captureTab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
    composeRule.onNode(hasText("Event") and captureTab).performScrollTo().performClick()
    waitUntilDisplayed("event_editor")

    composeRule.onNodeWithText("Cancel").performScrollTo().performClick()
    composeRule.onNodeWithText("Discard unsaved changes?").assertIsDisplayed()
    composeRule.onNodeWithText("Discard").performClick()

    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule.onAllNodes(hasTestTag("event_editor")).fetchSemanticsNodes().isEmpty() &&
        composeRule.onAllNodes(hasTestTag("task_editor")).fetchSemanticsNodes().isEmpty()
    }
    waitUntilDisplayed("screen_plan_outline")
  }

  @Test
  fun createEditAndDeleteJourneyPersistsThroughRoom() {
    val title = "Emulator journey ${System.nanoTime()}"

    // The app opens on Home; event rows live in Calendar's Agenda view.
    composeRule.onNodeWithTag("tab_Calendar").performClick()
    composeRule.onNodeWithText("Agenda").performClick()

    composeRule.onNodeWithTag("add_event").performClick()
    composeRule.onNodeWithTag("editor_title").performTextInput(title)
    composeRule.onNodeWithTag("editor_save").performScrollTo().performClick()

    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule.onAllNodes(hasTestTag("event_editor")).fetchSemanticsNodes().isEmpty()
    }
    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule
        .onAllNodes(hasTestTag("agenda_item") and hasText(title))
        .fetchSemanticsNodes()
        .size == 1
    }

    // Timeline keeps the bar visually proportional to time while exposing a
    // full-sized, labelled edit target for touch, TalkBack and keyboard users.
    composeRule.onNodeWithText("Timeline").performClick()
    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule
        .onAllNodes(hasTestTag("timeline_block") and hasText(title))
        .fetchSemanticsNodes()
        .size == 1
    }
    composeRule
      .onNode(hasTestTag("timeline_block") and hasText(title))
      .assertHasClickAction()
      .assertHeightIsAtLeast(48.dp)

    // The same Room row must become a real bar in Plan's schedule map, not a
    // disconnected mock or empty-state-only implementation.
    composeRule.onNodeWithTag("tab_Plan").performClick()
    composeRule.onNodeWithText("Gantt").performClick()
    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule
        .onAllNodes(hasContentDescription("$title, fixed calendar commitment", substring = true))
        .fetchSemanticsNodes()
        .size == 1
    }
    composeRule
      .onNodeWithContentDescription("$title, fixed calendar commitment", substring = true)
      .assertHasClickAction()

    composeRule.onNodeWithTag("tab_Calendar").performClick()
    composeRule.onNodeWithText("Agenda").performClick()
    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule
        .onAllNodes(hasTestTag("agenda_item") and hasText(title))
        .fetchSemanticsNodes()
        .size == 1
    }
    composeRule.onNode(hasTestTag("agenda_item") and hasText(title)).performClick()
    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule.onAllNodes(hasTestTag("editor_delete")).fetchSemanticsNodes().size == 1
    }
    composeRule.onNodeWithTag("editor_delete").performClick()
    composeRule.onNodeWithTag("editor_delete_confirm").performClick()

    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule
        .onAllNodes(hasTestTag("agenda_item") and hasText(title))
        .fetchSemanticsNodes()
        .isEmpty()
    }
  }

  @Test
  fun homeCreateUsesTodayAfterBrowsingAnotherCalendarDate() {
    val title = "Home create ${System.nanoTime()}"
    val viewModel = ViewModelProvider(composeRule.activity)[BriefingViewModel::class.java]
    val today = ScheduleAnalysis.startOfDay(System.currentTimeMillis())

    composeRule.onNodeWithTag("tab_Calendar").performClick()
    composeRule.onNodeWithText("Agenda").performClick()
    composeRule.runOnIdle { viewModel.selectToday() }
    composeRule.onNodeWithContentDescription("Next day").performClick()
    composeRule.runOnIdle {
      org.junit.Assert.assertEquals(ScheduleAnalysis.startOfDayOffset(today, 1), viewModel.selectedDay.value)
    }

    composeRule.onNodeWithTag("tab_Home").performClick()
    composeRule.onNodeWithTag("add_event").performClick()
    composeRule.onNodeWithTag("editor_title").performTextInput(title)
    composeRule.onNodeWithTag("editor_save").performScrollTo().performClick()
    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule.onAllNodes(hasTestTag("event_editor")).fetchSemanticsNodes().isEmpty()
    }
    composeRule.runOnIdle { org.junit.Assert.assertEquals(today, viewModel.selectedDay.value) }

    composeRule.onNodeWithTag("tab_Calendar").performClick()
    composeRule.onNodeWithText("Agenda").performClick()
    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule
        .onAllNodes(hasTestTag("agenda_item") and hasText(title))
        .fetchSemanticsNodes()
        .size == 1
    }
    composeRule.onNode(hasTestTag("agenda_item") and hasText(title)).performClick()
    composeRule.onNodeWithTag("editor_delete").performScrollTo().performClick()
    composeRule.onNodeWithTag("editor_delete_confirm").performClick()
    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule
        .onAllNodes(hasTestTag("agenda_item") and hasText(title))
        .fetchSemanticsNodes()
        .isEmpty()
    }
  }

  @Test
  fun deferringAnEventKeepsTheCurrentDayOpen() {
    val title = "Defer journey ${System.nanoTime()}"

    composeRule.onNodeWithTag("tab_Calendar").performClick()
    composeRule.onNodeWithText("Agenda").performClick()
    val viewModel = ViewModelProvider(composeRule.activity)[BriefingViewModel::class.java]
    composeRule.runOnIdle { viewModel.selectToday() }
    composeRule.onNodeWithTag("add_event").performClick()
    composeRule.onNodeWithTag("editor_title").performTextInput(title)
    composeRule.onNodeWithTag("editor_deadline").performScrollTo().performClick()
    composeRule.onNodeWithTag("editor_save").performScrollTo().performClick()
    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule.onAllNodes(hasTestTag("event_editor")).fetchSemanticsNodes().isEmpty()
    }

    // Priority grouping places this deadline at the top even on a populated device.
    composeRule.onNodeWithTag("agenda_grouping").performClick()
    composeRule.onNodeWithText("Priority").performClick()

    try {
      composeRule.waitUntil(timeoutMillis = 15_000) {
        composeRule
          .onAllNodes(hasTestTag("agenda_item") and hasText(title))
          .fetchSemanticsNodes()
          .size == 1
      }
      android.util.Log.i("DEFER", "OK|$title")
    } catch (e: Throwable) {
      dumpDefer(viewModel, title)
      throw e
    }
    val selectedBeforeMove = viewModel.selectedDay.value
    org.junit.Assert.assertEquals(
      ScheduleAnalysis.startOfDay(System.currentTimeMillis()),
      selectedBeforeMove,
    )
    composeRule
      .onNode(hasTestTag("agenda_item") and hasText(title))
      .performTouchInput { swipeRight() }

    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule
        .onAllNodes(hasTestTag("agenda_item") and hasText(title))
        .fetchSemanticsNodes()
        .isEmpty()
    }
    composeRule.runOnIdle {
      org.junit.Assert.assertEquals(selectedBeforeMove, viewModel.selectedDay.value)
    }
    composeRule.onNodeWithText("Tomorrow").assertDoesNotExist()

    // Prove the event moved, then remove the test data from the device.
    composeRule.onNodeWithContentDescription("Next day").performClick()
    composeRule.waitUntil(timeoutMillis = 15_000) {
      composeRule
        .onAllNodes(hasTestTag("agenda_item") and hasText(title))
        .fetchSemanticsNodes()
        .size == 1
    }
    composeRule.onNode(hasTestTag("agenda_item") and hasText(title)).performClick()
    composeRule.onNodeWithTag("editor_delete").performScrollTo().performClick()
    composeRule.onNodeWithTag("editor_delete_confirm").performClick()
    composeRule.onNodeWithTag("agenda_grouping").performClick()
    composeRule.onNodeWithText("Time").performClick()
    composeRule.onNodeWithContentDescription("Previous day").performClick()
  }

  /** Measurement only: is the row stored, is the flow stale, or is the screen elsewhere? */
  private fun dumpDefer(viewModel: BriefingViewModel, title: String) {
    fun say(text: String) = text.chunked(3_000).forEach { android.util.Log.i("DEFER", it) }
    val database = com.example.data.database.AppDatabase.getDatabase(composeRule.activity)
    val dao = database.eventDao()
    fun state(at: String) {
      val day = viewModel.selectedDay.value
      val bounds = ScheduleAnalysis.dayBounds(day)
      val stored =
        kotlinx.coroutines.runBlocking { dao.getEventsInRangeSync(bounds.first, bounds.last + 1) }
      say(
        "STATE|$at|now=${System.currentTimeMillis()}|day=$day|view=${viewModel.calendarView.value}" +
          "|grouping=${viewModel.agendaGrouping.value}" +
          "|flowHas=${viewModel.selectedDayEvents.value.any { it.title == title }}" +
          "|flowSize=${viewModel.selectedDayEvents.value.size}" +
          "|flowSubscribed=${(viewModel.selectedDayEvents as? kotlinx.coroutines.flow.MutableStateFlow<*>)?.subscriptionCount?.value}" +
          "|dbHas=${stored.any { it.title == title }}|dbSize=${stored.size}" +
          "|today=${viewModel.collapsedSections.value}|sections=${viewModel.todaySections.value}" +
          "|onScreen=${composeRule.onAllNodes(hasTestTag("agenda_item")).fetchSemanticsNodes().size}"
      )
    }
    runCatching {
      state("failed")
      composeRule.activity.getDatabasePath("daily_brief_database").let { file ->
        android.database.sqlite.SQLiteDatabase
          .openDatabase(file.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY)
          .use { db ->
            db.rawQuery("SELECT id, title, startTime, endTime, isAllDay FROM events WHERE title LIKE 'Defer%'", null)
              .use { c ->
                while (c.moveToNext()) say("ROW|" + (0 until c.columnCount).joinToString("|") { c.getString(it) ?: "null" })
              }
          }
    }.onFailure { say("ROWERR|$it") }
    }.onFailure { say("STATEERR|$it") }
    runCatching {
      composeRule.onAllNodes(androidx.compose.ui.test.isRoot()).fetchSemanticsNodes().forEach { root ->
        fun walk(node: androidx.compose.ui.semantics.SemanticsNode, depth: Int) {
          say("TREE|" + " ".repeat(depth) + node.boundsInRoot + " " +
            node.config.joinToString(";") { "${it.key.name}=${it.value.toString().take(80)}" }.take(400))
          node.children.forEach { walk(it, depth + 1) }
        }
        walk(root, 0)
      }
    }.onFailure { say("TREEERR|$it") }
    // Any later write to the table makes Room look again. If that brings the row back, the first
    // notice was lost.
    runCatching {
      Thread.sleep(5_000)
      state("5 s later")
      kotlinx.coroutines.runBlocking { dao.deleteEventById("no-such-event") }
      Thread.sleep(3_000)
      state("after an empty delete")
      val row = kotlinx.coroutines.runBlocking {
        val bounds = ScheduleAnalysis.dayBounds(viewModel.selectedDay.value)
        dao.getEventsInRangeSync(bounds.first, bounds.last + 1).firstOrNull()
      }
      if (row != null) kotlinx.coroutines.runBlocking { dao.insertEvents(listOf(row)) }
      Thread.sleep(3_000)
      state("after rewriting a row")
    }.onFailure { say("LATERERR|$it") }
  }

  /**
   * Choosing a view writes a setting, and the new view appears when that write comes back from the
   * database. Asserting straight after the click passes only when the database wins that race.
   */
  private fun waitUntilDisplayed(tag: String, timeoutMillis: Long = 15_000) {
    composeRule.waitUntil(timeoutMillis = timeoutMillis) {
      runCatching { composeRule.onNodeWithTag(tag).assertIsDisplayed() }.isSuccess
    }
  }
}
