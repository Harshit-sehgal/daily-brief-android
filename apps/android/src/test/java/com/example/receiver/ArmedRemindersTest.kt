package com.example.receiver

import com.example.data.model.BriefingEvent
import com.example.data.model.EventSource
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private const val MINUTE = 60_000L
private const val HOUR = 60 * MINUTE
private const val DAY = 24 * HOUR
private const val START = 1_800_000_000_000L

/** Not an Exception: the pass must not be able to catch the death of its own process. */
private class ProcessDeath : Error()

/** Android's alarm list and this app's saved ids, including the ways each can refuse. */
private class FakeAndroid(private val random: Random? = null) : ReminderAlarms {
  class Held(val spec: ReminderSpec, val armedAtMs: Long)

  val held = LinkedHashMap<String, Held>()
  var now = START
  var faults = false
  var faultSeen = false
  var saveRefused = false
  var minHeldDuringPass = Int.MAX_VALUE
  var onCall: (String) -> Unit = {}
  private var disk = emptySet<String>()
  private var memory = emptySet<String>()

  /** The daily brief, maintenance and a focus timer. */
  private val otherAlarms = 3

  /** Exceptions are common enough to hit retries; deaths happen at any call. */
  private fun step(call: String) {
    onCall(call)
    if (!faults || random == null) return
    val roll = random.nextInt(100)
    if (roll < 2) {
      faultSeen = true
      throw ProcessDeath()
    }
    if (roll < 12) {
      faultSeen = true
      throw IllegalStateException("refused")
    }
  }

  override fun savedIds() = memory

  override fun saveIds(ids: Set<String>): Boolean {
    step("save")
    memory = ids
    if (faults && random != null && random.nextInt(5) == 0) {
      saveRefused = true
      return false
    }
    disk = ids
    return true
  }

  override fun set(spec: ReminderSpec) {
    step("set ${spec.eventId}")
    check(held.size + otherAlarms < 500) { "Maximum limit of concurrent alarms 500 reached" }
    held[spec.eventId] = Held(spec, now)
  }

  override fun cancel(eventId: String) {
    step("cancel $eventId")
    held.remove(eventId)
    minHeldDuringPass = minOf(minHeldDuringPass, held.size)
  }

  override fun reportFailure(message: String, cause: Exception) = Unit

  fun processDied() {
    memory = disk
  }

  /** Delivers everything due, as Android does when the clock reaches or jumps past it. */
  fun moveClockTo(time: Long): List<ReminderSpec> {
    now = time
    val due = held.values.filter { it.spec.triggerAtMs <= time }.map { it.spec }
    due.forEach { held.remove(it.eventId) }
    return due
  }

  fun specs() = held.mapValues { it.value.spec }

  fun savedOnDisk() = disk
}

class ArmedRemindersTest {
  private fun event(id: String, start: Long, title: String = "Event $id", allDay: Boolean = false) =
    BriefingEvent(
      id = id,
      title = title,
      startTime = start,
      endTime = start + HOUR,
      source = EventSource.MANUAL,
      description = null,
      isDeadline = false,
      isUrgent = false,
      isAllDay = allDay,
    )

  /** The app around the scheduler: its rows, its settings, and one process at a time. */
  private inner class World(val random: Random) {
    val android = FakeAndroid(random)
    val rows = LinkedHashMap<String, BriefingEvent>()
    var memory = ArmedReminders()
    var elapsed = DAY
    var lead = 30
    var enabled = true
    var label = "24h"
    var nextId = 0

    fun upcoming() =
      rows.values
        .filter { it.startTime < android.now + 15 * DAY && it.endTime > android.now }
        .sortedBy { it.startTime }

    fun wanted() =
      if (enabled) EventReminderPolicy.wanted(upcoming(), lead, android.now) { "$label $it" }
      else emptyList()

    fun pass() =
      memory.apply(
        android,
        wanted(),
        upcoming().mapTo(HashSet()) { it.id },
        android.now,
        elapsed,
      )

    fun newProcess() {
      android.processDied()
      memory = ArmedReminders()
    }

    fun surviving(block: () -> Unit) {
      try {
        block()
      } catch (_: ProcessDeath) {
        newProcess()
      } catch (_: IllegalStateException) {
        // The view model reports this and carries on; the process lives.
      }
    }

    fun add() {
      val id = "e${nextId++}"
      rows[id] = event(id, android.now + (random.nextInt(20 * 24 * 60) - 60) * MINUTE)
    }

    fun change() {
      val any = rows.keys.toList().getOrNull(random.nextInt(rows.size + 1))
      when (random.nextInt(18)) {
        0, 1 -> add()
        2 -> repeat(random.nextInt(40)) { add() }
        3, 4 ->
          any?.let { rows[it] = rows.getValue(it).copy(startTime = START + random.nextInt(40 * 24 * 60) * MINUTE) }
        5 -> any?.let { rows[it] = rows.getValue(it).copy(title = "Renamed ${random.nextInt()}") }
        6 -> any?.let { rows[it] = rows.getValue(it).let { row -> row.copy(isAllDay = !row.isAllDay) } }
        // Deleted in the app: the row goes first, then its alarm. Undo can bring the same row back
        // before any pass has run.
        7, 8 ->
          any?.let {
            val row = rows.remove(it)
            if (row != null && random.nextBoolean()) rows[it] = row
            surviving {
              memory.cancel(android, it)
              android.saveIds(android.savedIds() - it)
            }
          }
        // Deleted by a sync that never got to cancel.
        9 -> any?.let { rows.remove(it) }
        10 -> lead = listOf(0, 5, 30, 240, 1_440)[random.nextInt(5)]
        11 -> label = if (label == "24h") "12h" else "24h"
        12 -> enabled = !enabled || random.nextBoolean()
        13, 14 -> {
          val step = random.nextInt(36 * 60) * MINUTE
          elapsed += step
          android.moveClockTo(android.now + step)
        }
        // Time passes and reminders fire with no pass to notice, then the person or the network
        // sets the clock, perhaps to before they fired. Android tells the app, whose repair may get
        // no further than its first step.
        15 -> {
          val step = random.nextInt(24 * 60) * MINUTE
          elapsed += step
          android.moveClockTo(android.now + step)
          android.moveClockTo(android.now + (random.nextInt(6 * 24 * 60) - 3 * 24 * 60) * MINUTE)
          memory.distrust()
        }
        16 -> newProcess()
        // Force-stop or reboot.
        17 -> {
          android.held.clear()
          newProcess()
        }
      }
    }
  }

