package com.example

import android.content.ContentUris
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.core.ScheduleAnalysis
import com.example.data.api.CalendarQuery
import com.example.data.api.DeviceCalendarSync
import com.example.data.repository.BriefingRepository
import com.example.legacy.LegacyDeviceCalendarSync
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Measurement only. "before" is origin/main's DeviceCalendarSync, copied whole. */
@RunWith(AndroidJUnit4::class)
class CalendarBench {
  private val inst = InstrumentationRegistry.getInstrumentation()
  private val ctx = inst.targetContext
  private val account = "dbench"

  private fun adapter(uri: Uri) =
    uri.buildUpon()
      .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
      .appendQueryParameter(Calendars.ACCOUNT_NAME, account)
      .appendQueryParameter(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
      .build()

  private inline fun ms(block: () -> Unit): Double {
    val t = System.nanoTime()
    block()
    return (System.nanoTime() - t) / 1e6
  }

  private fun report(name: String, samples: List<Double>, extra: String) {
    val s = samples.sorted()
    val median = (s[s.size / 2] + s[(s.size - 1) / 2]) / 2
    Log.i(
      "DBENCH",
      "RESULT|api${Build.VERSION.SDK_INT}|$name|median=%.2f|min=%.2f|max=%.2f|n=%d|%s"
        .format(Locale.US, median, s.first(), s.last(), s.size, extra),
    )
  }

  @Before
  fun permissions() {
    listOf("READ_CALENDAR", "WRITE_CALENDAR").forEach {
      inst.uiAutomation
        .executeShellCommand("pm grant ${ctx.packageName} android.permission.$it")
        .let { fd -> ParcelFileDescriptor.AutoCloseInputStream(fd).use { s -> s.readBytes() } }
    }
  }

  @Test
  fun calendarFetch() {
    val cr = ctx.contentResolver
    val now = System.currentTimeMillis()
    val windowStart = ScheduleAnalysis.startOfDayOffset(now, -7)
    val windowEnd = ScheduleAnalysis.startOfDayOffset(now, 30)
    val calUri =
      requireNotNull(
        cr.insert(
          adapter(Calendars.CONTENT_URI),
          ContentValues().apply {
            put(Calendars.ACCOUNT_NAME, account)
            put(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(Calendars.NAME, account)
            put(Calendars.CALENDAR_DISPLAY_NAME, account)
            put(Calendars.CALENDAR_COLOR, 0xff0000)
            put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER)
            put(Calendars.OWNER_ACCOUNT, account)
            put(Calendars.VISIBLE, 1)
            put(Calendars.SYNC_EVENTS, 1)
          },
        )
      )
    val calId = ContentUris.parseId(calUri)
    val rejecting = CalendarQuery { uri, projection, sortOrder ->
      val instances = uri.toString().startsWith(Instances.CONTENT_URI.toString())
      require(!instances || Instances.RRULE !in projection)
      cr.query(uri, projection, null, null, sortOrder)
    }
    val repo = BriefingRepository(ctx)
    var made = 0
    try {
      for (target in listOf(50, 200, 1_000)) {
        // Of every 20: 14 single, 4 weekly series, 1 with RDATE, 1 all-day.
        val rows =
          (made until target).map { i ->
            ContentValues().apply {
              put(Events.CALENDAR_ID, calId)
              put(Events.TITLE, "Meeting $i")
              put(Events.DESCRIPTION, "Agenda for meeting $i")
              put(Events._SYNC_ID, "sync-$i")
              put(Events.EVENT_TIMEZONE, "UTC")
              val start = windowStart + 86_400_000L + (i % 960) * 45L * 60_000L
              when {
                i % 5 == 0 -> {
                  put(Events.DTSTART, start)
                  put(Events.DURATION, "PT30M")
                  put(Events.RRULE, "FREQ=WEEKLY;COUNT=4")
                }
                i % 20 == 1 -> {
                  put(Events.DTSTART, start)
                  put(Events.DURATION, "PT30M")
                  put(Events.RDATE, "20270105T100000Z")
                }
                i % 20 == 2 -> {
                  val day = start - start % 86_400_000L
                  put(Events.ALL_DAY, 1)
                  put(Events.DTSTART, day)
                  put(Events.DTEND, day + 86_400_000L)
                }
                else -> {
                  put(Events.DTSTART, start)
                  put(Events.DTEND, start + 30 * 60_000L)
                }
              }
            }
          }
        cr.bulkInsert(adapter(Events.CONTENT_URI), rows.toTypedArray())
        // One moved occurrence for every 50 events added.
        val series =
          requireNotNull(
            cr.query(
              Events.CONTENT_URI,
              arrayOf(Events._SYNC_ID, Events.DTSTART),
              "${Events.CALENDAR_ID} = ? AND ${Events.RRULE} IS NOT NULL",
              arrayOf(calId.toString()),
              "${Events._ID} DESC",
            )
          ).use { c -> List(maxOf(1, (target - made) / 50)) { c.moveToNext(); c.getString(0) to c.getLong(1) } }
        series.forEach { (id, start) ->
          requireNotNull(
            cr.insert(
              adapter(Events.CONTENT_URI),
              ContentValues().apply {
                put(Events.ORIGINAL_INSTANCE_TIME, start)
                put(Events.CALENDAR_ID, calId)
                put(Events.TITLE, "Moved $id")
                put(Events.EVENT_TIMEZONE, "UTC")
                put(Events._SYNC_ID, "moved-$id")
                put(Events.ORIGINAL_SYNC_ID, id)
                put(Events.ORIGINAL_ALL_DAY, 0)
                put(Events.DTSTART, start + 600_000L)
                put(Events.DTEND, start + 2_400_000L)
              },
            )
          )
        }
        made = target

        val x = LegacyDeviceCalendarSync.fetchDeviceCalendars(ctx, windowStart, windowEnd)
        val y = DeviceCalendarSync.fetchDeviceCalendars(ctx, windowStart, windowEnd)
        assertNull(x.error)
        assertNull(y.error)
        assertEquals(x.events, y.events)
        assertEquals(
          x.events,
          DeviceCalendarSync.readInstances(rejecting, windowStart, windowEnd).events,
        )
        val before = mutableListOf<Double>()
        val after = mutableListOf<Double>()
        val fallback = mutableListOf<Double>()
        val sync = mutableListOf<Double>()
        repeat(14) { i ->
          val a = ms { LegacyDeviceCalendarSync.fetchDeviceCalendars(ctx, windowStart, windowEnd) }
          val b = ms { DeviceCalendarSync.fetchDeviceCalendars(ctx, windowStart, windowEnd) }
          val c = ms { DeviceCalendarSync.readInstances(rejecting, windowStart, windowEnd) }
          val d = ms { runBlocking { repo.refreshDeviceCalendar(windowStart, windowEnd) } }
          if (i > 1) {
            before += a
            after += b
            fallback += c
            sync += d
          }
        }
        val repeating = x.events.count { it.id.count { ch -> ch == '_' } == 2 }
        val extra =
          "instances=${x.events.size} distinct=${x.events.distinctBy { DeviceCalendarSync.providerEventId(it.id) }.size}" +
            " repeating=$repeating exceptions=${series.size}"
        report("calendar.before.$target", before, extra)
        report("calendar.after.$target", after, extra)
        report("calendar.fallback.$target", fallback, extra)
        report("sync.wholeRefreshAfter.$target", sync, extra)
      }
    } finally {
      cr.delete(adapter(calUri), null, null)
    }
  }
}
