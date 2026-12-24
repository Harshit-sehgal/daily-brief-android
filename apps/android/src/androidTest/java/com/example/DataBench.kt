package com.example

import android.content.ContentUris
import android.content.ContentValues
import android.os.Build
import android.provider.CalendarContract
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.core.AutoPlan
import com.example.core.PlanProposal
import com.example.core.ScheduleAnalysis
import com.example.data.api.DeviceCalendarSync
import com.example.data.api.NotionClient
import com.example.data.database.AppDatabase
import com.example.data.model.BriefingEvent
import com.example.data.model.EventSource
import com.example.data.model.PlanBlock
import com.example.data.model.PlanBoard
import com.example.data.model.PlanDependency
import com.example.data.model.PlanItem
import com.example.data.model.PlanMutation
import com.example.data.model.SystemSetting
import com.example.data.prefs.SettingKeys
import com.example.data.repository.BriefingRepository
import com.example.data.repository.PlanRepository
import com.example.data.repository.PlanUndoStatus
import com.example.receiver.AlarmScheduler
import java.net.SocketTimeoutException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Measurement only. Every line it prints starts with DBENCH. */
@RunWith(AndroidJUnit4::class)
class DataBench {
  private val inst = InstrumentationRegistry.getInstrumentation()
  private val ctx = inst.targetContext
  private val db by lazy { AppDatabase.getDatabase(ctx) }
  private val plans by lazy { PlanRepository(ctx) }
  private val repo by lazy { BriefingRepository(ctx) }

  private fun out(s: String) {
    Log.i("DBENCH", s)
  }

  private inline fun ms(block: () -> Unit): Double {
    val t = System.nanoTime()
    block()
    return (System.nanoTime() - t) / 1e6
  }

  private fun report(name: String, samples: List<Double>, extra: String = "") {
    val s = samples.sorted()
    out(
      "RESULT|api${Build.VERSION.SDK_INT}|$name|median=%.2f|min=%.2f|max=%.2f|n=%d|%s"
        .format(java.util.Locale.US, s[s.size / 2], s.first(), s.last(), s.size, extra)
    )
  }

  private inline fun bench(name: String, reps: Int = 12, warm: Int = 3, extra: String = "", block: () -> Unit) {
    repeat(warm) { block() }
    report(name, List(reps) { ms(block) }, extra)
  }

  @Before
  fun permissions() {
    listOf("READ_CALENDAR", "WRITE_CALENDAR", "POST_NOTIFICATIONS").forEach {
      inst.uiAutomation
        .executeShellCommand("pm grant ${ctx.packageName} android.permission.$it")
        .let { fd -> android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { s -> s.readBytes() } }
    }
  }

  private val now = System.currentTimeMillis()
  private val rangeStart = ScheduleAnalysis.startOfDayOffset(ScheduleAnalysis.startOfDay(now), 1)
  private val rangeEnd = ScheduleAnalysis.startOfDayOffset(rangeStart, 7)

  /** Half the tasks already have a (past) block; the other half have effort to place. */
  private suspend fun seedBoard(n: Int): String {
    plans.ensureCatalog()
    val id = "bench-$n"
    if (db.planDao().getBoard(id) != null) return id
    db.planDao()
      .insertBoard(PlanBoard(id = id, name = id, nameKey = id, rank = 9_000_000L + n, createdAt = 1, updatedAt = 1))
    val items =
      (0 until n).map { i ->
        PlanItem(
          id = "item_${n}_%06d_aaaa-bbbb-cccc-dddddddd".format(i),
          boardId = id,
          title = "Task number $i with a normal length title",
          notes = "Some notes a person might type about this task, about eighty characters in all.",
          rank = (i + 1) * 1_000_000L,
          effortMinutes = 45,
          createdAt = 1L + i,
          updatedAt = 1L + i,
        )
      }
    db.planDao().insertItems(items)
    val past = now - 60L * 86_400_000L
    db.planDao()
      .insertBlocks(
        items.filterIndexed { i, _ -> i % 2 == 1 }
          .mapIndexed { i, item ->
            PlanBlock(
              id = "blk_${n}_%06d_aaaa-bbbb-cccc-dddddddd".format(i),
              planItemId = item.id,
              startAt = past + i * 60_000L,
              endAt = past + i * 60_000L + 45 * 60_000L,
              createdAt = 1,
              updatedAt = 1,
            )
          }
      )
    db.planDao()
      .insertDependencies(
        (0 until n / 5).map { i ->
          PlanDependency(
            id = "dep_${n}_$i",
            boardId = id,
            predecessorId = items[i * 4 + 1].id,
            successorId = items[i * 4 + 2].id,
            createdAt = 1,
            updatedAt = 1,
          )
        }
      )
    return id
  }

