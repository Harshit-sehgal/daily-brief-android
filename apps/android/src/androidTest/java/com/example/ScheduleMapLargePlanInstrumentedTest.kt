package com.example

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.core.ScheduleAnalysis
import com.example.data.database.AppDatabase
import com.example.data.model.PlanBlock
import com.example.data.model.PlanBoard
import com.example.data.model.PlanItem
import com.example.data.prefs.SettingKeys
import com.example.data.repository.BriefingRepository
import com.example.data.repository.PlanRepository
import com.example.ui.viewmodel.BriefingViewModel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The Schedule map composes the rows on screen, not the rows in the plan.
 *
 * Drawing them all in one Column closed the app: past roughly 1,250 tasks the column is taller than
 * Compose can express in a child's constraints, and it throws. This plan is past that point.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ScheduleMapLargePlanInstrumentedTest {
  @get:Rule val composeRule = createAndroidComposeRule<MainActivity>()

  private val context
    get() = InstrumentationRegistry.getInstrumentation().targetContext

  private val database by lazy { AppDatabase.getDatabase(context) }
  private val planRepository by lazy { PlanRepository(context) }
  private val briefingRepository by lazy { BriefingRepository(context) }
  private val token = System.nanoTime().toString(16)
  private val boardId = "gantt_large_$token"
  private var settingsSnapshot: Map<String, String?> = emptyMap()

  @After
  fun cleanUp() {
    runBlocking {
      settingsSnapshot.forEach { (key, value) ->
        if (value == null) briefingRepository.deleteSetting(key) else briefingRepository.writeSetting(key, value)
      }
      // Blocks go with their items, through the foreign key.
      database.openHelper.writableDatabase.execSQL(
        "DELETE FROM plan_items WHERE boardId = ?",
        arrayOf(boardId),
      )
      database.planDao().getBoard(boardId)?.let { database.planDao().deleteBoard(it) }
    }
  }

  @Test
  fun aPlanTooTallToMeasureStillOpensScrollsAndZooms() {
    seed()
    val viewModel = ViewModelProvider(composeRule.activity)[BriefingViewModel::class.java]
    composeRule.runOnIdle { viewModel.setGanttRangeDays(30) }
    composeRule.waitUntil(timeoutMillis = 60_000) {
      viewModel.activePlanBoardId.value == boardId &&
        viewModel.planItems.value.size == TASKS &&
        viewModel.ganttRangeDays.value == 30
    }
    composeRule.onNodeWithTag("tab_Plan").performClick()
    composeRule.waitUntilExactlyOneExists(hasTestTag("plan_view_switcher"), timeoutMillis = 60_000)
    composeRule.onNodeWithText("Gantt").performClick()
    composeRule.waitUntil(timeoutMillis = 60_000) { shows(1) }

    val composed = composeRule.onAllNodes(hasTestTag("plan_gantt_item")).fetchSemanticsNodes().size
    assertTrue("$composed bars composed for one screen of a $TASKS-task plan", composed < 100)

    // One finger on the timeline moves through the plan...
    val rows = composeRule.onNodeWithTag("gantt_rows")
    rows.performTouchInput {
      val x = right - 24.dp.toPx()
      swipe(Offset(x, bottom - 1f), Offset(x, top + 1f), durationMillis = 200)
    }
    composeRule.waitUntil(timeoutMillis = 15_000) { !shows(1) }

    // ...and two fingers zoom it, even moving the way a scroll does.
    rows.performTouchInput {
      val x = right - 24.dp.toPx()
      pinch(
        start0 = Offset(x, centerY - height * 0.05f),
        end0 = Offset(x, centerY - height * 0.45f),
        start1 = Offset(x, centerY + height * 0.05f),
        end1 = Offset(x, centerY + height * 0.45f),
      )
    }
    composeRule.waitUntil(timeoutMillis = 15_000) { viewModel.ganttRangeDays.value == 7 }

    // The Inbox heading is row 0, so the last task's row index is the number of tasks. The zoom
    // kept the days under the fingers, which are not today's, so the row is found by its label.
    rows.performScrollToIndex(TASKS)
    composeRule.waitUntilExactlyOneExists(hasText(title(TASKS)), timeoutMillis = 15_000)
    composeRule.onNodeWithText(title(TASKS)).assertIsDisplayed()
  }

  private fun bar(number: Int) =
    hasTestTag("plan_gantt_item") and
      hasContentDescription("${title(number)},", substring = true)

  private fun shows(number: Int): Boolean =
    composeRule.onAllNodes(bar(number)).fetchSemanticsNodes().isNotEmpty()

  private fun title(number: Int) = "Row %04d %s".format(number, token)

  private fun seed() {
    runBlocking {
      planRepository.ensureCatalog()
      settingsSnapshot =
        listOf(SettingKeys.ACTIVE_PLAN_BOARD_ID, SettingKeys.PLAN_VIEW, SettingKeys.GANTT_RANGE_DAYS)
          .associateWith { briefingRepository.readSetting(it) }
      val now = System.currentTimeMillis()
      // Today, so every bar sits in the first column the canvas shows.
      val start = ScheduleAnalysis.startOfDay(now) + 10 * 3_600_000L
      database.withTransaction {
        val dao = database.planDao()
        dao.insertBoard(
          PlanBoard(
            id = boardId,
            name = "Large plan $token",
            nameKey = "large plan $token",
            rank = dao.maxBoardRank() + 10_000L,
            createdAt = now,
            updatedAt = now,
          )
        )
        for (number in 1..TASKS) {
          val id = "task_${token}_$number"
          dao.insertItem(
            PlanItem(
              id = id,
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
              id = "block_${token}_$number",
              planItemId = id,
              startAt = start,
              endAt = start + 3_600_000L,
              createdAt = now,
              updatedAt = now,
            )
          )
        }
      }
      briefingRepository.writeSetting(SettingKeys.ACTIVE_PLAN_BOARD_ID, boardId)
    }
  }

  private companion object {
    const val TASKS = 1_500
  }
}
