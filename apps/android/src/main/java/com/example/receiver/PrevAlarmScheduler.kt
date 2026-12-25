package com.example.receiver

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.core.content.edit
import com.example.data.model.BriefingEvent
import com.example.data.plan.FocusSpec
import java.util.Calendar
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Alarm plumbing for the daily brief and per-event reminders.
 *
 * Everything here uses inexact, doze-friendly alarms — a schedule summary does
 * not justify the exact-alarm permission — and the daily brief re-arms itself
 * from the receiver so it keeps firing beyond the first day.
 *
 * Every entry point suspends and does its work off the main thread: laying down
 * a horizon of reminders is a ledger read, several binder calls per event and a
 * ledger write, which is far too much to run while the UI is drawing.
 */
object PrevAlarmScheduler {
  private const val TAG = "AlarmScheduler"
  private const val DAILY_BRIEF_REQUEST_CODE = 101
  private const val EVENT_REMINDER_REQUEST_CODE = 102
  private const val REMINDER_MAINTENANCE_REQUEST_CODE = 103
  private const val FOCUS_REQUEST_CODE = 104
  private const val REMINDER_LEDGER = "scheduled_event_reminders"
  private const val REMINDER_IDS = "event_ids"

  /** One reminder pass at a time: the view model and the receivers share a process. */
  private val reminderMutex = Mutex()

  /**
   * What this process has armed, or null when that is unknown. Never written to disk: a saved
   * claim would outlive the alarms it describes. Guarded by [reminderMutex].
   */
  private var armedReminders: Map<String, ArmedReminder>? = null
  private var lastRebuildElapsedMs = 0L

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
    eventId: String,
    title: String,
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
        putExtra(BriefingAndReminderReceiver.EXTRA_EVENT_TITLE, title)
        putExtra(BriefingAndReminderReceiver.EXTRA_EVENT_TIME, startLabel)
      }
    return PendingIntent.getBroadcast(context, EVENT_REMINDER_REQUEST_CODE, intent, flags)
  }

  /**
   * Makes the armed reminders match [events]: edited or deleted events never fire a stale
   * notification, and reminders that have not changed are left alone.
   *
   * Leaving one alone is only safe while Android still holds it. Android drops an app's alarms on
   * reboot, force-stop and app update, all of which also end the process, so what is armed is
   * remembered in memory only and the first call in a process arms everything. [rebuild] asks for
   * the same at any other time; every broadcast that restores or maintains alarms passes true.
   */
  suspend fun replaceEventReminders(
    context: Context,
    previous: List<BriefingEvent>,
    events: List<BriefingEvent>,
    leadMinutes: Int,
    enabled: Boolean,
    rebuild: Boolean,
  ) = withContext(Dispatchers.IO) {
    reminderMutex.withLock {
      val elapsed = SystemClock.elapsedRealtime()
      val expired = elapsed - lastRebuildElapsedMs >= EventReminderPolicy.MAX_TRUST_MS
      val known = armedReminders.takeUnless { rebuild || expired }
      // Set again only when this pass completes, so a failure part-way leads to a rebuild.
      armedReminders = null

      val manager = alarmManager(context) ?: return@withLock
      val now = System.currentTimeMillis()
      val wanted =
        if (enabled) {
          val clock = android.text.format.DateFormat.getTimeFormat(context)
          EventReminderPolicy.wanted(events, leadMinutes, now) { clock.format(Date(it)) }
        } else {
          emptyList()
        }
      // The durable ledger includes reminders that no longer have a database row,
      // so source deletions and disabling reminders cannot leave stale alarms live.
      val ledger = scheduledReminderIds(context)
      val possiblyArmed = if (known == null) ledger + previous.map { it.id } else ledger
      val changes = EventReminderPolicy.changes(wanted, known, possiblyArmed, now)

      changes.cancel.forEach { cancelEventReminder(manager, context, it) }
      if (enabled) scheduleReminderMaintenance(context) else cancelReminderMaintenance(context)

      // The ledger may name reminders that are not armed, never the reverse: new
      // ids are on disk before their alarms exist, so a crash cannot orphan one.
      val wantedIds = wanted.mapTo(HashSet()) { it.eventId }
      if (ledger != wantedIds) writeScheduledReminderIds(context, wantedIds)

      val armed = known.orEmpty().filterKeys { it in wantedIds }.toMutableMap()
      changes.arm.forEach { spec ->
        armed.remove(spec.eventId)
        try {
          // Cancel first even though setting would replace it: at the limit of
          // alarms per app Android refuses the replacement and keeps the old one.
          cancelEventReminder(manager, context, spec.eventId)
          val pendingIntent =
            reminderIntent(
              context,
              spec.eventId,
              spec.title,
              spec.timeLabel,
              PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ) ?: return@forEach
          setInexact(manager, spec.triggerAtMs, pendingIntent)
          armed[spec.eventId] = ArmedReminder(spec, now)
        } catch (e: Exception) {
          Log.e(TAG, "Could not schedule reminder for ${spec.title}", e)
        }
      }

      if (known == null) lastRebuildElapsedMs = elapsed
      armedReminders = armed
    }
  }

  suspend fun cancelEventReminders(context: Context, events: List<BriefingEvent>) =
    withContext(Dispatchers.IO) {
      if (events.isEmpty()) return@withContext
      reminderMutex.withLock {
        val manager = alarmManager(context) ?: return@withLock
        events.forEach { forgetAndCancelEventReminder(manager, context, it.id) }
      }
    }

  suspend fun cancelEventReminder(context: Context, eventId: String) =
    withContext(Dispatchers.IO) {
      reminderMutex.withLock {
        val manager = alarmManager(context) ?: return@withLock
        forgetAndCancelEventReminder(manager, context, eventId)
        writeScheduledReminderIds(context, scheduledReminderIds(context) - eventId)
      }
    }

  /** Forgets before cancelling: the other order could leave a cancelled reminder believed armed. */
  private fun forgetAndCancelEventReminder(
    manager: AlarmManager,
    context: Context,
    eventId: String,
  ) {
    armedReminders = armedReminders?.minus(eventId)
    cancelEventReminder(manager, context, eventId)
  }

  private fun cancelEventReminder(manager: AlarmManager, context: Context, eventId: String) {
    reminderIntent(
        context,
        eventId,
        "",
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

  /** Waits for the disk: an alarm outlives this process, so its ledger entry has to as well. */
  private fun writeScheduledReminderIds(context: Context, ids: Set<String>) {
    context
      .getSharedPreferences(REMINDER_LEDGER, Context.MODE_PRIVATE)
      .edit(commit = true) { putStringSet(REMINDER_IDS, ids.toSet()) }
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
}
