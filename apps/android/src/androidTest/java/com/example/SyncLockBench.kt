package com.example

import android.content.ContentUris
import android.content.ContentValues
import android.os.Build
import android.os.SystemClock
import android.provider.CalendarContract
import android.util.Log
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.data.api.BenchNotion
import com.example.data.database.AppDatabase
import com.example.data.model.BriefingEvent
import com.example.data.model.EventSource
import com.example.data.prefs.SettingKeys
import com.example.data.repository.BriefingRepository
import com.example.ui.viewmodel.BriefingViewModel
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith

/** Measurement only. One invocation is one cell. */
@RunWith(AndroidJUnit4::class)
class SyncLockBench {
  private val inst = InstrumentationRegistry.getInstrumentation()
  private val ctx = inst.targetContext
  private val args = InstrumentationRegistry.getArguments()
  private val n = args.getString("n", "3").toInt()
  private val cell = args.getString("cell", "uiSave")
  private val net = args.getString("net", "none")
  private val variant = args.getString("variant", "base")
  private val round = args.getString("round", "0")
  private val dao by lazy { AppDatabase.getDatabase(ctx).eventDao() }
  private val compose = createAndroidComposeRule<MainActivity>()

  private val setUp =
    object : ExternalResource() {
      override fun before() = runBlocking<Unit> {
        val repo = BriefingRepository(ctx)
        BenchNotion.perCallMs = if (net == "slow") 1_500 else 300
        BenchNotion.stalled = net == "stalled"
        repo.writeSetting(SettingKeys.DEVICE_CALENDAR_ENABLED, (cell == "race").toString())
        repo.writeSetting(SettingKeys.NOTION_TOKEN, "bench")
        repo.writeSetting(SettingKeys.NOTION_DB_ID, "bench")
        repo.writeSetting(SettingKeys.NOTION_ENABLED, "true")
        // Launch must not start its own sync: each sample starts one itself.
        repo.writeSetting(SettingKeys.LAST_SYNC_AT, System.currentTimeMillis().toString())
        dao.insertEvents(List(200) { manual("seed_$it", base + it * 3_600_000L) })
      }
    }

  @get:Rule val rules: RuleChain = RuleChain.outerRule(setUp).around(compose)

  private val base = System.currentTimeMillis() / 3_600_000L * 3_600_000L + 86_400_000L
  private val vm by lazy { ViewModelProvider(compose.activity)[BriefingViewModel::class.java] }

  private fun manual(id: String, start: Long) =
    BriefingEvent(
      id = id, title = "Event $id", startTime = start, endTime = start + 1_800_000L,
      source = EventSource.MANUAL, description = null, isDeadline = false, isUrgent = false,
    )

  private fun out(s: String) {
    Log.i("R3S", "R3S api=${Build.VERSION.SDK_INT} variant=$variant round=$round net=$net cell=$cell $s")
  }

  private fun onMain(block: () -> Unit) = inst.runOnMainSync(block)

  private fun until(what: String, limitMs: Long = 150_000, done: () -> Boolean) {
    val end = SystemClock.elapsedRealtime() + limitMs
    while (!done()) {
      check(SystemClock.elapsedRealtime() < end) { "Timed out: $what" }
      Thread.sleep(2)
    }
  }

  /** Returns with the first Notion request under way. */
  private fun startSync() {
    if (net == "none") return
    val before = BenchNotion.calls.get()
    onMain { vm.sync() }
    until("the sync reaching Notion") { BenchNotion.calls.get() > before }
  }

  private fun endSync() = until("the sync ending") { !vm.isSyncing.value }

  private fun row(id: String) = runBlocking { dao.getEventById(id) }

  /** From the call the button makes until its effect is there. */
  private fun sample(act: () -> Unit, done: () -> Boolean): Double {
    startSync()
    val t = System.nanoTime()
    onMain(act)
    until(cell, done = done)
    val ms = (System.nanoTime() - t) / 1e6
    out("SAMPLE ms=%.1f syncing=${vm.isSyncing.value}".format(Locale.US, ms))
    endSync()
    return ms
  }

