package com.example

import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.FrameMetrics
import android.view.Window
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.core.ScheduleAnalysis
import com.example.data.database.AppDatabase
import com.example.data.model.PlanBlock
import com.example.data.model.PlanBoard
import com.example.data.model.PlanItem
import com.example.data.prefs.SettingKeys
import com.example.data.repository.BriefingRepository
import com.example.data.repository.PlanRepository
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Measurement branch only: is the map still working after the font scale changes, and on what? */
@RunWith(AndroidJUnit4::class)
class FontScaleLoopBench {
  private val rule = createEmptyComposeRule()

  /** The compose rule replaces the app's clock, so one mode runs with no rule at all. */
  @get:Rule
  val maybeRule =
    org.junit.rules.TestRule { base, description ->
      if (description.methodName == "bare") base else rule.apply(base, description)
    }

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context
    get() = instrumentation.targetContext

  private val args = InstrumentationRegistry.getArguments()
  private val scale = args.getString("scale", "2.0")
  private val page = args.getString("page", "true") == "true"
  private val label = args.getString("label", "?")

  private val frames = AtomicInteger()
  private val writes = ConcurrentHashMap<String, AtomicInteger>()
  private val stacks = ConcurrentHashMap<String, AtomicInteger>()

  private fun say(text: String) {
    Log.i("FSLOOP", "$label $text")
  }

  private fun shell(command: String) {
    val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
    FileInputStream(descriptor.fileDescriptor).use { it.readBytes() }
  }

  private fun mainCpuMs(): Long {
    val stat = File("/proc/self/task/${Process.myPid()}/stat").readText().substringAfterLast(')')
    val fields = stat.trim().split(' ')
    return (fields[11].toLong() + fields[12].toLong()) * 10
  }

  private fun recompositions(): Long =
    Recomposer.runningRecomposers.value.sumOf { it.changeCount }

  private fun watch(from: String) {
    Snapshot.registerApplyObserver { changed, _ ->
      changed.forEach { state ->
        val name = state.toString().replace(Regex("@[0-9a-f]+"), "").take(150)
        writes.getOrPut(name) { AtomicInteger() }.incrementAndGet()
      }
    }
    Thread {
        while (true) {
          Thread.sleep(15)
          val trace = Looper.getMainLooper().thread.stackTrace
          val key =
            if (trace.any { it.methodName == "nativePollOnce" }) "idle"
            else
              trace
                .filter { it.className.startsWith("com.example") || it.className.startsWith("androidx") }
                .filterIndexed { index, _ -> index < 5 || index % 12 == 0 }
                .take(12)
                .joinToString("<") { it.className.substringAfterLast('.') + "." + it.methodName }
          stacks.getOrPut(key) { AtomicInteger() }.incrementAndGet()
        }
      }
      .apply { isDaemon = true }
      .start()
    say("watching from $from")
  }

  private fun report(name: String, forMs: Long) {
    writes.clear()
    stacks.clear()
    val cpu = mainCpuMs()
    val drawn = frames.get()
    val changes = recompositions()
    Thread.sleep(forMs)
    say(
      "$name window=${forMs}ms mainCpu=${mainCpuMs() - cpu}ms frames=${frames.get() - drawn} " +
        "recompositions=${recompositions() - changes} " +
        "pending=${Recomposer.runningRecomposers.value.map { "${it.state}/${it.hasPendingWork}" }}"
    )
    describeRoots(name)
    writes.entries.sortedByDescending { it.value.get() }.take(8).forEach {
      say("$name   write x${it.value.get()} ${it.key}")
    }
    stacks.entries.sortedByDescending { it.value.get() }.take(6).forEach {
      say("$name   stack x${it.value.get()} ${it.key}")
    }
  }

  private fun countFrames() {
    val thread = HandlerThread("frames").apply { start() }
    val listener =
      Window.OnFrameMetricsAvailableListener { _, _: FrameMetrics, _ -> frames.incrementAndGet() }
    val app = context.applicationContext as android.app.Application
    app.registerActivityLifecycleCallbacks(
      object : android.app.Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) {
          roots.add("#${roots.size}@${a.resources.configuration.fontScale}" to a)
          say("activity created fontScale=${a.resources.configuration.fontScale}")
        }

        override fun onActivityStarted(a: android.app.Activity) = Unit

        override fun onActivityResumed(a: android.app.Activity) {
          a.window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
        }

        override fun onActivityPaused(a: android.app.Activity) = Unit

        override fun onActivityStopped(a: android.app.Activity) = Unit

        override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) = Unit

