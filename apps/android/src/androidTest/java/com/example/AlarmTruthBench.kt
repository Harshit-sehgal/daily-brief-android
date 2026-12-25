package com.example

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.CalendarContract
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.core.ScheduleAnalysis
import com.example.data.database.AppDatabase
import com.example.data.model.BriefingEvent
import com.example.data.model.EventSource
import com.example.data.prefs.SettingKeys
import com.example.data.repository.BriefingRepository
import com.example.receiver.AlarmScheduler
import com.example.receiver.OldAlarmScheduler
import com.example.receiver.ReminderRequest
import com.example.ui.viewmodel.BriefingViewModel
import com.example.ui.viewmodel.EventDraft
import java.util.Random
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Measurement only. The app is used at random through its own view model, and after every step
 * Android is asked which reminders it holds. What it should hold is worked out from the stored rows
 * by the rule on main, never from the scheduler.
 */
@RunWith(AndroidJUnit4::class)
class AlarmTruthBench {
  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context: Context get() = instrumentation.targetContext
  private val args = InstrumentationRegistry.getArguments()
  private val seed = (args.getString("seed") ?: "1").toLong()
  private val steps = (args.getString("steps") ?: "25").toInt()
  private val label = args.getString("label") ?: "?"
  private val repository by lazy { BriefingRepository(context) }
  private val dao by lazy { AppDatabase.getDatabase(context).eventDao() }

  private fun say(text: String) = Log.i("ALARMTRUTH", text)

  private fun shell(command: String): String =
    ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
      .use { it.readBytes().decodeToString() }

  /** When each reminder Android holds is due, with repeats kept. */
  private fun held(): List<Long> {
    val dump = shell("dumpsys alarm")
    val alarm = Regex("""Alarm\{(\S+) type 0 (?:when|origWhen) (\d+) [^}]*?${Regex.escape(context.packageName)}\}""")
    val found = LinkedHashMap<String, Long>()
    val all = alarm.findAll(dump).toList()
    all.forEachIndexed { index, match ->
      val until = minOf(match.range.last + 1_200, all.getOrNull(index + 1)?.range?.first ?: dump.length, dump.length)
      if ("EVENT_REMINDER" in dump.substring(match.range.last, until)) {
        found[match.groupValues[1]] = match.groupValues[2].toLong()
      }
    }
    return found.values.sorted()
  }

  private fun maintenanceAt(): Long? {
    val dump = shell("dumpsys alarm")
    val alarm = Regex("""Alarm\{(\S+) type 0 (?:when|origWhen) (\d+) [^}]*?${Regex.escape(context.packageName)}\}""")
    val all = alarm.findAll(dump).toList()
    return all.mapIndexedNotNull { index, match ->
      val until = minOf(match.range.last + 1_200, all.getOrNull(index + 1)?.range?.first ?: dump.length, dump.length)
      match.groupValues[2].toLong().takeIf { "REMINDER_MAINTENANCE" in dump.substring(match.range.last, until) }
    }.minOrNull()
  }

  private fun setting(key: String) = runBlocking { repository.readSetting(key) }

  private fun wanted(): List<Long> {
    if (setting(SettingKeys.REMINDERS_ENABLED) != "true") return emptyList()
    val now = System.currentTimeMillis()
    val lead = (setting(SettingKeys.REMINDER_LEAD_MINUTES)?.toIntOrNull() ?: 30) * 60_000L
    return runBlocking { dao.getEventsInRangeSync(now, ScheduleAnalysis.startOfDayOffset(now, 15)) }
      .filter { !it.isAllDay && it.startTime - lead > now }
      .map { it.startTime - lead }
      .sorted()
      .take(450)
  }