  @Test
  fun run() {
    compose.waitForIdle()
    vm.selectedDay
    Thread.sleep(1_500)
    val v =
      when (cell) {
        "uiSave" -> List(n) { uiSave(it) }
        "race" -> { race(); return }
        "afterMoves" -> List(1) { afterMoves() }
        "syncTime" ->
          List(n) {
            val t = System.nanoTime()
            startSync()
            endSync()
            (System.nanoTime() - t) / 1e6
          }
        "apply" -> List(n) { apply(it) }
        else -> List(n) { direct(it) }
      }
    val s = v.sorted()
    out(
      "RESULT median=%.1f min=%.1f max=%.1f samples=%d"
        .format(Locale.US, (s[(s.size - 1) / 2] + s[s.size / 2]) / 2, s.first(), s.last(), s.size)
    )
  }

  private fun uiSave(i: Int): Double {
    val title = "Typed $i ${System.nanoTime()}"
    compose.onNodeWithTag("tab_Calendar").performClick()
    compose.onNodeWithText("Agenda").performClick()
    compose.onNodeWithTag("add_event").performClick()
    compose.waitUntil(20_000) {
      compose.onAllNodes(hasTestTag("event_editor")).fetchSemanticsNodes().isNotEmpty()
    }
    compose.onNodeWithTag("editor_title").performTextInput(title)
    val save = compose.onNodeWithTag("editor_save").performScrollTo()
    startSync()
    val t = System.nanoTime()
    val token = vm.eventEditorCompletion.value
    var tapped = t
    save.performClick()
    if (net != "none" && vm.eventEditorCompletion.value == token && !vm.eventEditorBusy.value) {
      // Tell a tap that never reached the button from a save that waits.
      Thread.sleep(300)
      out("MISSED bounds=${compose.onNodeWithTag("editor_save").fetchSemanticsNode().boundsInRoot}")
      inst.uiAutomation.executeShellCommand("screencap -p /data/local/tmp/miss-$variant-$round.png").close()
      Thread.sleep(1_500)
      compose.onNodeWithTag("editor_save").performScrollTo()
      tapped = System.nanoTime()
      compose.onNodeWithTag("editor_save").performClick()
      out("SECOND busy=${vm.eventEditorBusy.value} syncing=${vm.isSyncing.value}")
    }
    compose.waitUntil(60_000) {
      compose.onAllNodes(hasTestTag("event_editor")).fetchSemanticsNodes().isEmpty()
    }
    val ms = (System.nanoTime() - tapped) / 1e6
    out("SAMPLE ms=%.1f syncing=${vm.isSyncing.value}".format(Locale.US, ms))
    endSync()
    return ms
  }

  /** n quick moves in the Timeline, no snackbar dismissed, then a save from the editor. */
  private fun afterMoves(): Double {
    val events = List(n) { manual("bench_moved_$it", base + it * 3_600_000L) }
    val saved = manual("bench_saved", base)
    runBlocking { dao.insertEvents(events + saved) }
    Thread.sleep(500)
    events.forEach { e ->
      onMain { vm.moveEventToRange(e, e.startTime + 900_000, e.endTime + 900_000) }
      Thread.sleep(300)
    }
    val token = vm.eventEditorCompletion.value
    val t = System.nanoTime()
    onMain { vm.saveEventFromEditor(vm.draftFrom(saved).copy(title = "Edited")) }
    until("the save") { vm.eventEditorCompletion.value != token }
    return (System.nanoTime() - t) / 1e6
  }

  private fun direct(i: Int): Double {
    val event = manual("bench_$i", base + i * 3_600_000L)
    if (cell != "undo") runBlocking { dao.insertEvents(listOf(event)) }
    val token = vm.eventEditorCompletion.value
    return when (cell) {
      "edit" ->
        sample({ vm.saveEventFromEditor(vm.draftFrom(event).copy(title = "Edited")) }) {
          vm.eventEditorCompletion.value != token
        }
      "delete" ->
        sample({ vm.deleteEventFromEditor(event.id) }) { vm.eventEditorCompletion.value != token }
      "undo" -> sample({ vm.restoreDeletedEvent(event) }) { row(event.id) != null }
      "move" ->
        sample({ vm.moveEventToRange(event, event.startTime + 900_000, event.endTime + 900_000) }) {
          row(event.id)?.startTime == event.startTime + 900_000
        }
      "column" -> sample({ vm.moveEvent(event, "Done") }) { row(event.id)?.kanbanStatus == "Done" }
      else -> error("no such cell $cell")
    }.also { runBlocking { dao.deleteEventById(event.id) } }
  }

