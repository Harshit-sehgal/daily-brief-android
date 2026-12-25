package com.example

import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.os.Build
import android.os.Debug
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.util.Log
import android.util.Printer
import android.view.KeyCharacterMap
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.ViewModelProvider
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.core.ScheduleAnalysis
import com.example.data.api.DeviceCalendarSync
import com.example.data.backup.BackupManager
import com.example.data.database.AppDatabase
import com.example.data.database.QueryTape
import com.example.data.model.BriefingEvent
import com.example.data.model.EventSource
import com.example.data.model.PlanBlock
import com.example.data.model.PlanItem
import com.example.data.prefs.SettingKeys
import com.example.data.repository.BriefingRepository
import com.example.data.repository.PlanRepository
import com.example.data.security.SecretStore
import com.example.ui.screens.OutlineSort
import com.example.ui.viewmodel.BriefingViewModel
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

/** Measurement only. One invocation is one cell, so a crash in one cannot take the others along. */
@RunWith(AndroidJUnit4::class)
class R3Data {
  private class Tape : Printer {
    private val spans = ArrayList<LongArray>()
    private val started = AtomicLong(0)

    override fun println(line: String) {
      if (line.startsWith(">")) started.set(System.nanoTime())
      else {
        val t = started.getAndSet(0)
        if (t != 0L) synchronized(spans) { spans += longArrayOf(t, System.nanoTime()) }
      }
    }

    fun since(t0: Long) = synchronized(spans) { spans.filter { it[1] >= t0 } }

    fun running() = started.get().let { it != 0L && System.nanoTime() - it > 8_000_000L }
  }

  private val inst = InstrumentationRegistry.getInstrumentation()
  private val ctx = inst.targetContext
  private val args = InstrumentationRegistry.getArguments()
  private val n = args.getString("n", "300").toInt()
  private val d = args.getString("d", "1500").toInt()
  private val cell = args.getString("cell", "home")
  private val variant = args.getString("variant", "base")
  private val db by lazy { AppDatabase.getDatabase(ctx) }
  private val plans by lazy { PlanRepository(ctx) }
  private val repo by lazy { BriefingRepository(ctx) }
  private val tape = Tape()
  private val roots = Collections.synchronizedList(mutableListOf<ViewRootForTest>())
  private val now = System.currentTimeMillis()
  private val today = ScheduleAnalysis.startOfDay(now)

  private fun out(s: String) {
    Log.i("R3", "R3B api=${Build.VERSION.SDK_INT} variant=$variant cell=$cell n=$n d=$d $s")
  }

  private inline fun ms(block: () -> Unit): Double {
    val t = System.nanoTime()
    block()
    return (System.nanoTime() - t) / 1e6
  }

  private fun report(name: String, v: List<Double>, extra: String = "") {
    val s = v.sorted()
    out(
      "$name median=%.1f min=%.1f max=%.1f samples=%d %s"
        .format(Locale.US, s[s.size / 2], s.first(), s.last(), s.size, extra)
    )
  }

  private inline fun bench(name: String, reps: Int = 10, warm: Int = 3, block: () -> Unit) {
    repeat(warm) { block() }
    report(name, List(reps) { ms(block) })
  }

  private fun allocated() = Debug.getRuntimeStat("art.gc.bytes-allocated").toLongOrNull() ?: 0L

  private fun heapMb(): Double {
    repeat(3) {
      Runtime.getRuntime().gc()
      SystemClock.sleep(150)
    }
    val r = Runtime.getRuntime()
    return (r.totalMemory() - r.freeMemory()) / 1e6
  }

  @Test
  fun run() {
    out("maxHeapMb=${Runtime.getRuntime().maxMemory() / 1_000_000}")
    when (cell) {
      "home" -> screen("Home", null)
      "gantt" -> screen("Plan", "Gantt")
      "outline" -> screen("Plan", "Outline")
      "sync" -> sync()
      "settings" -> settings()
      "typing" -> typing()
      "secrets" -> secrets()
      "widget" -> widget()
      "backup" -> backup()
      "idle" -> idle()
      "soak" -> soak()
      "columns" -> columns()
      "notion" -> notion()
      "typingBusy" -> typing(busyDatabase = true)
      else -> error("no such cell")
    }
  }

  // --- cells -----------------------------------------------------------------------------------