  private fun event(id: String, start: Long, board: String = "Default", source: String = EventSource.MANUAL) =
    BriefingEvent(
      id = id,
      title = "Event $id",
      startTime = start,
      endTime = start + 30 * 60_000L,
      source = source,
      description = "Agenda and notes for the meeting",
      isDeadline = false,
      isUrgent = false,
      kanbanBoard = board,
    )

  @Test
  fun a_applyPlan() = runBlocking {
    for (n in listOf(100, 1_000, 5_000)) {
      val board = seedBoard(n)
      val items = db.planDao().getAllItems(board)
      val blocks = db.planDao().getBlocksForBoard(board)
      val deps = db.planDao().getDependenciesForBoard(board)
      val calendar = requireNotNull(plans.observeDefaultWorkingCalendar().first())
      val proposals: List<PlanProposal> =
        AutoPlan.propose(
            items = items,
            blocks = blocks,
            fixedCommitments = emptyList(),
            dependencies = deps,
            schedule = calendar.spec,
            rangeStartMs = rangeStart,
            rangeEndMs = rangeEnd,
            nowMs = now,
          )
          .proposals
      suspend fun shape() =
        db.planDao().getBlocksForBoard(board).map { listOf(it.planItemId, it.startAt, it.endAt, it.position) }.toSet()

      var a: Set<Any> = emptySet()
      var b: Set<Any> = emptySet()
      val before = mutableListOf<Double>()
      val after = mutableListOf<Double>()
      val undo = mutableListOf<Double>()
      val reps = if (n == 5_000) 5 else 10
      repeat(reps + 1) { i ->
        val t1 = ms { plans.applyPlanProposals(proposals, board) }
        a = shape()
        val u = ms { assertEquals(PlanUndoStatus.UNDONE, plans.undoLatest(board).status) }
        val t2 = ms { plans.protoApplyPlanProposals(proposals, board) }
        b = shape()
        assertEquals(PlanUndoStatus.UNDONE, plans.undoLatest(board).status)
        if (i > 0) {
          before += t1
          after += t2
          undo += u
        }
      }
      assertEquals(a, b)
      report("apply.before.$n", before, "proposals=${proposals.size}")
      report("apply.after.$n", after, "proposals=${proposals.size}")
      report("apply.undo.$n", undo)
      val item = items.first { it.effortMinutes != null }
      var p = 0
      bench("setItemProgress.$n") { plans.setItemProgressWithUndo(item.id, 1 + (p++ % 90)) }
      bench("observe.items.$n") { plans.observeItems(board).first() }
      bench("observe.ganttItems.$n") { plans.observeGanttItems(board).first() }
      bench("observe.blocks.$n") { plans.observeBlocks(board).first() }
    }
  }

