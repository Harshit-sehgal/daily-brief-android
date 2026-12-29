package com.example.core

import com.example.data.model.PlanBlock
import com.example.data.model.PlanDependency
import com.example.data.model.PlanDependencyType
import com.example.data.model.PlanItem
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The batch is only allowed to be faster than checking each block against the whole board. Its
 * answers are compared with exactly that: [PlanBlockPreview] over every task, block and link.
 */
class PlanBlockBatchTest {
  /** 2026-08-10, a Monday, at midnight UTC. */
  private val monday = 1_786_320_000_000L
  private val schedule =
    WorkingCalendarSpec(
      zoneId = "UTC",
      weeklyWindows = (2..6).map { WorkingWeekWindow(it, 9 * 60, 17 * 60) },
    )

  @Test
  fun `every refusal matches a full check of the board, in the same words and order`() {
    val refusedAfterAnAcceptance = mutableMapOf<PlanBlockIssueKind, Int>()
    var accepted = 0
    var brokenBoards = 0
    repeat(4_000) { seed ->
      val board = randomBoard(Random(seed))
      val batch = PlanBlockBatch(board.items, board.blocks, board.dependencies)
      val blocks = board.blocks.toMutableList()
      var acceptedHere = 0
      board.attempts.forEachIndexed { index, attempt ->
        val expected =
          PlanBlockPreview.evaluate(
              item = attempt.item,
              blockId = null,
              proposedStart = attempt.startAt,
              proposedEnd = attempt.endAt,
              items = board.items,
              blocks = blocks,
              fixedCommitments = board.fixed,
              dependencies = board.dependencies,
              workSchedule = attempt.schedule,
            )
            .issues
            .filter(PlanBlockIssue::blocking)
        assertEquals("seed $seed, attempt $index", expected, batch.issuesFor(attempt, board.fixed))
        assertEquals(
          "seed $seed, attempt $index position",
          (blocks.filter { it.planItemId == attempt.item.id }.maxOfOrNull { it.position } ?: -1) + 1,
          batch.nextPosition(attempt.item.id),
        )
        if (expected.isEmpty()) {
          val block =
            block("new-$index", attempt.item.id, attempt.startAt, attempt.endAt)
              .copy(position = batch.nextPosition(attempt.item.id))
          blocks += block
          batch.add(block)
          acceptedHere++
        } else if (acceptedHere > 0) {
          expected.map { it.kind }.distinct().forEach {
            refusedAfterAnAcceptance[it] = (refusedAfterAnAcceptance[it] ?: 0) + 1
          }
        }
      }
      accepted += acceptedHere
      if (acceptedHere == 0) brokenBoards++
    }

    // The comparison means nothing unless the boards really reach the narrowed path both ways.
    assertTrue("accepted $accepted", accepted > 4_000)
    assertTrue("boards that refused everything: $brokenBoards", brokenBoards > 200)
    listOf(
        PlanBlockIssueKind.DEPENDENCY,
        PlanBlockIssueKind.OUTSIDE_WORKING_TIME,
        PlanBlockIssueKind.FIXED_COMMITMENT,
        PlanBlockIssueKind.LOCKED,
        PlanBlockIssueKind.MILESTONE,
        PlanBlockIssueKind.CORRUPT_DATA,
      )
      .forEach { kind ->
        val count = refusedAfterAnAcceptance[kind] ?: 0
        assertTrue("$kind refused after an acceptance only $count times", count >= 20)
      }
  }

  @Test
  fun `a block added earlier in the batch binds the tasks linked to it`() {
    val first = item("first")
    val second = item("second")
    val batch =
      PlanBlockBatch(listOf(first, second), emptyList(), listOf(link("a", "first", "second")))
    val later = Attempt(first, hour(11), hour(12))

    // Unlinked in time until the predecessor has a block, so either order is allowed on its own.
    assertTrue(batch.issuesFor(Attempt(second, hour(9), hour(10))).isEmpty())
    assertTrue(batch.issuesFor(later).isEmpty())
    batch.add(block("written", "first", later.startAt, later.endAt))

    val refusal = batch.issuesFor(Attempt(second, hour(9), hour(10))).single()
    assertEquals(PlanBlockIssueKind.DEPENDENCY, refusal.kind)
    assertEquals(
      "Move the successor by at least 180 minutes to satisfy start after predecessor finish",
      refusal.explanation,
    )
    assertTrue(batch.issuesFor(Attempt(second, hour(12), hour(13))).isEmpty())
  }

