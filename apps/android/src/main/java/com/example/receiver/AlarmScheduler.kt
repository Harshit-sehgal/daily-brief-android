package com.example.receiver

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import com.example.data.model.BriefingEvent
import com.example.data.plan.FocusSpec
import java.util.Calendar
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Everything a reminder pass is derived from, read together. */
data class ReminderRequest(
  val events: List<BriefingEvent>,
  val leadMinutes: Int,
  val enabled: Boolean,
)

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
object AlarmScheduler {
  private const val TAG = "AlarmScheduler"
  private const val DAILY_BRIEF_REQUEST_CODE = 101
  private const val EVENT_REMINDER_REQUEST_CODE = 102
  private const val REMINDER_MAINTENANCE_REQUEST_CODE = 103
  private const val FOCUS_REQUEST_CODE = 104
  private const val REMINDER_LEDGER = "scheduled_event_reminders"
  private const val REMINDER_IDS = "event_ids"

  /** One reminder pass at a time: the view model and the receivers share a process. */
  private val reminderMutex = Mutex()

  /** Guarded by [reminderMutex]. */
  private val armedReminders = ArmedReminders()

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
  private fun scheduleReminderMaintenance(context: Context, wanted: List<ReminderSpec>) {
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
      setInexact(
        manager,
        EventReminderPolicy.maintenanceAt(target.timeInMillis, wanted),
        pendingIntent,
      )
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
   * Called first on every path that repairs alarms. Those paths go on to read the database and the
   * calendar, which can fail or be cut short: by then the old memory is already distrusted, so any
   * later pass is a rebuild, and tomorrow's maintenance is already armed.
   */
  suspend fun beginReminderRepair(context: Context) =
    withContext(Dispatchers.IO) {
      reminderMutex.withLock {
        armedReminders.distrust()
        scheduleReminderMaintenance(context, wanted = emptyList())
      }
    }

  /**
   * Makes the armed reminders match what [load] returns: edited or deleted events never fire a
   * stale notification, and reminders that have not changed are left alone.
   *
   * [load] runs inside the lock. If callers read first and queued afterwards, one holding an older
   * list could go last and undo a newer edit.
   *
   * Leaving a reminder alone is only safe while Android still holds it. Android drops an app's
   * alarms when it reboots or is force-stopped, which also ends the process and with it this
   * memory, so the first call in a process arms everything. [rebuild] asks for the same at any
   * other time; every broadcast that restores or maintains alarms passes true.
   */
  suspend fun replaceEventReminders(
    context: Context,
    rebuild: Boolean,
    load: suspend () -> ReminderRequest,
  ) = withContext(Dispatchers.IO) {
    reminderMutex.withLock {
      if (rebuild) armedReminders.distrust()
      val request = load()
      val manager = alarmManager(context) ?: return@withLock
      val now = System.currentTimeMillis()
      val wanted =
        if (request.enabled) {
          val clock = android.text.format.DateFormat.getTimeFormat(context)
          EventReminderPolicy.wanted(request.events, request.leadMinutes, now) {
            clock.format(Date(it))
          }
        } else {
          emptyList()
        }
      if (request.enabled) scheduleReminderMaintenance(context, wanted)
      else cancelReminderMaintenance(context)
      armedReminders.apply(
        AndroidReminderAlarms(manager, context),
        wanted,
        upcomingIds = request.events.mapTo(HashSet()) { it.id },
        nowMs = now,
        elapsedMs = SystemClock.elapsedRealtime(),
      )
    }
  }

  suspend fun cancelEventReminders(context: Context, events: List<BriefingEvent>) =
    withContext(Dispatchers.IO) {
      if (events.isEmpty()) return@withContext
      reminderMutex.withLock {
        val alarms = AndroidReminderAlarms(alarmManager(context) ?: return@withLock, context)
        events.forEach { armedReminders.cancel(alarms, it.id) }
      }
    }

  suspend fun cancelEventReminder(context: Context, eventId: String) =
    withContext(Dispatchers.IO) {
      reminderMutex.withLock {
        val alarms = AndroidReminderAlarms(alarmManager(context) ?: return@withLock, context)
        armedReminders.cancel(alarms, eventId)
        alarms.saveIds(alarms.savedIds() - eventId)
      }
    }

  private class AndroidReminderAlarms(
    private val manager: AlarmManager,
    private val context: Context,
  ) : ReminderAlarms {
    override fun savedIds() = scheduledReminderIds(context)

    override fun saveIds(ids: Set<String>) = writeScheduledReminderIds(context, ids)

    override fun set(spec: ReminderSpec) {
      val pendingIntent =
        reminderIntent(
          context,
          spec.eventId,
          spec.title,
          spec.timeLabel,
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
      setInexact(manager, spec.triggerAtMs, checkNotNull(pendingIntent))
    }

    override fun cancel(eventId: String) {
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

    override fun reportFailure(message: String, cause: Exception) {
      Log.e(TAG, message, cause)
    }
  }

  private fun scheduledReminderIds(context: Context): Set<String> =
    context
      .getSharedPreferences(REMINDER_LEDGER, Context.MODE_PRIVATE)
      .getStringSet(REMINDER_IDS, emptySet())
      ?.toSet()
      .orEmpty()

  /**
   * Waits for the disk: an alarm outlives this process, so its ledger entry has to as well. Uses
   * the platform editor because the ktx helper drops the answer.
   */
  @SuppressLint("ApplySharedPref", "UseKtx")
  private fun writeScheduledReminderIds(context: Context, ids: Set<String>): Boolean =
    context
      .getSharedPreferences(REMINDER_LEDGER, Context.MODE_PRIVATE)
      .edit()
      .putStringSet(REMINDER_IDS, ids.toSet())
      .commit()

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
