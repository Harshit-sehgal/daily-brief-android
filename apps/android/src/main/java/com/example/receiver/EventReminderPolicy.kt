package com.example.receiver

import com.example.data.model.BriefingEvent

/**
 * One reminder as Android would hold it: when it fires and every word it shows. Two equal specs are
 * the same alarm, so anything added to the notification has to be added here too.
 */
data class ReminderSpec(
  val eventId: String,
  val title: String,
  val timeLabel: String,
  val triggerAtMs: Long,
)

/** A reminder this process handed to Android, and when it did. */
data class ArmedReminder(val spec: ReminderSpec, val armedAtMs: Long)

/** Ids to cancel, then reminders to arm, nearest first. */
data class ReminderChanges(val cancel: Set<String>, val arm: List<ReminderSpec>)

/**
 * Decides which reminders have to be touched. Every one touched costs several binder calls, and on
 * old Android the cost of each grows with the number already armed.
 *
 * Pure on purpose: a reminder wrongly left alone is a reminder that never fires, so the rule for
 * leaving one alone has to be testable without a device.
 */
object EventReminderPolicy {
  /**
   * Android refuses an app's 501st alarm, even one that would replace another. Stopping short keeps
   * room for the daily brief, the nightly maintenance and a focus timer; the reminders left out are
   * the furthest away, and maintenance arms them as they come nearer.
   */
  const val MAX_ARMED = 450

  /** How many of the nearest reminders are replaced in place, never taken off first. */
  const val NEAREST_KEPT_ARMED = 20

  /** How long armed reminders are believed without laying them all down again. */
  const val MAX_TRUST_MS = 24 * 60 * 60_000L

  /** The timed events whose reminder is still ahead, nearest first, at most [MAX_ARMED]. */
  fun wanted(
    events: List<BriefingEvent>,
    leadMinutes: Int,
    nowMs: Long,
    timeLabel: (Long) -> String,
  ): List<ReminderSpec> {
    val leadMs = leadMinutes.coerceIn(0, 24 * 60) * 60_000L
    return events
      .filter { !it.isAllDay && it.startTime - leadMs > nowMs }
      .sortedBy { it.startTime }
      .take(MAX_ARMED)
      .map { ReminderSpec(it.id, it.title, timeLabel(it.startTime), it.startTime - leadMs) }
  }

  /**
   * When the next maintenance pass runs. With every place taken, reminders are waiting for one, so
   * it runs once half have fired, however crowded the day is, instead of waiting for the night.
   */
  fun maintenanceAt(nightlyMs: Long, wanted: List<ReminderSpec>): Long =
    if (wanted.size < MAX_ARMED) nightlyMs else minOf(nightlyMs, wanted[MAX_ARMED / 2].triggerAtMs)

  /**
   * [armed] is what is known to be armed, or null when nothing can be assumed, in which case every
   * wanted reminder is armed afresh. [possiblyArmed] may name more reminders than really exist: a
   * needless cancel is harmless, an alarm nobody remembers is not.
   */
  fun changes(
    wanted: List<ReminderSpec>,
    armed: Map<String, ArmedReminder>?,
    possiblyArmed: Set<String>,
    nowMs: Long,
  ): ReminderChanges {
    val wantedIds = wanted.mapTo(HashSet()) { it.eventId }
    return ReminderChanges(
      cancel = (possiblyArmed + armed?.keys.orEmpty()).filterTo(LinkedHashSet()) { it !in wantedIds },
      arm = wanted.filter { needsArming(it, armed?.get(it.eventId), nowMs) },
    )
  }

  /**
   * An unchanged reminder is still armed again once a quarter of its wait has passed. Up to Android
   * 11 an inexact alarm may be delivered late by three quarters of the wait it was *armed* with, so
   * one armed a week ago and never refreshed could arrive after its event.
   */
  private fun needsArming(spec: ReminderSpec, armed: ArmedReminder?, nowMs: Long): Boolean {
    if (armed == null || armed.spec != spec) return true
    val waited = nowMs - armed.armedAtMs
    return waited < 0 || waited * 4 >= spec.triggerAtMs - armed.armedAtMs
  }
}