  @Test
  fun `a second block for one task is judged on the whole span of both`() {
    val task = item("task")
    val successor = item("successor")
    val batch =
      PlanBlockBatch(
        listOf(task, successor),
        listOf(block("placed", "successor", hour(12), hour(13))),
        listOf(link("a", "task", "successor")),
      )
    val morning = Attempt(task, hour(9), hour(10))
    assertTrue(batch.issuesFor(morning).isEmpty())
    batch.add(block("one", "task", morning.startAt, morning.endAt))
    assertEquals(1, batch.nextPosition("task"))

    // The remainder of the same task ends after its successor has already started.
    val refusal = batch.issuesFor(Attempt(task, hour(14), hour(15))).single()
    assertEquals(PlanBlockIssueKind.DEPENDENCY, refusal.kind)
  }

  @Test
  fun `a parent's children do not constrain it, with or without a batch`() {
    val parent = item("parent")
    val child = item("child").copy(parentId = "parent")
    val batch =
      PlanBlockBatch(
        listOf(parent, child),
        listOf(block("child-block", "child", hour(9), hour(10))),
        emptyList(),
      )
    val outside = Attempt(parent, hour(15), hour(16))
    assertTrue(batch.issuesFor(outside).isEmpty())
    batch.add(block("parent-block", "parent", outside.startAt, outside.endAt))
    assertTrue(batch.issuesFor(Attempt(child, hour(16), hour(17))).isEmpty())
  }

  @Test
  fun `a broken board refuses every block, not only the first`() {
    val items = listOf(item("a"), item("b"), item("elsewhere"))
    val cycle = listOf(link("ab", "a", "b"), link("ba", "b", "a"))
    val batch = PlanBlockBatch(items, emptyList(), cycle)

    repeat(3) {
      val issues = batch.issuesFor(Attempt(items[2], hour(9), hour(10)))
      assertEquals(
        listOf("Dependency cycle detected; scheduling must fail closed"),
        issues.map { it.explanation },
      )
    }
  }

  @Test
  fun `the board is walked once however many blocks are checked`() {
    val items = CountingList((0 until 200).map { item("task-$it") })
    val dependencies =
      CountingList((0 until 100).map { link("link-$it", "task-$it", "task-${it + 100}") })
    val batch = PlanBlockBatch(items, emptyList(), dependencies)
    fun place(index: Int) {
      val attempt = Attempt(items[index], hour(9), hour(10))
      assertTrue(batch.issuesFor(attempt).isEmpty())
      batch.add(block("block-$index", attempt.item.id, attempt.startAt, attempt.endAt))
    }
    place(0)
    val itemWalks = items.walks
    val dependencyWalks = dependencies.walks

    (1 until 100).forEach(::place)

    assertEquals("whole-board task scans per extra block", itemWalks, items.walks)
    assertEquals("whole-board link scans per extra block", dependencyWalks, dependencies.walks)
  }

  private data class Attempt(
    val item: PlanItem,
    val startAt: Long,
    val endAt: Long,
    val schedule: WorkingCalendarSpec,
  )

  private data class Board(
    val items: List<PlanItem>,
    val blocks: List<PlanBlock>,
    val dependencies: List<PlanDependency>,
    val fixed: List<WorkingInterval>,
    val attempts: List<Attempt>,
  )

  private class CountingList<T>(private val delegate: List<T>) : AbstractList<T>() {
    var walks = 0
      private set

    override val size: Int
      get() = delegate.size

    override fun get(index: Int): T = delegate[index]

    override fun iterator(): Iterator<T> {
      walks++
      return delegate.iterator()
    }
  }

  private fun Attempt(item: PlanItem, startAt: Long, endAt: Long) =
    Attempt(item, startAt, endAt, schedule)

  private fun PlanBlockBatch.issuesFor(
    attempt: Attempt,
    fixed: List<WorkingInterval> = emptyList(),
  ): List<PlanBlockIssue> =
    blockingIssues(
      item = attempt.item,
      proposedStart = attempt.startAt,
      proposedEnd = attempt.endAt,
      fixedCommitments = fixed,
      workSchedule = attempt.schedule,
    )

