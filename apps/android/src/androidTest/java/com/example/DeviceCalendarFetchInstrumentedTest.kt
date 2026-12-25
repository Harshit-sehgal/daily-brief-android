package com.example

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.provider.CalendarContract
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.data.api.CalendarFetch
import com.example.data.api.CalendarQuery
import com.example.data.api.DeviceCalendarSync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Reading the calendar must not ask the provider once per event, and must give the same answer
 * to "does this repeat" on a provider that cannot put recurrence in the instance row.
 */
@RunWith(AndroidJUnit4::class)
class DeviceCalendarFetchInstrumentedTest {

  /**
   * Stands in for a calendar provider. [rejects] and [omits] are the two ways a vendor's can
   * fall short of the platform's: refusing a column, or answering without it.
   */
  private class FakeProvider(
    private val rejects: Set<String> = emptySet(),
    private val omits: Set<String> = emptySet(),
    private val returnsNullWhenRejecting: Boolean = false,
    private val unreadable: Set<String> = emptySet(),
    private val eventsFail: Boolean = false,
  ) : CalendarQuery {
    var instanceQueries = 0
    var eventQueries = 0

    private val events =
      listOf(
        event(1, "One-off"),
        event(2, "Weekly", Instances.RRULE to "FREQ=WEEKLY"),
        event(3, "Extra dates", Instances.RDATE to "20261230T100000Z"),
        event(4, "Blank rule", Instances.RRULE to "", Instances.RDATE to " "),
        event(5, "Moved occurrence", Instances.ORIGINAL_ID to 2L),
      )
    private val instances = listOf(1L to 100L, 2L to 200L, 3L to 300L, 4L to 400L, 5L to 500L, 2L to 600L)

    private fun event(id: Long, title: String, vararg more: Pair<String, Any>) =
      mapOf<String, Any>(Instances.EVENT_ID to id, Instances.TITLE to title, *more)

    override fun query(uri: Uri, projection: Array<String>, sortOrder: String?): Cursor? {
      if (uri.toString().startsWith(Events.CONTENT_URI.toString())) {
        eventQueries++
        if (eventsFail) throw IllegalStateException("provider went away")
        val id = ContentUris.parseId(uri)
        return MatrixCursor(projection).apply {
          events.filter { it[Instances.EVENT_ID] == id }
            .forEach { row -> addRow(projection.map { row[it] }) }
        }
      }
      instanceQueries++
      if (projection.any { it in rejects }) {
        if (returnsNullWhenRejecting) return null
        throw IllegalArgumentException("Invalid column")
      }
      val columns = projection.filterNot { it in omits }.toTypedArray()
      val cursor =
        object : MatrixCursor(columns) {
          override fun getString(column: Int): String? {
            if (columns[column] in unreadable) throw IllegalStateException("Couldn't read column")
            return super.getString(column)
          }
        }
      instances.forEach { (id, begin) ->
        val row =
          events.single { it[Instances.EVENT_ID] == id } +
            mapOf(Instances.BEGIN to begin, Instances.END to begin + 50, Instances.ALL_DAY to 0)
        cursor.addRow(columns.map { row[it] })
      }
      return cursor
    }
  }

  private val recurrenceColumns = setOf(Instances.RRULE, Instances.RDATE)

  /** Only series keep the instance start in their id; that is what an edit or delete reads back. */
  private val expectedIds =
    listOf("device_1", "device_2_200", "device_3_300", "device_4", "device_5", "device_2_600")

  private fun read(provider: CalendarQuery): CalendarFetch =
    DeviceCalendarSync.readInstances(provider, 0L, 1_000L)

  private fun assertExpected(fetch: CalendarFetch) {
    assertNull(fetch.error)
    assertTrue(fetch.permissionGranted)
    assertEquals(expectedIds, fetch.events.map { it.id })
  }

  @Test
  fun recurrenceComesWithTheRowsInOneQuery() {
    val provider = FakeProvider()
    assertExpected(read(provider))
    assertEquals(1, provider.instanceQueries)
    assertEquals(0, provider.eventQueries)
  }

  @Test
  fun aProviderRejectingRecurrenceColumnsIsAskedPerEvent() {
    val provider = FakeProvider(rejects = recurrenceColumns)
    assertExpected(read(provider))
    assertEquals(2, provider.instanceQueries)
    assertEquals("once per distinct event", 5, provider.eventQueries)
  }

  @Test
  fun aProviderAnsweringNullToRecurrenceColumnsIsAskedPerEvent() {
    val provider = FakeProvider(rejects = recurrenceColumns, returnsNullWhenRejecting = true)
    assertExpected(read(provider))
    assertEquals(5, provider.eventQueries)
  }

  @Test
  fun aProviderOmittingEitherRecurrenceColumnIsAskedPerEvent() {
    for (omitted in listOf(recurrenceColumns, setOf(Instances.RRULE), setOf(Instances.RDATE))) {
      val provider = FakeProvider(omits = omitted)
      assertExpected(read(provider))
      assertEquals(5, provider.eventQueries)
    }
  }

  @Test
  fun aProviderRejectingOptionalColumnsStillGetsTheCoreProjection() {
    val provider = FakeProvider(rejects = recurrenceColumns + Instances.EVENT_LOCATION)
    assertExpected(read(provider))
    assertEquals(3, provider.instanceQueries)
    assertEquals(5, provider.eventQueries)
  }