  /** Null once Android holds exactly the wanted reminders; otherwise what is wrong after [waitMs]. */
  private fun wrong(waitMs: Long): String? {
    val deadline = SystemClock.elapsedRealtime() + waitMs
    while (true) {
      val want = wanted()
      val have = held()
      // One that falls due while this looks is neither right nor wrong.
      val near = System.currentTimeMillis() + 5_000
      if (want.filter { it > near } == have.filter { it > near }) return null
      if (SystemClock.elapsedRealtime() > deadline) {
        val missing = want.toMutableList().also { m -> have.forEach { m.remove(it) } }
        val extra = have.toMutableList().also { m -> want.forEach { m.remove(it) } }
        // Past the limit a delete frees the last place; maintenance fills it long before it is due.
        if (want.size == 450 && extra.isEmpty() && missing == want.takeLast(missing.size)) {
          val maintenance = maintenanceAt()
          if (maintenance != null && maintenance < missing.first()) {
            say("TAIL|${missing.size} of the last places empty, maintenance ${(missing.first() - maintenance) / 60_000} min before the first of them")
            return null
          }
        }
        return "want=${want.size} have=${have.size} missing=${missing.take(5)} extra=${extra.take(5)}"
      }
      SystemClock.sleep(150)
    }
  }

  private fun prepare() {
    runBlocking {
      if (repository.readSetting(SettingKeys.REMINDERS_ENABLED) == null) {
        repository.writeSetting(SettingKeys.REMINDERS_ENABLED, "true")
        repository.writeSetting(SettingKeys.REMINDER_LEAD_MINUTES, "30")
      }
    }
  }

