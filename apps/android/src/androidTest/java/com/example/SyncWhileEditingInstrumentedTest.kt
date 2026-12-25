package com.example

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.data.api.NotionFetch
import com.example.data.database.AppDatabase
import com.example.data.model.BriefingEvent
import com.example.data.model.EventSource
import com.example.data.prefs.SettingKeys
import com.example.data.repository.BriefingRepository
import com.example.data.repository.SyncOutcome
import com.example.ui.viewmodel.BriefingViewModel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** A sync whose Notion read has not answered yet, and what a person does in the meantime. */
@RunWith(AndroidJUnit4::class)
class SyncWhileEditingInstrumentedTest {
  private val context = InstrumentationRegistry.getInstrumentation().targetContext
  private val eventDao = AppDatabase.getDatabase(context).eventDao()

  private val readStarted = CountDownLatch(1)
  private val notionAnswers = CountDownLatch(1)
  @Volatile private var answer = NotionFetch(emptyList(), complete = true)

  private val repository =
    BriefingRepository(context) { _, _ ->
      readStarted.countDown()
      check(notionAnswers.await(60, TimeUnit.SECONDS)) { "The test never let Notion answer" }
      answer
    }

  private val run = System.nanoTime()
  private val manualTitle = "Saved during a sync $run"
  private lateinit var settingsBefore: Map<String, String?>

  @Before
  fun connectNotion() = runBlocking<Unit> {
    settingsBefore = SETTINGS.associateWith { repository.readSetting(it) }
    // Emulators have no calendar account; leaving it on would only add a permission warning.
    repository.writeSetting(SettingKeys.DEVICE_CALENDAR_ENABLED, "false")
    repository.writeSetting(SettingKeys.NOTION_TOKEN, "test-token")
    repository.writeSetting(SettingKeys.NOTION_DB_ID, "test-database")
    repository.writeSetting(SettingKeys.NOTION_ENABLED, "true")
  }

  @After
  fun restore() = runBlocking<Unit> {
    notionAnswers.countDown()
    settingsBefore.forEach { (key, value) ->
      if (value == null) repository.deleteSetting(key) else repository.writeSetting(key, value)
    }
    eventDao.clearEventsBySources(listOf(EventSource.NOTION))
    eventDao
      .getEventsBySources(listOf(EventSource.MANUAL))
      .filter { it.title == manualTitle }
      .forEach { eventDao.deleteEventById(it.id) }
  }

  private fun row(name: String, startTime: Long = START) =
    BriefingEvent(
      id = "notion_$run$name",
      title = "From Notion",
      startTime = startTime,
      endTime = startTime + HOUR,
      source = EventSource.NOTION,
      description = null,
      isDeadline = false,
      isUrgent = false,
    )

  private fun syncUntilNotionIsAsked(): Deferred<SyncOutcome> {
    val sync =
      CoroutineScope(Dispatchers.IO).async { repository.syncSchedules(START, START + 24 * HOUR) }
    assertTrue(readStarted.await(20, TimeUnit.SECONDS))
    return sync
  }

  @Test
  fun editsFinishDuringTheReadAndItsAnswerDoesNotUndoThem() = runBlocking<Unit> {
    val edited = row("edited")
    val deleted = row("deleted")
    val untouched = row("untouched")
    val gone = row("gone")
    eventDao.insertEvents(listOf(edited, deleted, untouched, gone))
    // What Notion held when it was asked, before any of the edits below.
    answer =
      NotionFetch(
        events =
          listOf(edited, deleted, untouched.copy(startTime = START + HOUR, endTime = START + 2 * HOUR)),
        complete = true,
      )

    val sync = syncUntilNotionIsAsked()
    val mine = edited.copy(title = "Mine", startTime = START + 3 * HOUR, endTime = START + 4 * HOUR)
    withTimeout(EDIT_LIMIT_MS) {
      repository.saveEventAndWriteBack(mine)
      repository.deleteEvent(deleted.id)
    }
    assertFalse(sync.isCompleted)

    notionAnswers.countDown()
    val outcome = withTimeout(SYNC_LIMIT_MS) { sync.await() }

    assertTrue(outcome.completed)
    assertEquals(mine.copy(userEdited = true), eventDao.getEventById(edited.id))
    assertNull(eventDao.getEventById(deleted.id))
    // Rows nobody touched follow the source as before, including the one it no longer has.
    assertEquals(START + HOUR, eventDao.getEventById(untouched.id)?.startTime)
    assertNull(eventDao.getEventById(gone.id))
    assertEquals(listOf(gone.id), outcome.removedEvents.map { it.id })
  }

  @Test
  fun aRefusedDeleteDoesNotHoldBackTheRefresh() = runBlocking<Unit> {
    val kept = row("kept")
    eventDao.insertEvents(listOf(kept))
    answer = NotionFetch(listOf(kept.copy(title = "Renamed in Notion")), complete = true)

    val sync = syncUntilNotionIsAsked()
    val outcome = withTimeout(EDIT_LIMIT_MS) { repository.deleteEventAndProvider(kept) }
    assertFalse(outcome.deleted)
    notionAnswers.countDown()
    withTimeout(SYNC_LIMIT_MS) { sync.await() }

    assertEquals("Renamed in Notion", eventDao.getEventById(kept.id)?.title)
  }

