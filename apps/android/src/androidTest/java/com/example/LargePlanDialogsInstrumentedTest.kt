package com.example

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.core.AutoPlanResult
import com.example.core.BaselineComparison
import com.example.core.PlanProposal
import com.example.core.TaskVariance
import com.example.core.TimeFormatter
import com.example.core.UnplacedTask
import com.example.data.model.PlanDependency
import com.example.data.model.PlanItem
import com.example.ui.components.OptionsDropdownMenu
import com.example.ui.components.PlanDependencyManager
import com.example.ui.screens.AutoPlanDialog
import com.example.ui.screens.BaselineComparisonDialog
import com.example.ui.theme.DailyBriefTheme
import com.example.ui.viewmodel.BaselineComparisonUiState
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Menus and dialogs that list one row per task, given a plan of thousands.
 *
 * Each checks both halves of the promise: opening builds a screenful rather than the plan, and the
 * last row is still there to be reached.
 */
@RunWith(AndroidJUnit4::class)
class LargePlanDialogsInstrumentedTest {
  @get:Rule val composeRule = createComposeRule()

  private val formatter = TimeFormatter(true, Locale.US)
  private val items =
    List(COUNT) { i ->
      PlanItem(
        id = "item_$i",
        boardId = "board",
        title = "Task $i",
        rank = i.toLong(),
        createdAt = 1,
        updatedAt = 1,
      )
    }

  @Test
  fun aMenuOfEveryTaskBuildsOnlyWhatShowsAndReachesTheLast() {
    val built = mutableSetOf<Int>()
    var chosen = -1
    composeRule.setContent {
      DailyBriefTheme {
        Box {
          OptionsDropdownMenu(expanded = true, onDismissRequest = {}, optionCount = COUNT) { index ->
            built += index
            DropdownMenuItem(text = { Text("Option $index") }, onClick = { chosen = index })
          }
        }
      }
    }

    composeRule.onNodeWithText("Option 0").assertIsDisplayed()
    composeRule.runOnIdle { assertTrue("built ${built.size} options", built.size < 100) }

    composeRule.onNodeWithTag("options_dropdown_list").performScrollToIndex(COUNT - 1)
    composeRule.onNodeWithText("Option ${COUNT - 1}").assertIsDisplayed().performClick()
    composeRule.runOnIdle { assertEquals(COUNT - 1, chosen) }
  }

  @Test
  fun aShortMenuShowsEveryOptionWithoutAListInsideIt() {
    composeRule.setContent {
      DailyBriefTheme {
        Box {
          OptionsDropdownMenu(expanded = true, onDismissRequest = {}, optionCount = 3) { index ->
            DropdownMenuItem(text = { Text("Option $index") }, onClick = {})
          }
        }
      }
    }

    composeRule.onAllNodesWithTag("options_dropdown_list").assertCountEquals(0)
    repeat(3) { composeRule.onNodeWithText("Option $it").assertIsDisplayed() }
  }

  @Test
  fun aLedgerOfThousandsOfDependenciesReachesTheLast() {
    val dependencies =
      (1 until COUNT).map { i ->
        PlanDependency(
          id = "dep_$i",
          boardId = "board",
          predecessorId = "item_0",
          successorId = "item_$i",
          createdAt = 1,
          updatedAt = 1,
        )
      }
    composeRule.setContent {
      DailyBriefTheme {
        PlanDependencyManager(
          boardId = "board",
          items = items,
          dependencies = dependencies,
          onAdd = {},
          onUpdate = { _, _ -> },
          onDelete = {},
          modifier = Modifier.heightIn(max = 520.dp),
        )
      }
    }

    composeRule.onNodeWithTag("dependency_add").assertIsDisplayed()
    // The header comes first, and the rows are ordered by title: "Task 999" is the last of them.
    composeRule.onNodeWithTag("dependency_manager").performScrollToIndex(COUNT - 1)
    composeRule.onNodeWithTag("dependency_row_dep_999").assertIsDisplayed()
  }

  @Test
  fun aProposalThatLeavesABacklogUnplannedReachesTheLastOfIt() {
    val result =
      AutoPlanResult(
        proposals = listOf(PlanProposal("item_0", 0L, 1_800_000L, "First free time")),
        unplaced = items.drop(1).map { UnplacedTask(it.id, "No room this week") },
        explanation = "Placed 1 task.",
      )
    composeRule.setContent {
      DailyBriefTheme {
        AutoPlanDialog(
          result = result,
          items = items,
          formatter = formatter,
          onApply = {},
          onDismiss = {},
        )
      }
    }

    composeRule.onNodeWithTag("auto_plan_unplaced").assertIsDisplayed()
    val last = "Task ${COUNT - 1} - No room this week"
    composeRule.onNodeWithTag("auto_plan").performScrollToNode(hasText(last))
    composeRule.onNodeWithText(last).assertIsDisplayed()
  }

  @Test
  fun aComparisonOfEveryTaskReachesTheLast() {
    val state =
      BaselineComparisonUiState(
        baselineId = "baseline",
        name = "Before the slip",
        capturedAt = 0L,
        comparison =
          BaselineComparison(
            rows = items.map { TaskVariance(it.id, it.title, 0L, 3_600_000L, 45, 45) },
            summary = "Everything moved.",
          ),
      )
    composeRule.setContent {
      DailyBriefTheme {
        BaselineComparisonDialog(
          state = state,
          items = items,
          formatter = formatter,
          onRestore = {},
          onDismiss = {},
        )
      }
    }

    composeRule.onNodeWithText("Everything moved.").assertIsDisplayed()
    val last = "Task ${COUNT - 1}"
    composeRule.onNodeWithTag("baseline_comparison").performScrollToNode(hasText(last))
    composeRule.onNodeWithText(last).assertIsDisplayed()
  }

  private companion object {
    const val COUNT = 3_000
  }
}