  @Test
  fun b_calendarFetch() = runBlocking {
    val cr = ctx.contentResolver
    val account = "dbench"
    fun adapter(uri: android.net.Uri) =
      uri.buildUpon()
        .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
        .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, account)
        .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
        .build()
    val calUri =
      requireNotNull(
        cr.insert(
          adapter(CalendarContract.Calendars.CONTENT_URI),
          ContentValues().apply {
            put(CalendarContract.Calendars.ACCOUNT_NAME, account)
            put(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(CalendarContract.Calendars.NAME, account)
            put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, account)
            put(CalendarContract.Calendars.CALENDAR_COLOR, 0xff0000)
            put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, CalendarContract.Calendars.CAL_ACCESS_OWNER)
            put(CalendarContract.Calendars.OWNER_ACCOUNT, account)
            put(CalendarContract.Calendars.VISIBLE, 1)
            put(CalendarContract.Calendars.SYNC_EVENTS, 1)
          },
        )
      )
    val calId = ContentUris.parseId(calUri)
    var made = 0
    val windowStart = ScheduleAnalysis.startOfDayOffset(now, -7)
    val windowEnd = ScheduleAnalysis.startOfDayOffset(now, 30)
    for (target in listOf(50, 200, 1_000)) {
      val rows =
        (made until target).map { i ->
          ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calId)
            put(CalendarContract.Events.TITLE, "Meeting $i")
            put(CalendarContract.Events.DESCRIPTION, "Agenda for meeting $i")
            val start = windowStart + 86_400_000L + i * 45L * 60_000L
            put(CalendarContract.Events.DTSTART, start)
            put(CalendarContract.Events.EVENT_TIMEZONE, "UTC")
            if (i % 25 == 0) {
              put(CalendarContract.Events.DURATION, "PT30M")
              put(CalendarContract.Events.RRULE, "FREQ=WEEKLY;COUNT=4")
            } else put(CalendarContract.Events.DTEND, start + 30 * 60_000L)
          }
        }
      cr.bulkInsert(adapter(CalendarContract.Events.CONTENT_URI), rows.toTypedArray())
      made = target
      DeviceCalendarSync.protoInlineRecurrence = false
      val x = DeviceCalendarSync.fetchDeviceCalendars(ctx, windowStart, windowEnd)
      DeviceCalendarSync.protoInlineRecurrence = true
      val y = DeviceCalendarSync.fetchDeviceCalendars(ctx, windowStart, windowEnd)
      assertEquals(x, y)
      val recurring = x.events.count { it.id.count { c -> c == '_' } == 2 }
      val before = mutableListOf<Double>()
      val after = mutableListOf<Double>()
      repeat(12) { i ->
        DeviceCalendarSync.protoInlineRecurrence = false
        val t1 = ms { DeviceCalendarSync.fetchDeviceCalendars(ctx, windowStart, windowEnd) }
        DeviceCalendarSync.protoInlineRecurrence = true
        val t2 = ms { DeviceCalendarSync.fetchDeviceCalendars(ctx, windowStart, windowEnd) }
        if (i > 1) {
          before += t1
          after += t2
        }
      }
      val extra = "instances=${x.events.size} recurringInstances=$recurring err=${x.error}"
      report("calendar.before.$target", before, extra)
      report("calendar.after.$target", after, extra)
    }
    DeviceCalendarSync.protoInlineRecurrence = false
    cr.delete(adapter(calUri), null, null)
    Unit
  }

  @Test
  fun c_alarms() = runBlocking {
    for (n in listOf(30, 100, 400, 600)) {
      val events = (0 until n).map { event("alarm-$n-$it", now + 7_200_000L + it * 1_800_000L) }
      bench("alarms.replaceAll.before.$n", reps = 10, warm = 2) {
        AlarmScheduler.replaceEventReminders(ctx, events, events, 30, true)
      }
      AlarmScheduler.replaceEventReminders(ctx, events, emptyList(), 30, false)
      AlarmScheduler.protoDiffEventReminders(ctx, events, 30)
      var k = 0L
      bench("alarms.diffOneEdit.after.$n", reps = 10, warm = 2) {
        k++
        val edited = events.toMutableList().also { it[0] = it[0].copy(startTime = it[0].startTime + k * 60_000L) }
        AlarmScheduler.protoDiffEventReminders(ctx, edited, 30)
      }
      AlarmScheduler.protoDiffEventReminders(ctx, emptyList(), 30)
    }
  }

  @Test
  fun d_scheduleLock() = runBlocking {
    val json = "application/json".toMediaType()
    val pages = 10
    var stall = false
    var latency = 400L
    val real = NotionClient.client
    NotionClient.client =
      OkHttpClient.Builder()
        .addInterceptor { chain ->
          // No socket is ever opened: this answers in place of the network.
          val url = chain.request().url.toString()
          if (stall) {
            Thread.sleep(20_000)
            throw SocketTimeoutException("simulated 20 s read timeout")
          }
          Thread.sleep(latency)
          val body =
            if ("/databases/" in url) """{"data_sources":[{"id":"ds"}]}"""
            else {
              val sent = okio.Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
              val page = Regex("cursor\":\"p(\\d+)").find(sent)?.groupValues?.get(1)?.toInt() ?: 0
              val rows =
                (0 until 100).joinToString(",") { i ->
                  """{"object":"page","id":"n$page-$i","properties":{"Name":{"type":"title","title":[{"plain_text":"Row $i"}]},"Date":{"type":"date","date":{"start":"2027-01-${10 + i % 20}"}}}}"""
                }
              val more = page < pages - 1
              """{"results":[$rows],"has_more":$more,"next_cursor":${if (more) "\"p${page + 1}\"" else "null"}}"""
            }
          Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body.toResponseBody(json))
            .build()
        }
        .build()
    try {
      repo.writeSetting(SettingKeys.NOTION_ENABLED, "true")
      repo.writeSetting(SettingKeys.NOTION_TOKEN, "bench-token")
      repo.writeSetting(SettingKeys.NOTION_DB_ID, "bench-db")
      repo.writeSetting(SettingKeys.DEVICE_CALENDAR_ENABLED, "false")

      suspend fun editDuringSync(): Pair<Double, Double> = coroutineScope {
        var syncMs = 0.0
        val sync = async(kotlinx.coroutines.Dispatchers.IO) {
          syncMs = ms { repo.syncSchedules(now - 7 * 86_400_000L, now + 30 * 86_400_000L) }
        }
        delay(300)
        val edit = ms { repo.saveEventAndWriteBack(event("lock-edit", now + System.nanoTime() % 1000)) }
        sync.await()
        edit to syncMs
      }
      bench("lock.edit.idle") { repo.saveEventAndWriteBack(event("lock-edit", now)) }
      for ((label, ms, n) in listOf(Triple("fast100ms", 100L, 10), Triple("slow400ms", 400L, 10))) {
        latency = ms
        for (proto in listOf(false, true)) {
          BriefingRepository.protoNotionOutsideLock = proto
          val r = List(n) { editDuringSync() }
          report("lock.edit.$label.${if (proto) "after" else "before"}", r.map { it.first }, "rows=1000 pages=$pages")
          report("lock.sync.$label.${if (proto) "after" else "before"}", r.map { it.second })
        }
      }
      stall = true
      for (proto in listOf(false, true)) {
        BriefingRepository.protoNotionOutsideLock = proto
        val r = List(3) { editDuringSync() }
        report("lock.edit.stalled.${if (proto) "after" else "before"}", r.map { it.first }, "one 20s read timeout")
      }
    } finally {
      BriefingRepository.protoNotionOutsideLock = false
      NotionClient.client = real
      repo.writeSetting(SettingKeys.NOTION_ENABLED, "false")
      repo.deleteSetting(SettingKeys.NOTION_TOKEN)
      repo.syncSchedules(now - 7 * 86_400_000L, now + 30 * 86_400_000L)
      repo.writeSetting(SettingKeys.DEVICE_CALENDAR_ENABLED, "true")
      repo.deleteEvent("lock-edit")
    }
    Unit
  }

  @Test
  fun e_journal() = runBlocking {
    plans.ensureCatalog()
    val id = "bench-journal"
    db.planDao().insertBoard(PlanBoard(id = id, name = id, nameKey = id, rank = 8_000_000L, createdAt = 1, updatedAt = 1))
    var made = 0
    for (size in listOf(200, 1_000, 5_000, 20_000)) {
      while (made < size) {
        val chunk =
          (made until minOf(size, made + 1_000)).map { i ->
            // 700 characters a side is the size of one encoded task edit.
            PlanMutation(
              id = "m$i",
              boardId = id,
              mutationType = "block_edit",
              targetType = "block",
              summary = "Updated schedule for a task",
              beforeJson = "b".repeat(700),
              afterJson = "a".repeat(700),
              createdAt = 1_000L + i,
              updatedAt = 1_000L + i,
              expiresAt = 2_000L + i,
            )
          }
        db.planDao().insertPlanMutations(chunk)
        made += chunk.size
      }
      val x = db.planDao().observePlanMutations(id, 200).first()
      assertEquals(x, db.planDao().protoMutationsSargable(id, 200).first())
      assertEquals(x.map { it.id }, db.planDao().protoMutationsLight(id, 200).first().map { it.id })
      bench("journal.before.$size") { db.planDao().observePlanMutations(id, 200).first() }
      bench("journal.sargable.$size") { db.planDao().protoMutationsSargable(id, 200).first() }
      bench("journal.sargableLight.$size") { db.planDao().protoMutationsLight(id, 200).first() }
      bench("journal.latestUndoable.$size") { db.planDao().getLatestUndoableMutation(id, now) }
    }
    db.openHelper.readableDatabase
      .query("EXPLAIN QUERY PLAN SELECT * FROM plan_mutations WHERE ((? IS NULL AND boardId IS NULL) OR boardId = ?) ORDER BY createdAt DESC, id DESC LIMIT 200", arrayOf(id, id))
      .use { c -> while (c.moveToNext()) out("PLAN|api${Build.VERSION.SDK_INT}|journal.before|${c.getString(3)}") }
    db.openHelper.readableDatabase
      .query("EXPLAIN QUERY PLAN SELECT * FROM plan_mutations WHERE boardId IS ? ORDER BY createdAt DESC, id DESC LIMIT 200", arrayOf(id))
      .use { c -> while (c.moveToNext()) out("PLAN|api${Build.VERSION.SDK_INT}|journal.sargable|${c.getString(3)}") }
  }

  @Test
  fun f_baselineSize() = runBlocking {
    for (n in listOf(1_000, 5_000)) {
      val board = seedBoard(n)
      val r = runCatching {
        plans.captureBaseline(board, "Baseline $n")
        bench("baseline.observe.$n", reps = 10, warm = 1) { plans.observeBaselines(board).first() }
        db.openHelper.readableDatabase
          .query("SELECT length(itemsJson), length(blocksJson) FROM plan_baselines WHERE boardId = '$board'")
          .use { it.moveToFirst(); out("SIZE|baseline.$n|items=${it.getLong(0)}|blocks=${it.getLong(1)}") }
      }
      out("OUTCOME|api${Build.VERSION.SDK_INT}|baseline.$n|${r.exceptionOrNull() ?: "ok"}")
    }
    // A baseline too large to read back would crash the Plan screen; do not leave one behind.
    db.openHelper.writableDatabase.execSQL("DELETE FROM plan_baselines")
  }

  /** Leaves the 1,000-task board active so the script can time a seeded cold start. */
  @Test
  fun z_leaveSeeded() = runBlocking {
    val board = seedBoard(1_000)
    db.settingDao().insertSetting(SystemSetting(SettingKeys.ACTIVE_PLAN_BOARD_ID, board))
    db.eventDao().insertEvents((0 until 300).map { event("seed-$it", now - 7 * 86_400_000L + it * 3 * 3_600_000L) })
    repo.writeSetting(SettingKeys.LAST_SYNC_AT, now.toString())
  }
}