  @Test
  fun anyHistoryOfEditsFaultsAndClockChangesEndsWhereAFullRebuildWould() {
    var passes = 0
    var faulty = 0
    for (seed in 0 until 300) {
      val world = World(Random(seed.toLong()))
      if (seed % 10 == 0) repeat(600) { world.add() }
      repeat(120) { step ->
        val where = "seed $seed step $step"
        val android = world.android
        android.faultSeen = false
        android.faults = world.random.nextInt(4) == 0
        world.change()
        world.surviving { world.pass() }
        if (android.faultSeen) {
          // Whatever went wrong, one later pass has to be enough.
          faulty++
          android.faults = false
          world.pass()
        }
        android.faults = false
        passes++

        val rebuilt = FakeAndroid().also { it.now = android.now }
        ArmedReminders()
          .apply(rebuilt, world.wanted(), emptySet(), android.now, world.elapsed)
        val expected = rebuilt.specs()
        assertEquals(where, world.wanted().associateBy { it.eventId }, expected)
        val actual = android.specs()
        assertEquals(where, expected, actual.filterKeys { it in expected })
        // Only a refused disk write followed by the death of the process can strand an alarm.
        if (!android.saveRefused) assertEquals(where, emptySet<String>(), actual.keys - expected.keys)
        if (!android.saveRefused) assertTrue(where, android.savedOnDisk().containsAll(actual.keys))

        // No alarm may keep a delivery window much wider than the wait it has left.
        android.held.values.filter { it.spec.eventId in expected }.forEach {
          val waited = android.now - it.armedAtMs
          assertTrue(where, waited >= 0 && waited * 4 < it.spec.triggerAtMs - it.armedAtMs)
        }
      }
    }
    assertTrue("$faulty of $passes passes met a fault", faulty > passes / 20)
  }

  /** Fires every alarm in order with only maintenance passes, and returns what never arrived. */
  private fun missedWhileClosed(events: List<BriefingEvent>, days: Int, late: Double): List<String> {
    val world = World(Random(1))
    events.forEach { world.rows[it.id] = it }
    val fired = HashMap<String, Long>()
    while (world.android.now < START + days * DAY) {
      // Each maintenance broadcast finds a new process.
      world.newProcess()
      world.pass()
      val nightly = (world.android.now / DAY + 1) * DAY
      val target = EventReminderPolicy.maintenanceAt(nightly, world.wanted())
      val next = target + ((target - world.android.now) * late).toLong()
      while (true) {
        val due = world.android.held.values.minOfOrNull { it.spec.triggerAtMs } ?: break
        if (due > next) break
        world.android.moveClockTo(due).forEach { fired[it.eventId] = due }
      }
      world.android.moveClockTo(next)
    }
    return events
      .filter { it.startTime - 30 * MINUTE < START + days * DAY }
      .filter { fired[it.id] != it.startTime - 30 * MINUTE }
      .map { it.id }
  }