  @Test
  fun useTheAppAtRandom() {
    prepare()
    val random = Random(seed)
    val calendar = calendarId()
    val counts = sortedMapOf<String, Int>()
    var bad = 0
    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
      lateinit var viewModel: BriefingViewModel
      scenario.onActivity { viewModel = ViewModelProvider(it)[BriefingViewModel::class.java] }
      SystemClock.sleep(2_500)
      wrong(20_000)?.let { bad++; say("WRONG|$label|seed$seed|on opening|$it") }
      say("OPENED|$label|seed$seed|permission=${viewModel.reminderNotificationsAvailable.value}|held=${held().size}")

      fun run(block: () -> Unit) = instrumentation.runOnMainSync(block)
      fun rows() = runBlocking {
        val now = System.currentTimeMillis()
        dao.getEventsInRangeSync(now - 86_400_000L, now + 40 * 86_400_000L)
      }
      fun someStart(): Long =
        (System.currentTimeMillis() / 60_000L + 40 + random.nextInt(if (random.nextInt(4) == 0) 30 * 1_440 else 3 * 1_440)) * 60_000L
      fun mine() = rows().filter { it.source == EventSource.MANUAL }.ifEmpty { null }?.let { it[random.nextInt(it.size)] }

      for (step in 1..steps) {
        val kind = random.nextInt(14)
        val name =
          when (kind) {
            0, 1, 2 -> {
              val start = someStart()
              run { viewModel.saveEvent(EventDraft(title = "New $seed-$step", startMs = start, endMs = start + 1_800_000L)) }
              "add"
            }
            3, 4 -> mine()?.let { event ->
              val start = someStart()
              run { viewModel.saveEvent(EventDraft(id = event.id, title = event.title, startMs = start, endMs = start + 1_800_000L)) }
              "change time"
            } ?: "nothing"
            5 -> mine()?.let { event ->
              run { viewModel.saveEvent(EventDraft(id = event.id, title = "Renamed $step", startMs = event.startTime, endMs = event.endTime)) }
              "rename"
            } ?: "nothing"
            6 -> mine()?.let { event -> run { viewModel.deleteEventById(event.id) }; "delete" } ?: "nothing"
            7 -> mine()?.let { event -> run { viewModel.moveEventByDays(event, 1) }; "push a day" } ?: "nothing"
            8 -> { val lead = listOf(5, 10, 15, 30, 60)[random.nextInt(5)]; run { viewModel.setReminderLead(lead) }; "lead time" }
            9 -> { run { viewModel.setRemindersEnabled(false) }; SystemClock.sleep(300); wrong(15_000)?.let { bad++; say("WRONG|$label|seed$seed|$step switched off|$it") }; run { viewModel.setRemindersEnabled(true) }; "off and on" }
            10, 11, 12 -> {
              repeat(1 + random.nextInt(4)) { editCalendar(calendar, random, ::someStart) }
              run { viewModel.sync(announce = false) }
              "sync"
            }
            else -> {
              // Several at once, without waiting for one another.
              repeat(5) { k ->
                val start = someStart()
                run { viewModel.saveEvent(EventDraft(title = "Burst $seed-$step-$k", startMs = start, endMs = start + 1_800_000L)) }
              }
              mine()?.let { event -> run { viewModel.deleteEventById(event.id) } }
              "burst"
            }
          }
        counts[name] = (counts[name] ?: 0) + 1
        SystemClock.sleep(350)
        run { }
        wrong(20_000)?.let { bad++; say("WRONG|$label|seed$seed|step $step $name|$it") }
        if (step % 5 == 0) {
          // The rows must not move under the comparison: a sync may still be landing.
          var stored = wanted()
          var before = held()
          rebuild()
          var after = held()
          repeat(5) {
            val now = wanted()
            if (now.takeLast(400) == stored.takeLast(400)) return@repeat
            SystemClock.sleep(1_500)
            stored = wanted(); before = held(); rebuild(); after = held()
          }
          if (stored.size == 450 && before != after && before.toSet() == after.take(before.size).toSet()) before = after
          val soon = System.currentTimeMillis() + 10_000
          if (before.filter { it > soon } != after.filter { it > soon }) {
            bad++
            say("WRONG|$label|seed$seed|step $step differs from a full rebuild|before=${before.size} after=${after.size}")
          }
        }
      }
      // Does this check see a missing reminder at all?
      rows().firstOrNull { !it.isAllDay && it.startTime - System.currentTimeMillis() in 3_700_000L..14 * 86_400_000L }?.let { event ->
        runBlocking { OldAlarmScheduler.cancelEventReminders(context, listOf(event)) }
        say("CONTROL|$label|seed$seed|one taken away behind its back: ${if (wrong(1_000) == null) "NOT NOTICED" else "noticed"}")
        rebuild()
        say("CONTROL|$label|seed$seed|and a rebuild puts it back: ${wrong(5_000) ?: "yes"}")
      }
    }
    say("DONE|$label|seed$seed|steps=$steps|wrong=$bad|held=${held().size}|$counts")
  }

  private fun rebuild() = runBlocking {
    AlarmScheduler.replaceEventReminders(context, rebuild = true) {
      val now = System.currentTimeMillis()
      ReminderRequest(
        repository.eventsInRangeOnce(now, ScheduleAnalysis.startOfDayOffset(now, 15)),
        repository.readSetting(SettingKeys.REMINDER_LEAD_MINUTES)?.toIntOrNull() ?: 30,
        repository.readSetting(SettingKeys.REMINDERS_ENABLED) == "true",
      )
    }
  }

  /** Looks and touches nothing: does Android hold what the stored rows ask for? */
  @Test
  fun look() {
    val problem = wrong((args.getString("wait") ?: "45000").toLong())
    say("LOOK|$label|${problem ?: "right"}|held=${held().size}|zone=${java.util.TimeZone.getDefault().id}|now=${System.currentTimeMillis()}")
  }

  /** Many more events than Android allows alarms. */
  @Test
  fun fillPastTheLimit() {
    prepare()
    val base = (System.currentTimeMillis() / 60_000L + 90) * 60_000L
    runBlocking {
      dao.insertEvents((0 until 520).map {
        BriefingEvent("full_$it", "Full $it", base + it * 20 * 60_000L, base + it * 20 * 60_000L + 900_000L, EventSource.MANUAL, null, false, false)
      })
    }
  }

  // ---- Exact times --------------------------------------------------------

  /** Twelve reminders over the next minutes, reached by edits, on main's scheduler or the new one. */
  @Test
  fun armSoon() = runBlocking {
    prepare()
    val old = args.getString("scheduler") == "old"
    val first = (args.getString("first") ?: "75").toLong() * 1_000L
    val gap = (args.getString("gap") ?: "20").toLong() * 1_000L
    val count = (args.getString("count") ?: "12").toInt()
    val lead = 30 * 60_000L
    dao.getEventsInRangeSync(0, Long.MAX_VALUE).forEach { dao.deleteEventById(it.id) }
    val base = System.currentTimeMillis() + first + lead
    suspend fun pass(events: List<BriefingEvent>) =
      if (old) OldAlarmScheduler.replaceEventReminders(context, events, events, 30, true)
      else AlarmScheduler.replaceEventReminders(context, false) { ReminderRequest(events, 30, true) }
    var events =
      (0 until count).map {
        val s = base + it * gap
        BriefingEvent("soon_$it", "Soon $it", s, s + 900_000L, EventSource.MANUAL, null, false, false)
      }
    dao.insertEvents(events)
    pass(events)
    // Edits: one moved away and back, one renamed, one deleted, one added.
    pass(events.map { if (it.id == "soon_3") it.copy(startTime = it.startTime + 3_600_000L) else it })
    pass(events)
    events = events.map { if (it.id == "soon_4") it.copy(title = "Soon 4 renamed") else it } - events[5]
    dao.deleteEventById("soon_5")
    dao.insertEvents(events)
    pass(events)
    events.forEach { say("DUE|$label|${it.id}|${it.startTime - lead}|${it.title}") }
  }

  @Test fun clear() = runBlocking {
    dao.getEventsInRangeSync(0, Long.MAX_VALUE).forEach { dao.deleteEventById(it.id) }
    rebuild()
  }

  // ---- A calendar on the phone --------------------------------------------

  private fun asSyncAdapter(uri: android.net.Uri) =
    uri.buildUpon().appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
      .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, "bench")
      .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL).build()

  private fun calendarId(): Long {
    context.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, arrayOf("_id"), "account_name = 'bench'", null, null)
      ?.use { if (it.moveToFirst()) return it.getLong(0) }
    val values = ContentValues().apply {
      put(CalendarContract.Calendars.ACCOUNT_NAME, "bench")
      put(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
      put(CalendarContract.Calendars.NAME, "bench")
      put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, "bench")
      put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, CalendarContract.Calendars.CAL_ACCESS_OWNER)
      put(CalendarContract.Calendars.OWNER_ACCOUNT, "bench")
      put(CalendarContract.Calendars.VISIBLE, 1)
      put(CalendarContract.Calendars.SYNC_EVENTS, 1)
    }
    return ContentUris.parseId(requireNotNull(context.contentResolver.insert(asSyncAdapter(CalendarContract.Calendars.CONTENT_URI), values)))
  }

  private fun editCalendar(calendar: Long, random: Random, someStart: () -> Long) {
    val resolver = context.contentResolver
    val ids = mutableListOf<Long>()
    resolver.query(CalendarContract.Events.CONTENT_URI, arrayOf("_id"), "calendar_id = $calendar AND deleted = 0", null, null)
      ?.use { while (it.moveToNext()) ids += it.getLong(0) }
    val start = someStart()
    val values = ContentValues().apply {
      put(CalendarContract.Events.DTSTART, start)
      put(CalendarContract.Events.DTEND, start + 1_800_000L)
    }
    when (if (ids.isEmpty()) 0 else random.nextInt(4)) {
      0, 1 -> {
        values.put(CalendarContract.Events.CALENDAR_ID, calendar)
        values.put(CalendarContract.Events.TITLE, "Calendar ${random.nextInt(10_000)}")
        values.put(CalendarContract.Events.EVENT_TIMEZONE, "UTC")
        if (random.nextInt(5) == 0) {
          values.remove(CalendarContract.Events.DTEND)
          values.put(CalendarContract.Events.DURATION, "P1800S")
          values.put(CalendarContract.Events.RRULE, "FREQ=DAILY;COUNT=5")
        }
        resolver.insert(CalendarContract.Events.CONTENT_URI, values)
      }
      2 -> resolver.delete(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, ids[random.nextInt(ids.size)]), null, null)
      else -> {
        // Only a plain event can take a new DTEND.
        values.remove(CalendarContract.Events.DTEND)
        values.clear()
        values.put(CalendarContract.Events.TITLE, "Calendar renamed ${random.nextInt(10_000)}")
        resolver.update(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, ids[random.nextInt(ids.size)]), values, null, null)
      }
    }
  }
}
