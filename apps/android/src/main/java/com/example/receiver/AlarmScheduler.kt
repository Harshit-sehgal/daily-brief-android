package com.example.receiver

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.edit
import com.example.data.model.BriefingEvent
import com.example.data.plan.FocusSpec
import java.util.Calendar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Alarm plumbing for the daily brief and per-event reminders.
 *
 * Everything here uses inexact, doze-friendly alarms — a schedule summary does
 * not justify the exact-alarm permission — and the daily brief re-arms itself
 * from the receiver so it keeps firing beyond the first day.
 *
 * Every entry point suspends and does its work off the main thread: laying down
 * a horizon of reminders is a ledger read, one binder call per event and a
 * ledger write, which is far too much to run while the UI is drawing.
 */
object AlarmScheduler {
  private const val TAG = "AlarmScheduler"
  private const val DAILY_BRIEF_REQUEST_CODE = 101
  private const val EVENT_REMINDER_REQUEST_CODE = 102
  private const val REMINDER_MAINTENANCE_REQUEST_CODE = 103
  private const val FOCUS_REQUEST_CODE = 104
  private const val REMINDER_LEDGER = "scheduled_event_reminders"
  private const val REMINDER_IDS = "event_ids"

  private fun alarmManager(context: Context) =
    context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

  private fun dailyBriefIntent(context: Context, flags: Int): PendingIntent? {
    val intent =
      Intent(context, BriefingAndReminderReceiver::class.java).apply {
        action = BriefingAndReminderReceiver.ACTION_DAILY_BRIEF
      }
    return PendingIntent.getBroadcast(context, DAILY_BRIEF_REQUEST_CODE, intent, flags)
  }