  /** [n] calendar entries collected over past months, ten a day, as sync leaves them behind. */
  private fun screen(destination: String, view: String?) {
    runBlocking {
      reset(destination, view)
      db.eventDao().insertEvents((0 until n).map(::event))
      seedTasks(100)
    }
    SystemClock.sleep(500)
    val heap0 = heapMb()
    val a0 = allocated()
    QueryTape.seen.clear()
    val t0 = System.nanoTime()
    val vm = launch()
    waitFor("ready") {
      vm.planItems.value.size == 100 &&
        !vm.planHealth.value.unavailableReason.orEmpty().let {
          it.contains("refreshing") || it.contains("Preparing")
        }
    }
    out(
      "ready=%.0f health=%s".format(Locale.US, (System.nanoTime() - t0) / 1e6, vm.planHealth.value.unavailableReason ?: "ok")
    )
    settle("open", t0, a0)
    out("heapBefore=%.1f heapOpen=%.1f".format(Locale.US, heap0, heapMb()))
    val target = event(0)
    repeat(6) { i ->
      act("editEvent") { vm.moveEvent(target, if (i % 2 == 0) "Doing" else "To Do") }
    }
    val before = QueryTape.seen.size
    vm.outlineSort // keep the reference alive
    out("queriesSoFar=$before")
  }

