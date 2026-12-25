package com.example

import android.os.SystemClock
import android.view.KeyCharacterMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.PlanMenu.closeViewOptions
import com.example.PlanMenu.openViewOptions
import com.example.data.prefs.SettingKeys
import com.example.data.repository.BriefingRepository
import com.example.ui.viewmodel.BriefingViewModel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The Plan's search box keeps every letter, however fast they come.
 *
 * The keys are real input events that do not wait for the app to go idle in between, because waiting
 * is exactly what a person typing does not do: `performTextInput` cannot see this fail.
 */
@RunWith(AndroidJUnit4::class)
class PlanSearchTypingInstrumentedTest {
  @get:Rule val composeRule = createAndroidComposeRule<MainActivity>()

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val repository by lazy { BriefingRepository(instrumentation.targetContext) }
  private var before: String? = null

  @Before
  fun rememberQuery() {
    before = runBlocking { repository.readSetting(SettingKeys.PLAN_OUTLINE_QUERY) }
  }

  @After
  fun restoreQuery() {
    runBlocking { repository.writeSetting(SettingKeys.PLAN_OUTLINE_QUERY, before.orEmpty()) }
  }

  @Test
  fun everyLetterTypedQuicklyIsKeptAndStored() {
    val viewModel = ViewModelProvider(composeRule.activity)[BriefingViewModel::class.java]
    composeRule.waitUntil(timeoutMillis = 15_000) { viewModel.activePlanBoardId.value != null }
    composeRule.onNodeWithTag("tab_Plan").performClick()
    composeRule.openViewOptions()
    composeRule.onNodeWithTag("outline_query").performScrollTo().performClick()
    composeRule.onNodeWithTag("outline_query").assertIsFocused()

    type(TEXT)

    composeRule.waitUntil(timeoutMillis = 15_000) { shown() == TEXT }
    composeRule.waitUntil(timeoutMillis = 15_000) { viewModel.outlineQuery.value == TEXT }
    composeRule.waitUntil(timeoutMillis = 15_000) {
      runBlocking { repository.readSetting(SettingKeys.PLAN_OUTLINE_QUERY) } == TEXT
    }

    // The sheet opens on what was typed, and stays that way once everything has settled.
    composeRule.closeViewOptions()
    composeRule.openViewOptions()
    assertEquals(TEXT, shown())
  }

  private fun shown(): String? =
    composeRule
      .onNodeWithTag("outline_query")
      .fetchSemanticsNode()
      .config
      .getOrNull(SemanticsProperties.EditableText)
      ?.text

  private fun type(text: String) {
    val keys = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
    text.forEach { letter ->
      keys.getEvents(charArrayOf(letter)).forEach {
        instrumentation.uiAutomation.injectInputEvent(it, true)
      }
      // The next frame is drawn before the letter can have been to the database and back.
      composeRule.mainClock.advanceTimeByFrame()
      SystemClock.sleep(60)
    }
  }

  private companion object {
    const val TEXT = "prepare the quarterly review"
  }
}
