package com.example

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.core.PlanProposal
import com.example.data.database.AppDatabase
import com.example.data.model.BriefingEvent
import com.example.data.model.EventSource
import com.example.data.model.PlanBlock
import com.example.data.model.PlanBoard
import com.example.data.model.PlanDependency
import com.example.data.model.PlanDependencyType
import com.example.data.model.PlanItem
import com.example.data.model.PlanItemSchedule
import com.example.data.repository.PlanBlockInput
import com.example.data.repository.PlanRepository
import com.example.data.repository.PlanUndoStatus
import com.example.data.repository.WorkingCalendarMapper
import kotlin.random.Random
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Applying a plan reads the board once instead of once per proposal. These hold it to the answer it
 * gave when it saved the blocks one at a time, which [PlanRepository.saveBlock] still does.
 */
@RunWith(AndroidJUnit4::class)
class PlanApplyProposalsInstrumentedTest {
  private lateinit var database: AppDatabase
  private lateinit var repository: PlanRepository

  @Before
  fun openDatabase() = runBlocking {
    database =
      Room.inMemoryDatabaseBuilder(
          InstrumentationRegistry.getInstrumentation().targetContext,
          AppDatabase::class.java,
        )
        .build()
    repository = PlanRepository(database)
    val weekdays = WorkingCalendarMapper.defaultSchedule(timeZoneId = "UTC", now = 1L)
    database.planDao().insertWorkSchedule(weekdays.schedule)
    database.planDao().insertWorkScheduleWindows(weekdays.windows)
    // Mondays only, and an hour clear either side of a commitment.
    val mondays = weekdays.windows.first().copy(id = "mondays-window", scheduleId = "mondays")
    database
      .planDao()
      .insertWorkSchedule(
        weekdays.schedule.copy(
          id = "mondays",
          name = "Mondays",
          nameKey = "mondays",
          isDefault = false,
          bufferMinutes = 60,
        )
      )
    database.planDao().insertWorkScheduleWindows(listOf(mondays))
  }

  @After fun closeDatabase() = database.close()

  @Test
  fun aBatchIsJudgedExactlyAsItsBlocksWouldBeOneAtATime() = runBlocking {
    var applied = 0
    val refusals = mutableSetOf<String>()
    repeat(120) { seed ->
      val single = "single-$seed-"
      val batch = "batch-$seed-"
      seedRandomBoard(Random(seed), single)
      seedRandomBoard(Random(seed), batch)
      val proposals = randomProposals(Random(seed + 10_000))
      val before = shape(batch)

      val expected = saveOneAtATime(single, proposals.map { it.copy(itemId = single + it.itemId) })
      val result = runCatching {
        repository.applyPlanProposals(proposals.map { it.copy(itemId = batch + it.itemId) }, batch)
      }

      assertEquals(
        "seed $seed",
        expected,
        result.exceptionOrNull()?.let { requireNotNull(it.message).replace(batch, "") },
      )
      if (expected == null) {
        applied++
        assertEquals("seed $seed", shape(single), shape(batch))
        assertEquals("seed $seed", 1, database.planDao().countPlanMutationsForBoard(batch))
        val undo = repository.undoMutation(requireNotNull(result.getOrThrow().mutationId))
        assertEquals("seed $seed", PlanUndoStatus.UNDONE, undo.status)
      } else {
        refusals += expected.replace(Regex("[0-9]+"), "#")
        assertEquals("seed $seed", 0, database.planDao().countPlanMutationsForBoard(batch))
      }
      // Refused or undone, the schedule is what it was before.
      assertEquals("seed $seed", before, shape(batch))
    }
    assertTrue("only $applied plans were applied", applied >= 10)
    assertTrue("only these refusals were compared: $refusals", refusals.size >= 6)
  }

