package com.example

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.data.model.BriefingEvent
import com.example.data.model.EventSource
import com.example.data.plan.FocusSpec
import com.example.receiver.AlarmScheduler
import com.example.receiver.BriefingAndReminderReceiver
import com.example.receiver.EventReminderPolicy
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Asks Android itself which alarms it holds, because the scheduler's own memory is what is on trial. */
@RunWith(AndroidJUnit4::class)
class EventReminderAlarmsInstrumentedTest {
  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context: Context
    get() = instrumentation.targetContext

  private val firstStart = System.currentTimeMillis() + 3 * 60 * 60_000L

  private fun events(count: Int) =
    (0 until count).map { index ->
      val start = firstStart + index * 30 * 60_000L
      BriefingEvent(
        id = "reminder-test-$index",
        title = "Reminder test $index",
        startTime = start,
        endTime = start + 30 * 60_000L,
        source = EventSource.MANUAL,
        description = null,
        isDeadline = false,
        isUrgent = false,
      )
    }

  private fun triggers(events: List<BriefingEvent>) =
    events.mapTo(sortedSetOf()) { it.startTime - LEAD_MINUTES * 60_000L }

  /** Trigger times of this app's wake-up alarms, limited to the ones these tests can have set. */
  private fun armedTriggers(): Set<Long> {
    val dump =
      ParcelFileDescriptor.AutoCloseInputStream(
          instrumentation.uiAutomation.executeShellCommand("dumpsys alarm")
        )
        .use { it.readBytes().decodeToString() }
    val alarm = Regex("""Alarm\{\S+ type 0 (?:when|origWhen) (\d+) .*?${Regex.escape(context.packageName)}\}""")
    val slots = (0 until SLOTS).mapTo(HashSet()) { firstStart + (it * 30L - LEAD_MINUTES) * 60_000L }
    return alarm.findAll(dump).map { it.groupValues[1].toLong() }.filterTo(sortedSetOf()) {
      it in slots || (it - 60_000L) in slots
    }
  }

  private fun replace(events: List<BriefingEvent>, rebuild: Boolean = false, enabled: Boolean = true) =
    runBlocking {
      AlarmScheduler.replaceEventReminders(context, events, events, LEAD_MINUTES, enabled, rebuild)
    }

  /** Takes an alarm away without the scheduler knowing. */
  private fun dropBehindTheSchedulersBack(eventId: String) {
    val intent =
      Intent(context, BriefingAndReminderReceiver::class.java).apply {
        action = BriefingAndReminderReceiver.ACTION_MEETING_REMINDER
        data = Uri.parse("dailybrief://event-reminder/$eventId")
      }
    val pending =
      PendingIntent.getBroadcast(
        context,
        REMINDER_REQUEST_CODE,
        intent,
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
      )
    checkNotNull(pending) { "No reminder is armed for $eventId" }
    (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pending)
    pending.cancel()
  }

  @Before
  @After
  fun clearReminders() {
    replace(events(SLOTS), rebuild = true, enabled = false)
  }

  @Test
  fun everyKindOfEditLeavesAndroidHoldingExactlyTheCurrentReminders() {
    val original = events(12)
    replace(original, rebuild = true)
    assertEquals(triggers(original), armedTriggers())

    val moved = original.toMutableList().also { it[3] = it[3].copy(startTime = it[3].startTime + 60_000L) }
    replace(moved)
    assertEquals(triggers(moved), armedTriggers())

    val fewer = moved.filterIndexed { index, _ -> index != 5 }
    replace(fewer)
    assertEquals(triggers(fewer), armedTriggers())

    val more = events(14)
    replace(more)
    assertEquals(triggers(more), armedTriggers())

    runBlocking { AlarmScheduler.cancelEventReminder(context, more[0].id) }
    assertEquals(triggers(more.drop(1)), armedTriggers())
    // The scheduler must remember that it cancelled that one, or it would never come back.
    replace(more)
    assertEquals(triggers(more), armedTriggers())

    runBlocking { AlarmScheduler.cancelEventReminders(context, more.take(2)) }
    replace(more)
    assertEquals(triggers(more), armedTriggers())

    replace(more, enabled = false)
    assertEquals(emptySet<Long>(), armedTriggers())
    replace(more)
    assertEquals(triggers(more), armedTriggers())
  }

  @Test
  fun aRebuildRestoresAnAlarmAndroidDropped() {
    val events = events(6)
    replace(events, rebuild = true)
    dropBehindTheSchedulersBack(events[2].id)
    assertEquals(triggers(events - events[2]), armedTriggers())

    replace(events, rebuild = true)
    assertEquals(triggers(events), armedTriggers())
  }

  @Test
  fun overlappingCallersLeaveOneConsistentSet() {
    val large = events(40)
    val small = events(20)
    runBlocking {
      List(8) { index ->
          async(kotlinx.coroutines.Dispatchers.Default) {
            val events = if (index % 2 == 0) large else small
            AlarmScheduler.replaceEventReminders(context, events, events, LEAD_MINUTES, true, index == 3)
          }
        }
        .awaitAll()
    }
    assertTrue(armedTriggers() in setOf(triggers(large), triggers(small)))
    replace(small)
    assertEquals(triggers(small), armedTriggers())
  }

  @Test
  fun moreRemindersThanAndroidAllowsKeepsTheNearestAndTheFocusTimer() {
    val events = events(SLOTS)
    replace(events, rebuild = true)
    val nearest = events.take(EventReminderPolicy.MAX_ARMED)
    assertEquals(triggers(nearest), armedTriggers())

    // An edit at the limit still lands.
    val moved = events.toMutableList().also { it[0] = it[0].copy(startTime = it[0].startTime + 60_000L) }
    replace(moved)
    assertEquals(triggers(moved.take(EventReminderPolicy.MAX_ARMED)), armedTriggers())

    val focusEnd = firstStart + 10 * 60_000L
    runBlocking {
      try {
        AlarmScheduler.scheduleFocus(context, FocusSpec("block", "item", "Focus", focusEnd))
        val dump =
          ParcelFileDescriptor.AutoCloseInputStream(
              instrumentation.uiAutomation.executeShellCommand("dumpsys alarm")
            )
            .use { it.readBytes().decodeToString() }
        assertTrue("The focus timer must still fit", focusEnd.toString() in dump)
      } finally {
        AlarmScheduler.cancelFocus(context)
      }
    }
  }

  private companion object {
    const val LEAD_MINUTES = 30
    const val SLOTS = 510
    const val REMINDER_REQUEST_CODE = 102
  }
}