  /** Small and dense, so links, repeats and collisions are common; about one in six is corrupt. */
  private fun randomBoard(random: Random): Board {
    val count = random.nextInt(2, 9)
    val items =
      (0 until count).map { index ->
        item("t$index")
          .copy(
            parentId = if (index > 0 && random.nextInt(3) == 0) "t${random.nextInt(index)}" else null,
            isMilestone = random.nextInt(8) == 0,
            dueAt = if (random.nextBoolean()) hour(random.nextInt(9, 40)) else null,
            locked = random.nextInt(10) == 0,
          )
      }
    fun randomStart() = hour(24 * random.nextInt(0, 3) + random.nextInt(9, 16))
    val corruption = random.nextInt(24)
    val blocks =
      (0 until random.nextInt(0, 5)).map { index ->
        val start = randomStart()
        block("b$index", "t${random.nextInt(count)}", start, start + HOUR)
          .copy(position = random.nextInt(0, 4))
      } +
        when (corruption) {
          0 -> listOf(block("inside-out", "t0", hour(12), hour(11)))
          1 -> listOf(block("orphan", "gone", hour(11), hour(12)))
          else -> emptyList()
        }
    val forward =
      (0 until random.nextInt(0, count + 1)).mapNotNull { index ->
        val from = random.nextInt(count)
        val to = random.nextInt(count)
        if (from >= to) null
        else
          link("d$index", "t$from", "t$to")
            .copy(
              type = PlanDependencyType.All.random(random),
              lagMinutes = listOf(0, 0, 30, -60, 1_440).random(random),
            )
      }
    val dependencies =
      forward.distinctBy { it.predecessorId to it.successorId } +
        when (corruption) {
          2 -> listOf(link("x1", "t0", "t1"), link("x2", "t1", "t0"))
          3 -> listOf(link("dangling", "t0", "gone"))
          4 -> listOf(link("foreign", "t0", "t1").copy(boardId = "another"))
          5 -> listOf(link("untyped", "t0", "t1").copy(type = "someday"))
          else -> emptyList()
        }
    // A milestone at the end of time makes a lag overflow only once its other end has a block.
    val overflowing = corruption in 6..8 && count > 1
    val allItems =
      if (overflowing) items + item("end-of-time").copy(isMilestone = true, dueAt = Long.MAX_VALUE)
      else items
    val allDependencies =
      if (overflowing) {
        dependencies + link("overflow", "end-of-time", "t${count - 1}").copy(lagMinutes = 1)
      } else {
        dependencies
      }
    val fixed =
      (0 until random.nextInt(0, 3)).map {
        val start = randomStart() + 15 * MINUTE
        WorkingInterval(start, start + 30 * MINUTE)
      }
    val schedules =
      listOf(
        schedule,
        schedule.copy(bufferMinutes = 30),
        schedule.copy(weeklyWindows = listOf(WorkingWeekWindow(2, 10 * 60, 14 * 60))),
      )
    val scheduleByItem = allItems.associate { it.id to schedules.random(random) }
    val attempts =
      (0 until random.nextInt(3, 12))
        .map {
          val item = allItems.random(random)
          val start = randomStart() + listOf(0L, 0L, 0L, 30 * MINUTE, 1L).random(random)
          val length = listOf(HOUR, HOUR, 30 * MINUTE, 10 * MINUTE, -HOUR).random(random)
          Attempt(item, start, start + length, scheduleByItem.getValue(item.id))
        }
        .sortedBy { it.startAt }
    return Board(allItems, blocks, allDependencies, fixed, attempts)
  }

  private fun item(id: String) =
    PlanItem(
      id = id,
      boardId = "board",
      title = id,
      rank = 1,
      effortMinutes = 60,
      createdAt = 1,
      updatedAt = 1,
    )

  private fun block(id: String, itemId: String, startAt: Long, endAt: Long) =
    PlanBlock(
      id = id,
      planItemId = itemId,
      startAt = startAt,
      endAt = endAt,
      createdAt = 1,
      updatedAt = 1,
    )

  private fun link(id: String, from: String, to: String) =
    PlanDependency(
      id = id,
      boardId = "board",
      predecessorId = from,
      successorId = to,
      createdAt = 1,
      updatedAt = 1,
    )

  private fun hour(hour: Int) = monday + hour * HOUR

  private companion object {
    const val MINUTE = 60_000L
    const val HOUR = 60 * MINUTE
  }
}