        override fun onActivityDestroyed(a: android.app.Activity) = say("activity destroyed")
      }
    )
  }

  /** No test rule: the app runs on its own clock, as it does in a hand. */
  @Test
  fun bare() {
    countFrames()
    seed()
    // Asked for early: this is what makes Compose publish its nodes.
    instrumentation.uiAutomation
    val intent =
      Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_DESTINATION, "Plan")
    ActivityScenario.launch<MainActivity>(intent)
    Thread.sleep(6_000)
    if (find("isn't responding") != null) press("Wait")
    say("bare-start-on-map=${find("Row 0001") != null}")
    if (page) press("Full map")
    Thread.sleep(4_000)
    watch("bare")
    say("bare-page=${find("Full map") == null} on-map=${find("Row 0001") != null}")
    report("bare-before", 5_000)
    shell("settings put system font_scale $scale")
    Thread.sleep(5_000)
    report("bare-after", 8_000)
    say("bare-on-map=${find("Row 0001") != null}")
    shell("settings put system font_scale 1.0")
    Thread.sleep(2_000)
    say("bare done")
  }

  /** The way the behaviour test does it. */
  @Test
  fun ruled() {
    countFrames()
    seed()
    val intent =
      Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_DESTINATION, "Plan")
    ActivityScenario.launch<MainActivity>(intent)
    val bar = hasTestTag("plan_gantt_item") and hasContentDescription("Row 0001", substring = true)
    rule.waitUntil(30_000) { rule.onAllNodes(bar).fetchSemanticsNodes().isNotEmpty() }
    if (page) {
      rule.onNodeWithTag("gantt_open_focus").performClick()
      rule.waitUntil(30_000) {
        rule.onAllNodes(hasTestTag("gantt_exit_focus")).fetchSemanticsNodes().isNotEmpty()
      }
    }
    rule.waitForIdle()
    watch("ruled")
    val begun = System.currentTimeMillis()
    Thread {
        Thread.sleep(6_000)
        report("ruled-waiting", 8_000)
        Thread.sleep(12_000)
        report("ruled-late", 5_000)
        say("ruled HUNG")
        shell("settings put system font_scale 1.0")
        Process.killProcess(Process.myPid())
      }
      .start()
    shell("settings put system font_scale $scale")
    if (args.getString("direct", "false") == "false") {
      rule.waitForIdle()
      Thread.sleep(1_500)
    } else {
      Thread.sleep(5_000)
    }
    rule.waitForIdle()
    say("ruled IDLE after ${System.currentTimeMillis() - begun}ms")
    shell("settings put system font_scale 1.0")
    Process.killProcess(Process.myPid())
  }

  /** Compose does not answer the framework's own search by text, so this walks the nodes. */
  private fun find(
    text: String,
    from: AccessibilityNodeInfo? = instrumentation.uiAutomation.rootInActiveWindow,
  ): AccessibilityNodeInfo? {
    if (from == null) return null
    if ("${from.text}|${from.contentDescription}".contains(text)) return from
    return (0 until from.childCount).firstNotNullOfOrNull { find(text, from.getChild(it) ?: return@firstNotNullOfOrNull null) }
  }

  private fun press(text: String) {
    var node: AccessibilityNodeInfo? = null
    repeat(20) {
      if (node == null) {
        node = find(text)
        if (node == null) Thread.sleep(500)
      }
    }
    if (node == null) say("not found '$text' on: ${words(instrumentation.uiAutomation.rootInActiveWindow).take(30)}")
    while (node?.isClickable == false) node = node?.parent
    say("press '$text' ${node?.performAction(AccessibilityNodeInfo.ACTION_CLICK)}")
  }

  private fun words(node: AccessibilityNodeInfo?): List<String> =
    if (node == null) listOf("(no window)")
    else
      listOfNotNull(node.text?.toString(), node.contentDescription?.toString()) +
        (0 until node.childCount).flatMap { words(node.getChild(it)).filter { word -> word != "(no window)" } }

  private val roots = java.util.concurrent.CopyOnWriteArrayList<Pair<String, android.app.Activity>>()

  /** What the compose rule is waiting for: which screens still say they have layout to do. */
  private fun describeRoots(name: String) {
    instrumentation.runOnMainSync {
      roots.forEach { (id, activity) ->
        val views = ArrayDeque<android.view.View>(listOf(activity.window.decorView))
        while (views.isNotEmpty()) {
          val view = views.removeFirst()
          if (view is androidx.compose.ui.platform.ViewRootForTest) {
            say(
              "$name   root $id destroyed=${activity.isDestroyed} attached=${view.isAttachedToWindow} " +
                "resumed=${view.isLifecycleInResumedState} pendingLayout=${view.hasPendingMeasureOrLayout} " +
                "size=${view.width}x${view.height}"
            )
          }
          if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) views.add(view.getChildAt(i))
          }
        }
      }
    }
  }

  private fun seed() {
    val planRepository = PlanRepository(context)
    val settings = BriefingRepository(context)
    val database = AppDatabase.getDatabase(context)
    runBlocking {
      planRepository.ensureCatalog()
      val now = System.currentTimeMillis()
      val at = ScheduleAnalysis.startOfDay(now) + 10 * 3_600_000L
      if (database.planDao().getBoard("fsloop") == null) {
        database.withTransaction {
          val dao = database.planDao()
          dao.insertBoard(
            PlanBoard(
              id = "fsloop",
              name = "Loop",
              nameKey = "loop",
              rank = dao.maxBoardRank() + 10_000L,
              createdAt = now,
              updatedAt = now,
            )
          )
          for (n in 1..60) {
            dao.insertItem(
              PlanItem(
                id = "fs_t$n",
                boardId = "fsloop",
                title = "Row %04d fsloop".format(n),
                rank = n * 1_000L,
                effortMinutes = 60,
                createdAt = now,
                updatedAt = now,
              )
            )
            dao.insertBlock(
              PlanBlock(
                id = "fs_b$n",
                planItemId = "fs_t$n",
                startAt = at,
                endAt = at + 3_600_000L,
                createdAt = now,
                updatedAt = now,
              )
            )
          }
        }
        planRepository.addDependency("fs_t3", "fs_t6")
        planRepository.addDependency("fs_t45", "fs_t48")
      }
      settings.writeSetting(SettingKeys.ACTIVE_PLAN_BOARD_ID, "fsloop")
      settings.writeSetting(SettingKeys.PLAN_VIEW, "Gantt")
      settings.writeSetting(SettingKeys.GANTT_RANGE_DAYS, "7")
    }
  }
}