  @Test
  fun everyRefusalNamesItsReasonAndWritesNothing() = runBlocking {
    board("plan")
    board("other")
    listOf("fine", "busy", "assigned").forEach { item("plan", it) }
    item("plan", "locked") { it.copy(locked = true) }
    item("plan", "archived") { it.copy(archivedAt = 5L) }
    item("plan", "milestone") { it.copy(isMilestone = true) }
    item("other", "elsewhere")
    database.planDao().insertPlanItemSchedule(PlanItemSchedule("assigned", "mondays", 1L, 1L))
    event("standup", "plan", hour(34), hour(35))
    event("instant", "plan", hour(58), hour(58))
    event("not-this-plan", "other", hour(9), hour(17))

    val refused =
      listOf(
        proposal("missing", 10) to "A proposed task is unavailable",
        proposal("elsewhere", 10) to "A proposal crossed Plans",
        proposal("locked", 10) to "is locked or gone, so its proposal was not applied",
        proposal("archived", 10) to "is locked or gone, so its proposal was not applied",
        PlanProposal("busy", hour(11), hour(10), "") to "A plan block must end after it starts",
        // Backwards wins over milestone, as it does for a single block.
        PlanProposal("milestone", hour(11), hour(10), "") to "A plan block must end after it starts",
        proposal("milestone", 10) to "Milestones are points in time and cannot carry duration blocks",
        proposal("busy", 34) to "60 minutes overlap a fixed calendar commitment.",
        proposal("busy", 18) to "60 minutes fall outside configured working time.",
        // Tuesday is a working day, but not on this task's own schedule.
        proposal("assigned", 36) to "60 minutes fall outside configured working time.",
        // A commitment with no length cannot be reasoned about, so it still refuses the time over it.
        PlanProposal("busy", hour(57) + 30 * MINUTE, hour(58) + 30 * MINUTE, "") to
          "A working interval must end after it starts",
      )
    // Valid work both before and after the refusal, so a partial write would show.
    val around = listOf(proposal("fine", 9), proposal("fine", 81))
    refused.forEach { (bad, reason) ->
      val message =
        runCatching { repository.applyPlanProposals(around + bad, "plan") }.exceptionOrNull()?.message
      assertTrue("$bad: expected \"$reason\" but was \"$message\"", message.orEmpty().endsWith(reason))
      assertTrue("$bad", database.planDao().getBlocksForBoard("plan").isEmpty())
      assertEquals("$bad", 0, database.planDao().countPlanMutationsForBoard("plan"))
    }

    assertEquals(2, repository.applyPlanProposals(around, "plan").value.size)
    assertEquals(
      "There is nothing to apply",
      runCatching { repository.applyPlanProposals(emptyList(), "plan") }.exceptionOrNull()?.message,
    )
    assertEquals(
      "That Plan is unavailable",
      runCatching { repository.applyPlanProposals(around, "gone") }.exceptionOrNull()?.message,
    )
  }

  @Test
  fun anAssignedSchedulesBufferCountsAndAnArchivedScheduleFailsClosed() = runBlocking {
    board("plan")
    item("plan", "default")
    item("plan", "assigned")
    database.planDao().insertPlanItemSchedule(PlanItemSchedule("assigned", "mondays", 1L, 1L))
    event("lunch", "plan", hour(12), hour(13))

    // Back to back with lunch is fine by default, and too close on the schedule that asks for room.
    repository.applyPlanProposals(listOf(proposal("default", 13)), "plan")
    assertEquals(
      "The configured buffer around a fixed commitment leaves too little free time.",
      runCatching { repository.applyPlanProposals(listOf(proposal("assigned", 13)), "plan") }
        .exceptionOrNull()
        ?.message,
    )
    repository.applyPlanProposals(listOf(proposal("assigned", 14)), "plan")

    val mondays = requireNotNull(database.planDao().getWorkSchedule("mondays"))
    database.planDao().updateWorkSchedule(mondays.copy(archivedAt = 5L))
    assertEquals(
      "The assigned working schedule is unavailable",
      runCatching { repository.applyPlanProposals(listOf(proposal("assigned", 15)), "plan") }
        .exceptionOrNull()
        ?.message,
    )
  }

  @Test
  fun severalBlocksForOneTaskFollowItsExistingOnesInTimeOrder() = runBlocking {
    board("plan")
    item("plan", "split")
    database.planDao().insertBlock(block("existing", "split", 9).copy(position = 4))

    val applied =
      repository.applyPlanProposals(listOf(proposal("split", 15), proposal("split", 11)), "plan")

    assertEquals(listOf(hour(11) to 5, hour(15) to 6), applied.value.map { it.startAt to it.position })
    val history = database.planDao().observePlanMutations("plan", 10).first().single()
    assertEquals(applied.mutationId, history.id)
    assertEquals(PlanUndoStatus.UNDONE, repository.undoLatest("plan").status)
    assertEquals(listOf("existing"), database.planDao().getBlocksForBoard("plan").map { it.id })
  }

  /** More rows than the 999 values Android 7's SQLite will bind to one statement. */
  @Test
  fun aPlanLargerThanSqlitesVariableLimitIsStillOneUndoableEntry() = runBlocking {
    val count = 1_100
    board("plan")
    database.withTransaction { repeat(count) { item("plan", "task-$it") } }

    val applied =
      repository.applyPlanProposals((0 until count).map { proposal("task-$it", 9 + it % 8) }, "plan")

    assertEquals(count, database.planDao().getBlocksForBoard("plan").size)
    assertEquals(1, database.planDao().countPlanMutationsForBoard("plan"))
    assertEquals(
      PlanUndoStatus.UNDONE,
      repository.undoMutation(requireNotNull(applied.mutationId)).status,
    )
    assertTrue(database.planDao().getBlocksForBoard("plan").isEmpty())
  }

  /** The old algorithm: each block validated against a fresh read. Returns the first refusal. */
  private suspend fun saveOneAtATime(prefix: String, proposals: List<PlanProposal>): String? =
    runCatching {
        proposals.sortedBy(PlanProposal::startAt).forEach { proposal ->
          repository.saveBlock(
            PlanBlockInput(
              planItemId = proposal.itemId,
              startAt = proposal.startAt,
              endAt = proposal.endAt,
            )
          )
        }
      }
      .exceptionOrNull()
      ?.let { requireNotNull(it.message).replace(prefix, "") }