  private fun sync() {
    listOf("READ_CALENDAR", "WRITE_CALENDAR").forEach(::grant)
    val account = "r3bench"
    val cr = ctx.contentResolver
    fun adapter(uri: android.net.Uri) =
      uri.buildUpon()
        .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
        .appendQueryParameter(Calendars.ACCOUNT_NAME, account)
        .appendQueryParameter(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
        .build()
    val calUri =
      requireNotNull(
        cr.insert(
          adapter(Calendars.CONTENT_URI),
          ContentValues().apply {
            put(Calendars.ACCOUNT_NAME, account)
            put(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(Calendars.NAME, account)
            put(Calendars.CALENDAR_DISPLAY_NAME, account)
            put(Calendars.CALENDAR_COLOR, 0xff0000)
            put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER)
            put(Calendars.OWNER_ACCOUNT, account)
            put(Calendars.VISIBLE, 1)
            put(Calendars.SYNC_EVENTS, 1)
          },
        )
      )
    val calId = ContentUris.parseId(calUri)
    try {
      val start = ScheduleAnalysis.startOfDayOffset(now, -7)
      val end = ScheduleAnalysis.startOfDayOffset(now, 30)
      (0 until n).chunked(100).forEach { part ->
        cr.bulkInsert(
          adapter(Events.CONTENT_URI),
          part.map { i ->
              ContentValues().apply {
                put(Events.CALENDAR_ID, calId)
                put(Events.TITLE, "Meeting $i")
                put(Events.DESCRIPTION, text(i))
                put(Events.EVENT_TIMEZONE, "UTC")
                val at = start + 3_600_000L + (end - start - 7_200_000L) / n * i
                put(Events.DTSTART, at)
                put(Events.DTEND, at + 1_800_000L)
              }
            }
            .toTypedArray(),
        )
      }
      runBlocking {
        reset("Home", null)
        seedTasks(100)
        repo.syncSchedules(start, end)
      }
      bench("fetch", reps = 5, warm = 1) { DeviceCalendarSync.fetchDeviceCalendars(ctx, start, end) }
      bench("syncUnchangedNoUi", reps = 5, warm = 1) { runBlocking { repo.syncSchedules(start, end) } }
      val vm = launch()
      SystemClock.sleep(6_000)
      out("commitments=${vm.planCommitments.value.size}")
      repeat(5) {
        QueryTape.seen.clear()
        val cpu = android.os.Process.getElapsedCpuTime()
        val a0 = allocated()
        val t0 = System.nanoTime()
        inst.runOnMainSync { vm.sync(announce = false) }
        SystemClock.sleep(300)
        waitFor("sync") { !vm.isSyncing.value }
        val done = (System.nanoTime() - t0) / 1e6
        SystemClock.sleep(1_500)
        out(
          "syncUnchangedAppOpen ms=%.0f cpu=${android.os.Process.getElapsedCpuTime() - cpu} allocMb=%.1f statements=${QueryTape.seen.size}"
            .format(Locale.US, done, (allocated() - a0) / 1e6)
        )
      }
    } finally {
      cr.delete(calUri.let(::adapter), null, null)
    }
  }

  private fun settings() {
    runBlocking {
      reset("Plan", "Outline")
      seedTasks(n)
    }
    val vm = launch()
    SystemClock.sleep(6_000)
    repeat(6) { act("oneSettingWrite") { vm.setOutlineSort(if (it % 2 == 0) OutlineSort.entries.last() else OutlineSort.MANUAL) } }
    repeat(4) { act("completeTask") { vm.togglePlanItemComplete(vm.planItems.value.first()) } }
    act("openSettings") { click("open_settings") }
  }

  /** A person typing into the Plan's search box, one key every 90 ms. */
  private fun typing(busyDatabase: Boolean = false) {
    runBlocking {
      reset("Plan", "Outline")
      seedTasks(n)
    }
    val vm = launch()
    waitFor("tasks") { vm.planItems.value.size == n }
    SystemClock.sleep(5_000)
    tap("plan_overflow")
    tap("plan_menu_view_options")
    waitFor("field") { find("outline_query") != null }
    val text = "prepare the quarterly review"
    val keys = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
    val stop = java.util.concurrent.atomic.AtomicBoolean()
    val writer = Thread {
      // Another job writing, as a sync or a bulk move does: 60 ms in the database, 60 ms out.
      while (!stop.get()) {
        runBlocking { db.withTransaction { repo.writeSetting("r3_probe", "x"); SystemClock.sleep(60) } }
        SystemClock.sleep(60)
      }
    }
    if (busyDatabase) writer.start()
    listOf(200L, 150L, 90L, 90L, 60L).forEach { gap ->
      inst.runOnMainSync { vm.setOutlineQuery("") }
      SystemClock.sleep(1_500)
      tap("outline_query")
      SystemClock.sleep(1_000)
      val echoes = ArrayList<Double>()
      QueryTape.seen.clear()
      val t0 = System.nanoTime()
      val began = SystemClock.uptimeMillis()
      text.forEachIndexed { i, ch ->
        val due = began + i * gap
        SystemClock.sleep((due - SystemClock.uptimeMillis()).coerceAtLeast(0))
        keys.getEvents(charArrayOf(ch)).forEach { inst.uiAutomation.injectInputEvent(it, false) }
      }
      SystemClock.sleep(2_500)
      val kept = shown("outline_query")
      val spans = tape.since(t0)
      out(
        "gap=$gap typed=${text.length} kept=${kept?.length} stored=${vm.outlineQuery.value.length} queries=${QueryTape.seen.size} busy=%.0f longest=%.0f text='$kept'"
          .format(Locale.US, spans.sumOf { it[1] - it[0] } / 1e6, (spans.maxOfOrNull { it[1] - it[0] } ?: 0) / 1e6)
      )
      echoes.clear()
    }
    stop.set(true)
  }

  private fun secrets() {
    val store = SecretStore(ctx)
    val value = "secret_" + "x".repeat(43)
    bench("write") { store.write("r3_probe", value) }
    bench("read") { store.read("r3_probe") }
    store.delete("r3_probe")
    runBlocking {
      repo.writeSetting(SettingKeys.NOTION_TOKEN, value)
      bench("readSettingSecret") { repo.readSetting(SettingKeys.NOTION_TOKEN) }
      bench("readSettingPlain") { repo.readSetting(SettingKeys.THEME_MODE) }
      reset("Home", null)
      repo.writeSetting(SettingKeys.NOTION_TOKEN, value)
      launch()
      SystemClock.sleep(4_000)
      act("openSettings") { click("open_settings") }
      act("saveTokenWithSettingsOpen") { Thread { runBlocking { repo.writeSetting(SettingKeys.NOTION_TOKEN, value + "y") } }.start() }
      repo.writeSetting(SettingKeys.NOTION_TOKEN, "")
    }
  }

  private fun widget() {
    runBlocking {
      reset("Home", null)
      seedTasks(n)
      val id = plans.observeActiveBoardId().first() ?: db.planDao().getBoards().first().id
      bench("widgetReads") {
        repo.eventsInRangeOnce(today, today + DAY)
        plans.observeItems(id).first().associate { it.id to it.title }
        plans.observeBlocks(id).first()
      }
    }
  }

  private fun backup() {
    runBlocking {
      reset("Home", null)
      seedTasks(n)
    }
    val manager = BackupManager(ctx)
    var bytes = ByteArray(0)
    val a0 = allocated()
    bench("export", reps = 3, warm = 1) { bytes = manager.exportBackup() }
    out("exportAllocMb=%.1f file=${bytes.size}".format(Locale.US, (allocated() - a0) / 4e6))
    try {
      bench("preview", reps = 3, warm = 1) { manager.previewBackup(bytes) }
      bench("restore", reps = 3, warm = 1) { manager.restoreBackup(bytes) }
    } catch (e: Exception) {
      out("THREW ${e.javaClass.simpleName} ${e.message}")
    }
  }

  private fun idle() {
    runBlocking {
      reset("Home", null)
      db.eventDao().insertEvents((0 until n).map(::event))
      seedTasks(200)
    }
    launch()
    SystemClock.sleep(8_000)
    watch("idleForeground", 90)
    inst.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
    SystemClock.sleep(8_000)
    watch("idleBackground", 90)
  }

  private fun watch(name: String, seconds: Int) {
    QueryTape.seen.clear()
    val a0 = allocated()
    val cpu = android.os.Process.getElapsedCpuTime()
    val t0 = System.nanoTime()
    SystemClock.sleep(seconds * 1_000L)
    val spans = tape.since(t0)
    out(
      "$name seconds=$seconds queries=${QueryTape.seen.size} cpuMs=${android.os.Process.getElapsedCpuTime() - cpu} busy=%.0f messages=${spans.size} allocMb=%.1f"
        .format(Locale.US, spans.sumOf { it[1] - it[0] } / 1e6, (allocated() - a0) / 1e6)
    )
  }

  private fun soak() {
    runBlocking {
      reset("Home", null)
      db.eventDao().insertEvents((0 until n).map(::event))
      seedTasks(200)
    }
    val vm = launch()
    SystemClock.sleep(6_000)
    out("soak round=0 heap=%.1f native=%.1f".format(Locale.US, heapMb(), Debug.getNativeHeapAllocatedSize() / 1e6))
    val tabs = listOf("tab_Calendar", "tab_Plan", "tab_Home")
    repeat(5) { round ->
      repeat(20) { i ->
        inst.runOnMainSync {
          vm.shiftDay(if (i % 2 == 0) 1 else -1)
          click(tabs[i % 3])
          vm.moveEvent(event(0), if (i % 2 == 0) "Doing" else "To Do")
        }
        SystemClock.sleep(700)
      }
      out("soak round=${round + 1} heap=%.1f native=%.1f".format(Locale.US, heapMb(), Debug.getNativeHeapAllocatedSize() / 1e6))
    }
  }

  private fun columns() {
    runBlocking {
      reset("Home", null)
      db.eventDao().insertEvents((0 until n).map(::event))
      val t = System.nanoTime()
      val result =
        try {
          "ok " + repo.renameColumnWithUndo("To Do", "Later").value
        } catch (e: Throwable) {
          "THREW ${e.javaClass.simpleName}: ${e.message?.take(160)}"
        }
      val row = db.openHelper.readableDatabase.query("SELECT MAX(LENGTH(beforeJson) + LENGTH(afterJson)) FROM plan_mutations").use { it.moveToFirst(); it.getLong(0) }
      out("renameColumn rowBytes=$row ms=%.0f $result".format(Locale.US, (System.nanoTime() - t) / 1e6))
    }
  }

  /** Notion answers from inside the app: [n] rows of about 2.4 KB, [d] ms a call, then a call that is dropped. */
  private fun notion() {
    var calls = 0
    var bytes = 0L
    var dropAt = -1
    val rows = org.json.JSONArray()
    repeat(100) { i ->
      rows.put(
        org.json.JSONObject(
          """{"object":"page","id":"PAGEID$i","created_time":"2026-01-01T00:00:00.000Z","last_edited_time":"2026-01-01T00:00:00.000Z",
          "parent":{"type":"data_source_id","data_source_id":"x"},"url":"https://www.notion.so/x","properties":{
          "Name":{"id":"title","type":"title","title":[{"type":"text","text":{"content":"Ship the thing $i"},"annotations":{"bold":false,"italic":false,"color":"default"},"plain_text":"Ship the thing $i"}]},
          "Date":{"id":"a","type":"date","date":{"start":"2026-12-${"%02d".format(1 + i % 28)}","end":null,"time_zone":null}},
          "Status":{"id":"b","type":"status","status":{"id":"1","name":"In progress","color":"blue"}},
          "Notes":{"id":"c","type":"rich_text","rich_text":[{"type":"text","text":{"content":"${text(i).take(1400)}"},"plain_text":"${text(i).take(1400)}"}]}}}"""
        )
      )
    }
    val pages = (n + 99) / 100
    com.example.data.api.NotionClient.client =
      okhttp3.OkHttpClient.Builder()
        .addInterceptor { chain ->
          SystemClock.sleep(d.toLong())
          val call = calls++
          if (call == dropAt) throw java.io.IOException("connection dropped")
          val body =
            if (call == 0) """{"object":"database","data_sources":[{"id":"ds"}]}"""
            else """{"results":${rows.toString().replace("PAGEID", "p$call-")},"has_more":${call < pages},"next_cursor":"c$call"}"""
          bytes += body.length
          okhttp3.Response.Builder()
            .request(chain.request())
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(okhttp3.ResponseBody.create(null, body))
            .build()
        }
        .build()
    runBlocking {
      reset("Home", null)
      repo.writeSetting(SettingKeys.DEVICE_CALENDAR_ENABLED, "false")
      repo.writeSetting(SettingKeys.NOTION_TOKEN, "t")
      repo.writeSetting(SettingKeys.NOTION_DB_ID, "ds")
      repo.writeSetting(SettingKeys.NOTION_ENABLED, "true")
      for (drop in listOf(-1, -1, -1, pages - 1)) {
        calls = 0
        bytes = 0
        dropAt = drop
        val cpu = android.os.Process.getElapsedCpuTime()
        val t = System.nanoTime()
        val outcome = repo.syncSchedules(today - 7 * DAY, today + 30 * DAY)
        out(
          "notionSync drop=$drop ms=%.0f cpu=${android.os.Process.getElapsedCpuTime() - cpu} calls=$calls bytes=$bytes written=${outcome.eventCount} completed=${outcome.completed} ${outcome.warnings}"
            .format(Locale.US, (System.nanoTime() - t) / 1e6)
        )
      }
      repo.writeSetting(SettingKeys.NOTION_ENABLED, "false")
    }
  }

  // --- driving ---------------------------------------------------------------------------------

  private fun grant(permission: String) {
    inst.uiAutomation
      .executeShellCommand("pm grant ${ctx.packageName} android.permission.$permission")
      .let { fd -> ParcelFileDescriptor.AutoCloseInputStream(fd).use { s -> s.readBytes() } }
  }

  private fun launch(): BriefingViewModel {
    ViewRootForTest.onViewCreatedCallback = { roots += it }
    val scenario = ActivityScenario.launch<MainActivity>(Intent(ctx, MainActivity::class.java))
    var vm: BriefingViewModel? = null
    scenario.onActivity { vm = ViewModelProvider(it)[BriefingViewModel::class.java] }
    inst.runOnMainSync { Looper.getMainLooper().setMessageLogging(tape) }
    return vm!!
  }

  private fun waitFor(what: String, seconds: Int = 60, done: () -> Boolean) {
    val end = SystemClock.uptimeMillis() + seconds * 1_000L
    while (!done()) {
      if (SystemClock.uptimeMillis() > end) {
        out("GAVE_UP waiting for $what")
        return
      }
      SystemClock.sleep(5)
    }
  }

  private fun all(node: SemanticsNode): Sequence<SemanticsNode> =
    sequenceOf(node) + node.children.asSequence().flatMap(::all)

  private fun node(tag: String): SemanticsNode? =
    roots.toList().asReversed().asSequence()
      .filter { it.view.isAttachedToWindow }
      .flatMap { all(it.semanticsOwner.unmergedRootSemanticsNode) }
      .firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag }

  private fun find(tag: String): SemanticsNode? {
    var found: SemanticsNode? = null
    inst.runOnMainSync { found = node(tag) }
    return found
  }

  private fun shown(tag: String): String? {
    var text: String? = null
    inst.runOnMainSync { text = node(tag)?.config?.getOrNull(SemanticsProperties.EditableText)?.text }
    return text
  }

  /** Runs on the main thread. */
  private fun click(tag: String): Boolean {
    val done = node(tag)?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() ?: false
    if (!done) out("CLICK_MISSED $tag")
    return done
  }

  private fun tap(tag: String) {
    waitFor(tag, 10) { find(tag) != null }
    inst.runOnMainSync { click(tag) }
    SystemClock.sleep(1_200)
  }

  private fun act(name: String, block: () -> Unit) {
    QueryTape.seen.clear()
    val a0 = allocated()
    val t0 = System.nanoTime()
    inst.runOnMainSync(block)
    settle(name, t0, a0)
  }

  /** Until neither the main thread nor the database has done anything for 600 ms. */
  private fun settle(name: String, t0: Long, a0: Long) {
    val cpu = android.os.Process.getElapsedCpuTime()
    val deadline = SystemClock.uptimeMillis() + 90_000
    var quiet = SystemClock.uptimeMillis()
    var seen = QueryTape.seen.size
    while (SystemClock.uptimeMillis() < deadline) {
      SystemClock.sleep(20)
      val t = SystemClock.uptimeMillis()
      val busy =
        tape.running() ||
          tape.since(System.nanoTime() - 50_000_000L).any { it[1] - it[0] > 8_000_000L }
      val queries = QueryTape.seen.size
      if (busy || queries != seen) quiet = t
      seen = queries
      if (t - quiet > 600) break
    }
    val spans = tape.since(t0)
    val end = spans.filter { it[1] - it[0] > 2_000_000L }.maxOfOrNull { it[1] } ?: t0
    val statements = QueryTape.seen.toList().filter { it.first >= t0 }
    out(
      "$name settled=%.0f busy=%.0f longest=%.0f cpu=%d allocMb=%.1f queries=%d settingReads=%d eventReads=%d"
        .format(
          Locale.US,
          (end - t0) / 1e6,
          spans.sumOf { it[1] - it[0] } / 1e6,
          (spans.maxOfOrNull { it[1] - it[0] } ?: 0L) / 1e6,
          android.os.Process.getElapsedCpuTime() - cpu,
          (allocated() - a0) / 1e6,
          statements.size,
          statements.count { it.second.startsWith("SELECT * FROM system_settings") },
          statements.count { it.second.startsWith("SELECT") && "briefing_events" in it.second },
        )
    )
  }