  /** Arms the next occurrence of the daily brief. Called again after each fire. */
  suspend fun scheduleDailyBrief(context: Context, hour: Int, minute: Int) =
    withContext(Dispatchers.IO) {
      val manager = alarmManager(context) ?: return@withContext
      val pendingIntent =
        dailyBriefIntent(context, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
          ?: return@withContext

      val target =
        Calendar.getInstance().apply {
          timeInMillis = System.currentTimeMillis()
          set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
          set(Calendar.MINUTE, minute.coerceIn(0, 59))
          set(Calendar.SECOND, 0)
          set(Calendar.MILLISECOND, 0)
          if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
        }

      try {
        setInexact(manager, target.timeInMillis, pendingIntent)
        Log.d(TAG, "Daily brief armed for ${target.time}")
      } catch (e: Exception) {
        Log.e(TAG, "Could not schedule the daily brief", e)
      }
    }

  suspend fun cancelDailyBrief(context: Context) =
    withContext(Dispatchers.IO) {
      val manager = alarmManager(context) ?: return@withContext
      dailyBriefIntent(context, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)?.let {
        manager.cancel(it)
        it.cancel()
      }
    }

  private fun reminderMaintenanceIntent(context: Context, flags: Int): PendingIntent? =
    PendingIntent.getBroadcast(
      context,
      REMINDER_MAINTENANCE_REQUEST_CODE,
      Intent(context, BriefingAndReminderReceiver::class.java).apply {
        action = BriefingAndReminderReceiver.ACTION_REMINDER_MAINTENANCE
      },
      flags,
    )

  /** Rolls the bounded reminder horizon forward even when the app stays closed. */
  private fun scheduleReminderMaintenance(context: Context) {
    val manager = alarmManager(context) ?: return
    val pendingIntent =
      reminderMaintenanceIntent(
        context,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      ) ?: return
    val target =
      Calendar.getInstance().apply {
        timeInMillis = System.currentTimeMillis()
        set(Calendar.HOUR_OF_DAY, 3)
        set(Calendar.MINUTE, 15)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
        if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
      }
    try {
      setInexact(manager, target.timeInMillis, pendingIntent)
    } catch (e: Exception) {
      Log.e(TAG, "Could not schedule reminder maintenance", e)
    }
  }

  private fun cancelReminderMaintenance(context: Context) {
    val manager = alarmManager(context) ?: return
    reminderMaintenanceIntent(
        context,
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
      )
      ?.let {
        manager.cancel(it)
        it.cancel()
      }
  }

  private fun reminderIntent(
    context: Context,
    event: BriefingEvent?,
    eventId: String,
    startLabel: String,
    flags: Int,
  ): PendingIntent? {
    val intent =
      Intent(context, BriefingAndReminderReceiver::class.java).apply {
        action = BriefingAndReminderReceiver.ACTION_MEETING_REMINDER
        // PendingIntent identity ignores extras. A stable, unique data URI keeps
        // reminders for hash-colliding event IDs from replacing each other.
        data =
          Uri.Builder()
            .scheme("dailybrief")
            .authority("event-reminder")
            .appendPath(eventId)
            .build()
        putExtra(BriefingAndReminderReceiver.EXTRA_EVENT_ID, eventId)
        putExtra(BriefingAndReminderReceiver.EXTRA_EVENT_TITLE, event?.title.orEmpty())
        putExtra(BriefingAndReminderReceiver.EXTRA_EVENT_TIME, startLabel)
      }
    return PendingIntent.getBroadcast(context, EVENT_REMINDER_REQUEST_CODE, intent, flags)
  }

  /**
   * Replaces every reminder with one derived from [events]. Cancelling first
   * means edited or deleted events never fire a stale notification.
   */
  suspend fun replaceEventReminders(
    context: Context,
    previous: List<BriefingEvent>,
    events: List<BriefingEvent>,
    leadMinutes: Int,
    enabled: Boolean,
  ) = withContext(Dispatchers.IO) {
    // The durable ledger includes reminders that no longer have a database row,
    // so source deletions and disabling reminders cannot leave stale alarms live.
    val idsToCancel = scheduledReminderIds(context) + previous.map { it.id }
    idsToCancel.forEach { cancelEventReminder(context, it, updateLedger = false) }
    writeScheduledReminderIds(context, emptySet())
    if (!enabled) {
      cancelReminderMaintenance(context)
      return@withContext
    }
    scheduleReminderMaintenance(context)

    val manager = alarmManager(context) ?: return@withContext
    val now = System.currentTimeMillis()
    val leadMs = leadMinutes.coerceIn(0, 24 * 60) * 60_000L
    val scheduled = mutableSetOf<String>()

    events.filterNot { it.isAllDay }.forEach { event ->
      val triggerAt = event.startTime - leadMs
      if (triggerAt <= now) return@forEach
      val pendingIntent =
        reminderIntent(
          context,
          event,
          event.id,
          formatClock(context, event.startTime),
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        ) ?: return@forEach
      try {
        setInexact(manager, triggerAt, pendingIntent)
        scheduled += event.id
      } catch (e: Exception) {
        Log.e(TAG, "Could not schedule reminder for ${event.title}", e)
      }
    }
    writeScheduledReminderIds(context, scheduled)
  }

  /** Measurement prototype: touch only reminders whose trigger or text changed. */
  suspend fun protoDiffEventReminders(
    context: Context,
    events: List<BriefingEvent>,
    leadMinutes: Int,
  ) = withContext(Dispatchers.IO) {
    val prefs = context.getSharedPreferences("proto_reminder_ledger", Context.MODE_PRIVATE)
    val manager = alarmManager(context) ?: return@withContext
    val now = System.currentTimeMillis()
    val leadMs = leadMinutes.coerceIn(0, 24 * 60) * 60_000L
    @Suppress("UNCHECKED_CAST") val armed = prefs.all as Map<String, String>
    val wanted =
      events
        .filter { !it.isAllDay && it.startTime - leadMs > now }
        .associateBy({ it.id }, { it to "${it.startTime - leadMs}|${it.title}" })
    (armed.keys - wanted.keys).forEach { cancelEventReminder(manager, context, it) }
    wanted.forEach { (id, value) ->
      val (event, key) = value
      if (armed[id] == key) return@forEach
      val intent =
        reminderIntent(
          context,
          event,
          id,
          formatClock(context, event.startTime),
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        ) ?: return@forEach
      setInexact(manager, event.startTime - leadMs, intent)
    }
    prefs.edit {
      (armed.keys - wanted.keys).forEach(::remove)
      wanted.forEach { (id, value) -> if (armed[id] != value.second) putString(id, value.second) }
    }
  }

  suspend fun cancelEventReminders(context: Context, events: List<BriefingEvent>) =
    withContext(Dispatchers.IO) {
      val manager = alarmManager(context) ?: return@withContext
      events.forEach { cancelEventReminder(manager, context, it.id) }
    }

  suspend fun cancelEventReminder(context: Context, eventId: String) =
    withContext(Dispatchers.IO) { cancelEventReminder(context, eventId, updateLedger = true) }

  private fun cancelEventReminder(context: Context, eventId: String, updateLedger: Boolean) {
    alarmManager(context)?.let { cancelEventReminder(it, context, eventId) }
    if (updateLedger) {
      writeScheduledReminderIds(context, scheduledReminderIds(context) - eventId)
    }
  }

  private fun cancelEventReminder(manager: AlarmManager, context: Context, eventId: String) {
    reminderIntent(
        context,
        null,
        eventId,
        "",
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
      )
      ?.let {
        manager.cancel(it)
        it.cancel()
      }
  }

  private fun scheduledReminderIds(context: Context): Set<String> =
    context
      .getSharedPreferences(REMINDER_LEDGER, Context.MODE_PRIVATE)
      .getStringSet(REMINDER_IDS, emptySet())
      ?.toSet()
      .orEmpty()

  private fun writeScheduledReminderIds(context: Context, ids: Set<String>) {
    context
      .getSharedPreferences(REMINDER_LEDGER, Context.MODE_PRIVATE)
      .edit { putStringSet(REMINDER_IDS, ids.toSet()) }
  }

  /** One focus session at a time: starting one replaces any that is armed. */
  suspend fun scheduleFocus(
    context: Context,
    spec: FocusSpec,
  ) = withContext(Dispatchers.IO) {
    cancelFocus(context)
    val manager = alarmManager(context) ?: return@withContext
    val pendingIntent =
      focusIntent(
        context,
        spec,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      ) ?: return@withContext
    try {
      setInexact(manager, spec.endAtMs, pendingIntent)
      Log.d(TAG, "Focus armed for ${spec.title} until ${spec.endAtMs}")
    } catch (e: Exception) {
      Log.e(TAG, "Could not schedule the focus timer", e)
    }
  }

  suspend fun cancelFocus(context: Context) = withContext(Dispatchers.IO) {
    val manager = alarmManager(context) ?: return@withContext
    focusIntent(
        context,
        FocusSpec(blockId = "", itemId = "", title = "", endAtMs = 0),
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
      )
      ?.let {
        manager.cancel(it)
        it.cancel()
      }
  }

  private fun focusIntent(context: Context, spec: FocusSpec, flags: Int): PendingIntent? {
    val intent =
      Intent(context, BriefingAndReminderReceiver::class.java).apply {
        action = BriefingAndReminderReceiver.ACTION_FOCUS_FINISHED
        putExtra(BriefingAndReminderReceiver.EXTRA_FOCUS_BLOCK_ID, spec.blockId)
        putExtra(BriefingAndReminderReceiver.EXTRA_FOCUS_ITEM_ID, spec.itemId)
        putExtra(BriefingAndReminderReceiver.EXTRA_FOCUS_TITLE, spec.title)
      }
    return PendingIntent.getBroadcast(context, FOCUS_REQUEST_CODE, intent, flags)
  }

  /** Doze-friendly and, unlike setExact*, needs no special permission. */
  private fun setInexact(manager: AlarmManager, triggerAtMs: Long, pendingIntent: PendingIntent) {
    manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
  }

  /** Formatted with the user's own 12/24-hour preference. */
  private fun formatClock(context: Context, timeMs: Long): String =
    android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(timeMs))
}