  @Test
  fun anUnreadableRecurrenceColumnFallsBackInsteadOfLosingTheEntry() {
    val provider = FakeProvider(unreadable = setOf(Instances.RRULE))
    assertExpected(read(provider))
    assertEquals(5, provider.eventQueries)
  }

  @Test
  fun recurrenceThatCannotBeReadAnywhereCountsAsRepeating() {
    val fetch = read(FakeProvider(rejects = recurrenceColumns, eventsFail = true))
    assertNull(fetch.error)
    assertTrue(fetch.events.isNotEmpty())
    assertTrue(fetch.events.all { it.id == "device_${DeviceCalendarSync.providerEventId(it.id)}_${it.startTime}" })
  }

  @Test
  fun aProviderThatNeverAnswersIsReportedAndOneThatReturnsNothingIsNot() {
    val failing = read(CalendarQuery { _, _, _ -> throw SecurityException("no") })
    assertEquals("Couldn't read the device calendar", failing.error)
    assertTrue(failing.events.isEmpty())

    val absent = read(CalendarQuery { _, _, _ -> null })
    assertNull(absent.error)
    assertTrue(absent.events.isEmpty())
  }

  /**
   * The platform's own provider: the instance row and the Events row must agree, including for a
   * moved occurrence. Borrows the shell's calendar permission rather than granting it to the app,
   * which would outlive this test and change what every later journey opens on.
   */
  @Test
  fun thePlatformProviderGivesTheSameAnswerBothWays() {
    assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val resolver = instrumentation.targetContext.contentResolver
    instrumentation.uiAutomation.adoptShellPermissionIdentity(
      Manifest.permission.READ_CALENDAR,
      Manifest.permission.WRITE_CALENDAR,
    )
    var calendar: Uri? = null
    try {
      val account = "recurrence-test"
      val asSyncAdapter =
        CalendarContract.Calendars.CONTENT_URI.buildUpon()
          .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
          .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, account)
          .appendQueryParameter(
            CalendarContract.Calendars.ACCOUNT_TYPE,
            CalendarContract.ACCOUNT_TYPE_LOCAL,
          )
          .build()
      calendar =
        requireNotNull(
          resolver.insert(
            asSyncAdapter,
            ContentValues().apply {
              put(CalendarContract.Calendars.ACCOUNT_NAME, account)
              put(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
              put(CalendarContract.Calendars.NAME, account)
              put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, account)
              put(CalendarContract.Calendars.CALENDAR_COLOR, 0xff0000)
              put(
                CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
                CalendarContract.Calendars.CAL_ACCESS_OWNER,
              )
              put(CalendarContract.Calendars.OWNER_ACCOUNT, account)
              put(CalendarContract.Calendars.VISIBLE, 1)
              put(CalendarContract.Calendars.SYNC_EVENTS, 1)
            },
          )
        )
      val calendarId = ContentUris.parseId(calendar)
      val day = 86_400_000L
      val start = 1_800_000_000_000L
      fun insert(title: String, more: ContentValues.() -> Unit): Long =
        ContentUris.parseId(
          requireNotNull(
            resolver.insert(
              Events.CONTENT_URI,
              ContentValues().apply {
                put(Events.CALENDAR_ID, calendarId)
                put(Events.TITLE, title)
                put(Events.DTSTART, start)
                put(Events.EVENT_TIMEZONE, "UTC")
                more()
              },
            )
          )
        )
      val single = insert("single") { put(Events.DTEND, start + 1_800_000L) }
      val series =
        insert("series") {
          put(Events.DURATION, "PT30M")
          put(Events.RRULE, "FREQ=DAILY;COUNT=4")
        }
      val moved =
        ContentUris.parseId(
          requireNotNull(
            resolver.insert(
              ContentUris.withAppendedId(Events.CONTENT_EXCEPTION_URI, series),
              ContentValues().apply {
                put(Events.ORIGINAL_INSTANCE_TIME, start + day)
                put(Events.DTSTART, start + day + 3_600_000L)
                put(Events.TITLE, "moved")
              },
            )
          )
        )

      var eventQueries = 0
      val platform = CalendarQuery { uri, projection, sortOrder ->
        if (!uri.toString().startsWith(Instances.CONTENT_URI.toString())) eventQueries++
        resolver.query(uri, projection, null, null, sortOrder)
      }
      val withoutRecurrence = CalendarQuery { uri, projection, sortOrder ->
        val instances = uri.toString().startsWith(Instances.CONTENT_URI.toString())
        require(!instances || Instances.RRULE !in projection)
        platform.query(uri, projection, sortOrder)
      }
      val inRow = DeviceCalendarSync.readInstances(platform, start - day, start + 6 * day)
      assertEquals(0, eventQueries)
      val perEvent = DeviceCalendarSync.readInstances(withoutRecurrence, start - day, start + 6 * day)
      assertTrue(eventQueries > 0)

      assertEquals(perEvent, inRow)
      val ids = inRow.events.map { it.id }
      assertTrue("device_$single" in ids)
      assertTrue("device_$moved" in ids)
      assertEquals(3, ids.count { it.startsWith("device_${series}_") })
    } finally {
      calendar?.let {
        resolver.delete(
          it.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, "recurrence-test")
            .appendQueryParameter(
              CalendarContract.Calendars.ACCOUNT_TYPE,
              CalendarContract.ACCOUNT_TYPE_LOCAL,
            )
            .build(),
          null,
          null,
        )
      }
      instrumentation.uiAutomation.dropShellPermissionIdentity()
    }
  }
}
