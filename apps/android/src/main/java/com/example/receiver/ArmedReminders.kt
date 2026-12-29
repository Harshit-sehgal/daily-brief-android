package com.example.receiver

/** What a reminder pass needs from Android. Any call may throw. */
interface ReminderAlarms {
  /** Every id that may be armed, as last saved. */
  fun savedIds(): Set<String>

  /** Waits for the disk. False when it refused the write. */
  fun saveIds(ids: Set<String>): Boolean

  /** Arms [spec], replacing in one step whatever is held for the same event. */
  fun set(spec: ReminderSpec)

  fun cancel(eventId: String)

  fun reportFailure(message: String, cause: Exception)
}

/**
 * Remembers which reminders this process has armed, and brings Android in line with the wanted ones.
 *
 * The memory is never written to disk: a saved claim would outlive the alarms it describes. It is
 * empty whenever a pass did not finish, so the next pass arms everything. Not thread-safe;
 * AlarmScheduler holds its lock around every call.
 */
class ArmedReminders {
  /** Null when nothing can be assumed. */
  private var armed: Map<String, ArmedReminder>? = null
  private var lastRebuildElapsedMs = 0L

  /** SharedPreferences keeps a refused write in memory, so reading it back cannot reveal one. */
  private var saveRefused = false

  fun distrust() {
    armed = null
  }

  /** Forgets before cancelling: the other order could leave a cancelled reminder believed armed. */
  fun cancel(alarms: ReminderAlarms, eventId: String) {
    armed = armed?.minus(eventId)
    alarms.cancel(eventId)
  }

  /**
   * Makes the armed reminders match [wanted], nearest first. [upcomingIds] are events that could
   * have a reminder the saved ids do not name.
   */
  fun apply(
    alarms: ReminderAlarms,
    wanted: List<ReminderSpec>,
    upcomingIds: Set<String>,
    nowMs: Long,
    elapsedMs: Long,
  ) {
    val known =
      armed.takeUnless { elapsedMs - lastRebuildElapsedMs >= EventReminderPolicy.MAX_TRUST_MS }
    // Set again only when this pass completes, so a failure part-way leads to a rebuild.
    armed = null

    // The saved ids include reminders that no longer have a database row, so source deletions and
    // disabling reminders cannot leave stale alarms live.
    val saved = alarms.savedIds()
    val possiblyArmed = if (known == null) saved + upcomingIds else saved
    val changes = EventReminderPolicy.changes(wanted, known, possiblyArmed, nowMs)

    val stuck = changes.cancel.filterNot { cancelled(alarms, it) }

    // The saved ids may name reminders that are not armed, never the reverse: new ids are on disk
    // before their alarms exist, so a crash cannot orphan one.
    val wantedIds = wanted.mapTo(HashSet()) { it.eventId }
    val toSave = wantedIds + stuck
    if (saveRefused || saved != toSave) saveRefused = !alarms.saveIds(toSave)

    // Old Android re-sorts every alarm the app holds each time it removes one, and replacing is
    // removing. Taking a large batch off first halves that work. The nearest stay armed throughout,
    // so if the process dies here only reminders the nightly pass will restore are missing.
    changes.arm.drop(EventReminderPolicy.NEAREST_KEPT_ARMED).forEach {
      if (it.eventId in possiblyArmed) cancelled(alarms, it.eventId)
    }

    val next = known.orEmpty().filterKeys { it in wantedIds }.toMutableMap()
    changes.arm.forEach { spec ->
      next.remove(spec.eventId)
      if (set(alarms, spec)) next[spec.eventId] = ArmedReminder(spec, nowMs)
    }

    if (known == null) lastRebuildElapsedMs = elapsedMs
    armed = next
  }

  /** One alarm that cannot be cancelled must not keep the others from being armed. */
  private fun cancelled(alarms: ReminderAlarms, eventId: String): Boolean =
    try {
      alarms.cancel(eventId)
      true
    } catch (e: Exception) {
      alarms.reportFailure("Could not cancel a reminder", e)
      false
    }

  /**
   * At the limit of alarms per app Android refuses even a replacement and keeps the old alarm, so a
   * refusal is answered by cancelling, which makes the room, and trying once more.
   */
  private fun set(alarms: ReminderAlarms, spec: ReminderSpec): Boolean {
    try {
      alarms.set(spec)
      return true
    } catch (e: Exception) {
      alarms.reportFailure("Retrying a refused reminder", e)
    }
    if (!cancelled(alarms, spec.eventId)) return false
    return try {
      alarms.set(spec)
      true
    } catch (e: Exception) {
      alarms.reportFailure("Could not schedule a reminder", e)
      false
    }
  }
}
