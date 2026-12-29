package com.example.receiver

import com.example.data.model.BriefingEvent
import com.example.data.model.EventSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EventReminderPolicyTest {
  private val now = 1_800_000_000_000L
  private val minute = 60_000L
  private val hour = 60 * minute

  private fun event(id: String, startsIn: Long, title: String = "Event $id", allDay: Boolean = false) =
    BriefingEvent(
      id = id,
      title = title,
      startTime = now + startsIn,
      endTime = now + startsIn + hour,
      source = EventSource.MANUAL,
      description = null,
      isDeadline = false,
      isUrgent = false,
      isAllDay = allDay,
    )

  private fun wanted(events: List<BriefingEvent>, lead: Int = 30, at: Long = now, clock: String = "24h") =
    EventReminderPolicy.wanted(events, lead, at) { "$clock $it" }

  private fun armed(specs: List<ReminderSpec>, at: Long = now) =
    specs.associate { it.eventId to ArmedReminder(it, at) }

  private fun changes(
    wanted: List<ReminderSpec>,
    armed: Map<String, ArmedReminder>?,
    ledger: Set<String> = armed?.keys.orEmpty(),
    at: Long = now,
  ) = EventReminderPolicy.changes(wanted, armed, ledger, at)

  @Test
  fun onlyTimedEventsWhoseReminderIsStillAheadAreWantedNearestFirst() {
    val events =
      listOf(
        event("later", 5 * hour),
        event("all-day", 6 * hour, allDay = true),
        event("exactly-now", 30 * minute),
        event("missed", 10 * minute),
        event("soon", 31 * minute),
      )
    val specs = wanted(events)
    assertEquals(listOf("soon", "later"), specs.map { it.eventId })
    assertEquals(now + minute, specs.first().triggerAtMs)
  }

  @Test
  fun leadTimeIsClampedToOneDay() {
    assertEquals(now + hour, wanted(listOf(event("a", 25 * hour)), lead = 99_999).single().triggerAtMs)
    assertEquals(now + hour, wanted(listOf(event("a", hour)), lead = -5).single().triggerAtMs)
  }

  @Test
  fun aFullCalendarKeepsTheNearestAndLeavesRoomForOtherAlarms() {
    val events = (1..600).map { event("e$it", it * hour) }.shuffled(java.util.Random(7))
    val specs = wanted(events)
    assertEquals((1..EventReminderPolicy.MAX_ARMED).map { "e$it" }, specs.map { it.eventId })
    assertTrue(EventReminderPolicy.MAX_ARMED + 3 < 500)
  }

  @Test
  fun nothingChangedMeansNothingTouched() {
    val specs = wanted((1..400).map { event("e$it", it * hour) })
    assertEquals(ReminderChanges(emptySet(), emptyList()), changes(specs, armed(specs)))
  }

  @Test
  fun oneEditTouchesOneReminder() {
    val events = (1..400).map { event("e$it", it * hour) }
    val before = armed(wanted(events))
    val moved = events.map { if (it.id == "e7") it.copy(startTime = it.startTime + minute) else it }
    val renamed = events.map { if (it.id == "e8") it.copy(title = "Renamed") else it }
    assertEquals(listOf("e7"), changes(wanted(moved), before).arm.map { it.eventId })
    assertEquals(listOf("e8"), changes(wanted(renamed), before).arm.map { it.eventId })
    assertTrue(changes(wanted(moved), before).cancel.isEmpty())
  }

  @Test
  fun aNewClockFormatZoneOrLeadTimeTouchesEverything() {
    val events = (1..20).map { event("e$it", it * hour + hour) }
    val before = armed(wanted(events))
    assertEquals(20, changes(wanted(events, clock = "12h"), before).arm.size)
    assertEquals(20, changes(wanted(events, lead = 10), before).arm.size)
  }

  @Test
  fun deletedPassedAndAllDayEventsAreCancelled() {
    val events = listOf(event("deleted", hour), event("passed", hour), event("turned", 9 * hour))
    val before = armed(wanted(events))
    val after = listOf(events[1].copy(startTime = now), events[2].copy(isAllDay = true))
    val result = changes(wanted(after), before)
    assertEquals(setOf("deleted", "passed", "turned"), result.cancel)
    assertTrue(result.arm.isEmpty())
  }

  @Test
  fun unknownStateArmsEverythingAndCancelsWhateverTheLedgerRemembers() {
    val specs = wanted((1..5).map { event("e$it", it * hour) })
    val result = changes(specs, armed = null, ledger = setOf("e1", "e2", "gone"))
    assertEquals(specs, result.arm)
    assertEquals(setOf("gone"), result.cancel)
  }

  @Test
  fun aReminderThatFailedToArmIsTriedAgain() {
    val specs = wanted((1..3).map { event("e$it", it * hour) })
    val result = changes(specs, armed(specs) - "e2", ledger = setOf("e1", "e2", "e3"))
    assertEquals(listOf("e2"), result.arm.map { it.eventId })
  }

  @Test
  fun anUnchangedReminderIsRefreshedOnceAQuarterOfItsWaitHasPassed() {
    val spec = wanted(listOf(event("a", 8 * hour)), lead = 0)
    val before = armed(spec)
    assertTrue(changes(spec, before, at = now + 2 * hour - 1).arm.isEmpty())
    assertEquals(spec, changes(spec, before, at = now + 2 * hour).arm)
  }

  @Test
  fun refreshingStaysRareOnAFullCalendar() {
    // 400 reminders spread over the 15-day horizon, looked at an hour after they were armed.
    val specs = wanted((1..400).map { event("e$it", it * 54 * minute + 2 * hour) })
    val touched = changes(specs, armed(specs), at = now + hour).arm.size
    assertTrue("touched $touched", touched in 1..5)
  }

  @Test
  fun aClockMovedBackIsNotTrusted() {
    val specs = wanted(listOf(event("a", 8 * hour)))
    assertEquals(specs, changes(specs, armed(specs), at = now - hour).arm)
  }
}