  @Test
  fun remindersBeyondTheLimitAllArriveWithoutTheAppBeingOpened() {
    // From an ordinary calendar to a reminder every two minutes, all beyond what may be armed.
    for (everyMinutes in listOf(360L, 40L, 10L, 2L)) {
      val events =
        (1..3_000).map { event("e$it", START + HOUR + it * everyMinutes * MINUTE) }
      val days = minOf(30, (3_000 * everyMinutes / (24 * 60)).toInt() + 1)
      assertEquals(emptyList<String>(), missedWhileClosed(events, days, late = 0.0))
      // Up to Android 11 maintenance itself may come three quarters of its wait late.
      assertEquals(emptyList<String>(), missedWhileClosed(events, days, late = 0.75))
    }
  }

  @Test
  fun maintenanceWaitsForTheNightUnlessRemindersAreWaitingForAPlace() {
    fun wanted(count: Int) =
      EventReminderPolicy.wanted((1..count).map { event("e$it", START + it * MINUTE) }, 0, START) { "" }
    val nightly = START + DAY
    assertEquals(nightly, EventReminderPolicy.maintenanceAt(nightly, emptyList()))
    assertEquals(nightly, EventReminderPolicy.maintenanceAt(nightly, wanted(449)))
    assertEquals(START + 226 * MINUTE, EventReminderPolicy.maintenanceAt(nightly, wanted(700)))
  }

  private fun specs(count: Int, title: String = "") =
    (1..count).map { ReminderSpec("e$it", "$title$it", "", START + DAY + it * HOUR) }

  private fun ArmedReminders.applyAt(android: FakeAndroid, wanted: List<ReminderSpec>) =
    apply(android, wanted, emptySet(), android.now, DAY)

  @Test
  fun aLargeRebuildTakesTheFarRemindersOffFirstAndNeverTheNearest() {
    val android = FakeAndroid()
    ArmedReminders().applyAt(android, specs(100))
    val calls = mutableListOf<String>()
    android.onCall = calls::add
    ArmedReminders().applyAt(android, specs(100))

    val kept = EventReminderPolicy.NEAREST_KEPT_ARMED
    assertEquals(kept, android.minHeldDuringPass)
    val cancels = (kept + 1..100).map { "cancel e$it" }
    assertEquals(cancels + (1..100).map { "set e$it" }, calls - "save")
  }

  @Test
  fun oneEditIsOneReplacement() {
    val android = FakeAndroid()
    val reminders = ArmedReminders()
    reminders.applyAt(android, specs(100))
    val calls = mutableListOf<String>()
    android.onCall = calls::add
    reminders.applyAt(android, specs(100).map { if (it.eventId == "e60") it.copy(title = "New") else it })
    assertEquals(listOf("set e60"), calls)
  }

  @Test
  fun aReplacementRefusedAtTheLimitIsMadeRoomFor() {
    val android = FakeAndroid()
    val reminders = ArmedReminders()
    reminders.applyAt(android, specs(10))
    // Alarms this version did not make fill the rest of the app's allowance.
    repeat(487) { android.held["other$it"] = FakeAndroid.Held(ReminderSpec("other$it", "", "", Long.MAX_VALUE), START) }
    val edited = specs(10, title = "New ")
    reminders.applyAt(android, edited)
    assertEquals(edited, edited.map { android.specs()[it.eventId] })
  }

  @Test
  fun aRefusedSaveIsWrittenAgainByTheNextPass() {
    val refusing =
      object : ReminderAlarms by FakeAndroid() {
        var memory = emptySet<String>()
        val answers = ArrayDeque(listOf(false, true))
        override fun savedIds() = memory
        override fun saveIds(ids: Set<String>): Boolean {
          memory = ids
          return answers.removeFirst()
        }
      }
    val reminders = ArmedReminders()
    repeat(3) { reminders.apply(refusing, specs(3), emptySet(), START, DAY) }
    assertTrue(refusing.answers.isEmpty())
  }

  @Test
  fun aPassCutShortIsNotBelieved() {
    val android = FakeAndroid()
    val reminders = ArmedReminders()
    reminders.applyAt(android, specs(3))
    // The pass cancels the first reminder and then fails; the next one wants it back.
    android.onCall = { if (it == "save") error("disk") }
    assertThrows(IllegalStateException::class.java) { reminders.applyAt(android, specs(3).drop(1)) }
    assertEquals(setOf("e2", "e3"), android.held.keys)
    android.onCall = {}
    reminders.applyAt(android, specs(3))
    assertEquals(specs(3).toSet(), android.specs().values.toSet())
  }

  @Test
  fun oneAlarmThatCannotBeCancelledDoesNotStopTheRest() {
    val android = FakeAndroid()
    val reminders = ArmedReminders()
    reminders.applyAt(android, specs(3))
    android.onCall = { if (it == "cancel e1") error("refused") }
    val rest = specs(5).drop(1)
    reminders.applyAt(android, rest)
    assertEquals(rest.toSet() + specs(1), android.specs().values.toSet())
    assertTrue("e1" in android.savedOnDisk())

    android.onCall = {}
    reminders.applyAt(android, rest)
    assertEquals(rest.toSet(), android.specs().values.toSet())
    assertFalse("e1" in android.savedOnDisk())
  }
}