  private fun apply(i: Int): Double {
    val scope = CoroutineScope(Dispatchers.Default)
    try {
      scope.launch { vm.planGanttItems.collect {} }
      scope.launch { vm.planDependencies.collect {} }
      val token = vm.taskEditorCompletion.value
      val title = "To plan $i ${System.nanoTime()}"
      onMain { vm.savePlanItemFromEditor(vm.newPlanItemDraft().copy(title = title, effortMinutes = 30)) }
      until("the task") { vm.taskEditorCompletion.value != token }
      until("the task in the plan") { vm.planGanttItems.value.any { it.item.title == title } }
      onMain { vm.proposePlan(days = 14) }
      until("a proposal") { vm.autoPlan.value?.proposals?.isNotEmpty() == true }
      return sample({ vm.applyPlanProposal() }) { vm.autoPlan.value == null }
    } finally {
      scope.cancel()
    }
  }

  /**
   * The guarantee, on the real calendar provider: the calendar has been read, Notion has not
   * answered, and the person changes the time of one event and deletes another.
   */
  private fun race() {
    val resolver = ctx.contentResolver
    val account = "r3-bench"
    val calendars =
      CalendarContract.Calendars.CONTENT_URI.buildUpon()
        .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
        .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, account)
        .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
        .build()
    val calendar =
      ContentUris.parseId(
        resolver.insert(
          calendars,
          ContentValues().apply {
            put(CalendarContract.Calendars.ACCOUNT_NAME, account)
            put(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(CalendarContract.Calendars.NAME, account)
            put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, account)
            put(CalendarContract.Calendars.CALENDAR_COLOR, 0)
            put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, CalendarContract.Calendars.CAL_ACCESS_OWNER)
            put(CalendarContract.Calendars.OWNER_ACCOUNT, account)
            put(CalendarContract.Calendars.VISIBLE, 1)
            put(CalendarContract.Calendars.SYNC_EVENTS, 1)
          },
        )!!
      )
    fun insert(title: String, start: Long) =
      ContentUris.parseId(
        resolver.insert(
          CalendarContract.Events.CONTENT_URI,
          ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calendar)
            put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DTSTART, start)
            put(CalendarContract.Events.DTEND, start + 1_800_000L)
            put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
          },
        )!!
      )
    fun providerStart(id: Long): Long? =
      resolver.query(
        ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id),
        arrayOf(CalendarContract.Events.DTSTART, CalendarContract.Events.DELETED), null, null, null,
      )!!.use { c -> if (c.moveToFirst() && c.getInt(1) == 0) c.getLong(0) else null }

    try {
      repeat(n) { i ->
        val start = base + i * 7_200_000L
        val moved = insert("Move $i", start)
        val removed = insert("Remove $i", start)
        startSync()
        endSync()
        val stored = checkNotNull(row("device_$moved")) { "The calendar was not read" }
        checkNotNull(row("device_$removed"))

        startSync()
        val t = System.nanoTime()
        var token = vm.eventEditorCompletion.value
        val later = start + 3_600_000L
        onMain {
          vm.saveEventFromEditor(
            vm.draftFrom(stored).copy(startMs = later, endMs = later + 1_800_000L)
          )
        }
        until("the save") { vm.eventEditorCompletion.value != token }
        check(vm.eventEditorCompletion.value > 0)
        token = vm.eventEditorCompletion.value
        onMain { vm.deleteEventFromEditor("device_$removed") }
        until("the delete") { vm.eventEditorCompletion.value != token }
        check(vm.eventEditorCompletion.value > 0)
        val ms = (System.nanoTime() - t) / 1e6
        val during = vm.isSyncing.value
        endSync()
        val a = row("device_$moved")?.startTime == later && providerStart(moved) == later
        val b = row("device_$removed") == null && providerStart(removed) == null
        startSync()
        endSync()
        val c = row("device_$moved")?.startTime == later && row("device_$removed") == null
        out("RACE ms=%.1f editsDuringRead=$during kept=$a deleted=$b afterNextSync=$c".format(Locale.US, ms))
      }
    } finally {
      resolver.delete(ContentUris.withAppendedId(calendars, calendar), null, null)
    }
  }
}