  /** Every ID carries the board's name, so two boards from one seed are twins. */
  private suspend fun seedRandomBoard(random: Random, board: String) {
    board(board)
    database.withTransaction {
      repeat(TASKS) { index ->
        item(board, "${board}t$index") {
          it.copy(
            parentId = if (index > 0 && random.nextInt(3) == 0) "${board}t${index - 1}" else null,
            isMilestone = index == 0 && random.nextInt(4) == 0,
            dueAt = hour(random.nextInt(9, 40)),
          )
        }
        if (random.nextInt(5) == 0) {
          database
            .planDao()
            .insertPlanItemSchedule(PlanItemSchedule("${board}t$index", "mondays", 1L, 1L))
        }
      }
      repeat(random.nextInt(0, 4)) { index ->
        database
          .planDao()
          .insertBlock(
            block("${board}b$index", "${board}t${random.nextInt(TASKS)}", workingHour(random))
              .copy(position = index)
          )
      }
      // Archived work keeps its blocks and links; neither may count, or poison the check.
      if (random.nextInt(3) == 0) {
        item(board, "${board}archived") { it.copy(archivedAt = 5L) }
        database.planDao().insertBlock(block("${board}old", "${board}archived", 9))
      }
      val links =
        (0 until TASKS)
          .flatMap { from -> (from + 1 until TASKS).map { from to it } }
          .shuffled(random)
          .take(random.nextInt(0, 5))
      links.forEachIndexed { index, (from, to) ->
        link(board, "d$index", from, to) {
          it.copy(
            type = PlanDependencyType.All.random(random),
            lagMinutes = listOf(0, 60, -60).random(random),
          )
        }
      }
      when (random.nextInt(12)) {
        0 -> database.planDao().insertBlock(block("${board}broken", "${board}t1", 9).copy(endAt = 0L))
        1 -> {
          link(board, "back", 5, 4)
          if ((4 to 5) !in links) link(board, "forth", 4, 5)
        }
      }
      repeat(random.nextInt(0, 3)) { index ->
        val start = hour(workingHour(random)) + (index + 1) * 10 * MINUTE
        event("${board}e$index", board, start, start + 30 * MINUTE)
      }
    }
  }

  private fun randomProposals(random: Random): List<PlanProposal> =
    List(random.nextInt(1, 6)) {
      val start = hour(if (random.nextInt(12) == 0) 18 else workingHour(random))
      val length = if (random.nextInt(12) == 0) 5 * MINUTE else 60 * MINUTE
      PlanProposal("t${random.nextInt(TASKS)}", start, start + length, "")
    }

  private fun workingHour(random: Random) = 24 * random.nextInt(0, 3) + random.nextInt(9, 17)

  /** What a person would see of a board's schedule, without the IDs that differ between twins. */
  private suspend fun shape(board: String) =
    database.planDao().getBlocksForBoard(board).map {
      listOf(it.planItemId.removePrefix(board), it.startAt, it.endAt, it.position, it.locked)
    }.toSet()

  private suspend fun board(id: String) =
    database
      .planDao()
      .insertBoard(PlanBoard(id = id, name = id, nameKey = id, rank = 1L, createdAt = 1L, updatedAt = 1L))

  private suspend fun item(board: String, id: String, change: (PlanItem) -> PlanItem = { it }) =
    database
      .planDao()
      .insertItem(
        change(
          PlanItem(
            id = id,
            boardId = board,
            title = "Task",
            rank = 1L,
            effortMinutes = 60,
            createdAt = 1L,
            updatedAt = 1L,
          )
        )
      )

  private suspend fun link(
    board: String,
    id: String,
    from: Int,
    to: Int,
    change: (PlanDependency) -> PlanDependency = { it },
  ) =
    database
      .planDao()
      .insertDependency(
        change(
          PlanDependency(
            id = board + id,
            boardId = board,
            predecessorId = "${board}t$from",
            successorId = "${board}t$to",
            createdAt = 1L,
            updatedAt = 1L,
          )
        )
      )

  private suspend fun event(id: String, board: String, startAt: Long, endAt: Long) =
    database
      .eventDao()
      .insertEvents(
        listOf(
          BriefingEvent(
            id = id,
            title = id,
            startTime = startAt,
            endTime = endAt,
            source = EventSource.MANUAL,
            description = null,
            isDeadline = false,
            isUrgent = false,
            kanbanBoard = board,
          )
        )
      )

  private fun block(id: String, itemId: String, startHour: Int) =
    PlanBlock(
      id = id,
      planItemId = itemId,
      startAt = hour(startHour),
      endAt = hour(startHour + 1),
      createdAt = 1L,
      updatedAt = 1L,
    )

  private fun proposal(itemId: String, startHour: Int) =
    PlanProposal(itemId, hour(startHour), hour(startHour + 1), "")

  /** Hours from Monday 2026-08-10 00:00 UTC; 34 is Tuesday at ten. */
  private fun hour(hour: Int) = 1_786_320_000_000L + hour * 60 * MINUTE

  private companion object {
    const val MINUTE = 60_000L
    const val TASKS = 6
  }
}
