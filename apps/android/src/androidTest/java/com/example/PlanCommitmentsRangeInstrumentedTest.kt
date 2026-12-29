package com.example

import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.core.ScheduleAnalysis
import com.example.data.database.AppDatabase
import com.example.data.model.BriefingEvent
import com.example.data.model.EventSource
import com.example.ui.viewmodel.BriefingViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What an open Home or Plan keeps in memory is this week's commitments, not the calendar's history.
 *
 * Sync leaves past entries where they are, so a flow over the whole board grows for as long as the
 * app is used, and is read again in full after every change to any event.
 */
@RunWith(AndroidJUnit4::class)
class PlanCommitmentsRangeInstrumentedTest {
  @get:Rule val composeRule = createAndroidComposeRule<MainActivity>()

  private val eventDao by lazy {
    AppDatabase.getDatabase(InstrumentationRegistry.getInstrumentation().targetContext).eventDao()
  }
  private val token = "range_${System.nanoTime()}"
  private val ids = mutableListOf<String>()

  @After
  fun cleanUp() {
    runBlocking { ids.forEach { eventDao.deleteEventById(it) } }
  }

  @Test
  fun healthKeepsOnlyTheWeekAndTheMapStillHasEverything() {
    val viewModel = ViewModelProvider(composeRule.activity)[BriefingViewModel::class.java]
    composeRule.waitUntil(timeoutMillis = 15_000) { viewModel.activePlanBoard.value != null }
    val board = requireNotNull(viewModel.activePlanBoard.value).name
    val today = ScheduleAnalysis.startOfDay(System.currentTimeMillis())
    val weekEnd = ScheduleAnalysis.startOfDayOffset(today, 7)
    runBlocking {
      eventDao.insertEvents(
        listOf(
          event("lastMonth", board, ScheduleAnalysis.startOfDayOffset(today, -30)),
          event("endsAsTodayBegins", board, today - HALF_HOUR),
          event("runsIntoToday", board, today - HALF_HOUR / 2),
          event("lastOfTheWeek", board, weekEnd - HALF_HOUR),
          event("startsAsTheWeekEnds", board, weekEnd),
          event("elsewhere", "$board $token", today + HALF_HOUR),
        )
      )
    }

    assertEquals(
      listOf("runsIntoToday", "lastOfTheWeek"),
      firstWithMine(viewModel.planCommitments),
    )
    assertEquals(
      listOf(
        "lastMonth",
        "endsAsTodayBegins",
        "runsIntoToday",
        "lastOfTheWeek",
        "startsAsTheWeekEnds",
      ),
      firstWithMine(viewModel.allPlanCommitments),
    )
  }

  private fun firstWithMine(flow: Flow<List<BriefingEvent>>): List<String> = runBlocking {
    withTimeout(15_000) { flow.map(::mine).first { it.isNotEmpty() } }
  }

  private fun mine(events: List<BriefingEvent>) =
    events.filter { it.id.startsWith(token) }.map { it.title }

  private fun event(name: String, board: String, start: Long) =
    BriefingEvent(
      id = "$token-$name".also { ids += it },
      title = name,
      startTime = start,
      endTime = start + HALF_HOUR,
      source = EventSource.MANUAL,
      description = null,
      isDeadline = false,
      isUrgent = false,
      kanbanBoard = board,
    )

  private companion object {
    const val HALF_HOUR = 1_800_000L
  }
}
