package com.example

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.data.model.BriefingEvent
import com.example.data.model.EventSource
import com.example.receiver.AlarmScheduler
import com.example.receiver.OldAlarmScheduler
import com.example.receiver.PrevAlarmScheduler
import com.example.receiver.ReminderRequest
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

/** Measurement only. Old = the file on main, renamed; new = the production code. */
@RunWith(AndroidJUnit4::class)
class AlarmBench {
  private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
  private val now = System.currentTimeMillis()

  private fun events(n: Int) =
    (0 until n).map {
      val s = now + 7_200_000L + it * 1_800_000L
      BriefingEvent("alarm-$n-$it", "alarm $it", s, s + 1_800_000L, EventSource.MANUAL, null, false, false)
    }

  private inline fun bench(name: String, n: Int, warm: Int = 2, reps: Int = 12, block: (Int) -> Unit) {
    repeat(warm) { block(it) }
    val s =
      List(reps) {
          val t = System.nanoTime()
          block(it + warm)
          (System.nanoTime() - t) / 1e6
        }
        .sorted()
    Log.i(
      "DBENCH",
      "RESULT|api${Build.VERSION.SDK_INT}|$name|$n|median=%.2f|min=%.2f|max=%.2f|reps=%d"
        .format(java.util.Locale.US, s[s.size / 2], s.first(), s.last(), s.size),
    )
  }

  private suspend fun old(e: List<BriefingEvent>, enabled: Boolean = true) =
    OldAlarmScheduler.replaceEventReminders(ctx, e, e, 30, enabled)

  private suspend fun new(e: List<BriefingEvent>, enabled: Boolean = true, rebuild: Boolean = false) =
    AlarmScheduler.replaceEventReminders(ctx, rebuild) { ReminderRequest(e, 30, enabled) }

  /** What the view model did after an edit: cancel the edited one, then replace all. */
  private fun moved(e: List<BriefingEvent>, k: Int) =
    e.toMutableList().also { it[0] = it[0].copy(startTime = it[0].startTime + (k + 1) * 60_000L) }

  @Test
  fun a_compare() = runBlocking {
    for (n in listOf(30, 100, 400, 600)) {
      val e = events(n)
      old(e)
      bench("oneEdit.before", n) {
        OldAlarmScheduler.cancelEventReminder(ctx, e[0].id)
        old(moved(e, it))
      }
      bench("resyncNoChange.before", n) { old(e) }
      bench("coldFull.before", n) { old(e) }
      bench("addOne.before", n) { old(if (it % 2 == 0) e.drop(1) else e) }
      old(e, enabled = false)
      bench("remindersOff.before", n) { old(e, enabled = false) }

      PrevAlarmScheduler.replaceEventReminders(ctx, e, e, 30, true, true)
      bench("coldFull.firstVersionOfThisPr", n) {
        PrevAlarmScheduler.replaceEventReminders(ctx, e, e, 30, true, true)
      }

      new(e, rebuild = true)
      bench("oneEdit.after", n) { new(moved(e, it)) }
      new(e)
      bench("resyncNoChange.after", n) { new(e) }
      bench("coldFull.after", n) { new(e, rebuild = true) }
      bench("addOne.after", n) { new(if (it % 2 == 0) e.drop(1) else e) }
      new(e, enabled = false)
      bench("remindersOff.after", n) { new(e, enabled = false) }
    }
  }

  /** Fixed start, so the script can tell which reminders are missing. */
  private val fixed =
    events(40).mapIndexed { i, e ->
      val s = (now / 86_400_000L + 2) * 86_400_000L + i * 1_800_000L
      e.copy(startTime = s, endTime = s + 1_800_000L)
    }

  private val repository = com.example.data.repository.BriefingRepository(ctx)
  private val dao = com.example.data.database.AppDatabase.getDatabase(ctx).eventDao()

  /** As the app does it: rows and settings on disk, read inside the pass. */
  private suspend fun fromDatabase() =
    AlarmScheduler.replaceEventReminders(ctx, rebuild = true) {
      ReminderRequest(repository.eventsInRangeOnce(now, now + 14 * 86_400_000L), 30, enabled = true)
    }

  @Test fun f_setup() = runBlocking {
    repository.writeSetting(com.example.data.prefs.SettingKeys.REMINDERS_ENABLED, "true")
    dao.insertEvents(fixed)
    fromDatabase()
  }

  /** Stays alive a while, because Android 15 and later also send BOOT_COMPLETED on this launch. */
  @Test fun f_open() = runBlocking {
    fromDatabase()
    kotlinx.coroutines.delay(4_000)
  }

  @Test fun f_clear() = runBlocking {
    repository.writeSetting(com.example.data.prefs.SettingKeys.REMINDERS_ENABLED, "false")
    fixed.forEach { dao.deleteEventById(it.id) }
    new(fixed, enabled = false)
  }

  @Test fun b_arm() = runBlocking { new(events(40)) }

  @Test fun c_onePass() = runBlocking { new(events(40)) }

  @Test fun d_clear() = runBlocking { new(events(40), enabled = false) }
}