  @Test
  fun disconnectingDuringTheReadDropsWhatItBringsBack() = runBlocking<Unit> {
    val stored = row("stored")
    eventDao.insertEvents(listOf(stored))
    answer = NotionFetch(listOf(stored, row("late")), complete = true)

    val sync = syncUntilNotionIsAsked()
    repository.writeSetting(SettingKeys.NOTION_ENABLED, "false")
    notionAnswers.countDown()
    val outcome = withTimeout(SYNC_LIMIT_MS) { sync.await() }

    assertTrue(outcome.superseded)
    assertFalse(outcome.completed)
    assertNull(eventDao.getEventById(stored.id))
    assertNull(eventDao.getEventById("notion_${run}late"))
  }

  @Test
  fun changingTheDatabaseDuringTheReadKeepsTheOldAnswerOut() = runBlocking<Unit> {
    val stored = row("stored")
    eventDao.insertEvents(listOf(stored))
    answer = NotionFetch(listOf(row("otherDatabase")), complete = true)

    val sync = syncUntilNotionIsAsked()
    repository.writeSetting(SettingKeys.NOTION_DB_ID, "another-database")
    repository.writeSetting(SettingKeys.LAST_SYNC_AT, "0")
    notionAnswers.countDown()
    val outcome = withTimeout(SYNC_LIMIT_MS) { sync.await() }

    assertTrue(outcome.superseded)
    assertEquals(emptyList<String>(), outcome.warnings)
    assertEquals(stored, eventDao.getEventById(stored.id))
    assertNull(eventDao.getEventById("notion_${run}otherDatabase"))
    // Not recorded as a sync, so the next launch asks the new database.
    assertEquals("0", repository.readSetting(SettingKeys.LAST_SYNC_AT))
  }

  /** Opens a second view model, which is what starts the launch sync when the last one is old. */
  private suspend fun withViewModel(block: suspend (BriefingViewModel) -> Unit) {
    val store = ViewModelStore()
    val factory = viewModelFactory {
      initializer {
        BriefingViewModel(
          context.applicationContext as Application,
          SavedStateHandle(),
          repository,
        )
      }
    }
    try {
      block(
        withContext(Dispatchers.Main) {
          ViewModelProvider(store, factory)[BriefingViewModel::class.java]
        }
      )
    } finally {
      InstrumentationRegistry.getInstrumentation().runOnMainSync { store.clear() }
    }
  }

  private suspend fun saveFromEditor(viewModel: BriefingViewModel) {
    withContext(Dispatchers.Main) {
      viewModel.saveEventFromEditor(viewModel.newDraftAt(START).copy(title = manualTitle))
    }
    val token = withTimeout(EDIT_LIMIT_MS) { viewModel.eventEditorCompletion.first { it != 0L } }
    assertTrue("The save failed", token > 0L)
    assertNotNull(
      eventDao.getEventsBySources(listOf(EventSource.MANUAL)).find { it.title == manualTitle }
    )
  }

  @Test
  fun theEditorClosesWhileTheLaunchSyncIsStillWaiting() = runBlocking<Unit> {
    repository.writeSetting(SettingKeys.LAST_SYNC_AT, "0")
    withViewModel { viewModel ->
      assertTrue(readStarted.await(20, TimeUnit.SECONDS))
      assertTrue(viewModel.isSyncing.value)

      saveFromEditor(viewModel)

      assertTrue(viewModel.isSyncing.value)
      notionAnswers.countDown()
      withTimeout(SYNC_LIMIT_MS) { viewModel.isSyncing.first { !it } }
    }
  }

  @Test
  fun unreadMoveMessagesDoNotHoldUpTheNextSave() = runBlocking<Unit> {
    repository.writeSetting(SettingKeys.LAST_SYNC_AT, System.currentTimeMillis().toString())
    val moves =
      List(12) { row("move$it").copy(source = EventSource.MANUAL, title = manualTitle + " move") }
    eventDao.insertEvents(moves)
    withViewModel { viewModel ->
      // A snackbar stays up until it is read, and the ones behind it queue.
      val showing = CompletableDeferred<Unit>()
      val snackbar =
        launch(Dispatchers.Default) {
          viewModel.messages.onSubscription { showing.complete(Unit) }.collect { awaitCancellation() }
        }
      try {
        showing.await()
        withContext(Dispatchers.Main) {
          moves.forEach { viewModel.moveEventToRange(it, it.startTime + HOUR, it.endTime + HOUR) }
        }

        saveFromEditor(viewModel)

        assertTrue(moves.all { eventDao.getEventById(it.id)?.startTime == START + HOUR })
      } finally {
        snackbar.cancel()
        moves.forEach { eventDao.deleteEventById(it.id) }
      }
    }
  }

  private companion object {
    const val HOUR = 60 * 60_000L
    const val START = 1_800_000_000_000L

    /** Generous for a slow emulator, and far below the minute Notion is made to take. */
    const val EDIT_LIMIT_MS = 15_000L
    const val SYNC_LIMIT_MS = 30_000L

    val SETTINGS =
      listOf(
        SettingKeys.DEVICE_CALENDAR_ENABLED,
        SettingKeys.NOTION_TOKEN,
        SettingKeys.NOTION_DB_ID,
        SettingKeys.NOTION_ENABLED,
        SettingKeys.LAST_SYNC_AT,
      )
  }
}