  // --- seeding ---------------------------------------------------------------------------------

  private fun text(i: Int): String {
    val line = "Join the meeting $i https://meet.example/abc-defg-hij or dial in. Agenda: status, risks, next steps. "
    return line.repeat(d / line.length + 1).take(d)
  }

  private fun event(i: Int): BriefingEvent {
    val start = today - (i / 10) * DAY + (8 + i % 10) * 3_600_000L
    return BriefingEvent(
      id = "device_${100_000 + i}",
      title = "Meeting $i",
      startTime = start,
      endTime = start + 1_800_000L,
      source = EventSource.GOOGLE,
      description = text(i),
      isDeadline = false,
      isUrgent = false,
      kanbanBoard = SettingKeys.DEFAULT_BOARD,
    )
  }

  private suspend fun reset(destination: String, view: String?) {
    plans.ensureCatalog()
    val s = db.openHelper.writableDatabase
    listOf("plan_mutations", "plan_dependencies", "plan_blocks", "plan_items", "briefing_events")
      .forEach { s.execSQL("DELETE FROM $it") }
    repo.writeSetting(SettingKeys.HOME_DESTINATION, destination)
    if (view != null) repo.writeSetting(SettingKeys.PLAN_VIEW, view)
    // Nothing syncs behind the measurement's back.
    repo.writeSetting(SettingKeys.LAST_SYNC_AT, System.currentTimeMillis().toString())
    repo.writeSetting(SettingKeys.PLAN_OUTLINE_QUERY, "")
  }

  private suspend fun seedTasks(count: Int) {
    val board = db.planDao().getBoards().first { it.isDefault }
    db.withTransaction {
      for (i in 0 until count) {
        db.planDao()
          .insertItem(
            PlanItem(
              id = "r3_i%06d".format(i),
              boardId = board.id,
              title = "Task $i: prepare the quarterly review",
              notes = "Notes for task $i, long enough to be realistic.",
              rank = (i + 1) * 1_000L,
              effortMinutes = 45,
              createdAt = 1L + i,
              updatedAt = 1L + i,
            )
          )
        db.planDao()
          .insertBlock(
            PlanBlock(
              id = "r3_b%06d".format(i),
              planItemId = "r3_i%06d".format(i),
              startAt = today + (i % 50) * 3_600_000L,
              endAt = today + (i % 50) * 3_600_000L + 2_700_000L,
              createdAt = 1,
              updatedAt = 1,
            )
          )
      }
    }
  }

  private companion object {
    const val DAY = 86_400_000L
  }
}
