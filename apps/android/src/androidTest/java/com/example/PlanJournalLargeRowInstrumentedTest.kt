package com.example

import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.core.ScheduleAnalysis
import com.example.data.database.AppDatabase
import com.example.data.model.PlanBlock
import com.example.data.model.PlanBoard
import com.example.data.model.PlanColumn
import com.example.data.model.PlanItem
import com.example.data.model.PlanMutation
import com.example.data.repository.PlanItemInput
import com.example.data.repository.PlanRepository
import com.example.data.repository.PlanUndoStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Baselines and undo entries larger than the two megabytes Android will return in one row.
 *
 * SQLite accepts such a row without complaint, so the plan that wrote it only found out when the
 * next screen tried to list it, and then on every launch after that.
 */
@RunWith(AndroidJUnit4::class)
class PlanJournalLargeRowInstrumentedTest {
  private val context = InstrumentationRegistry.getInstrumentation().targetContext
  private val database = AppDatabase.getDatabase(context)
  private val dao = database.planDao()
  private val repository = PlanRepository(context)
  private val token = System.nanoTime().toString(16)
  private val boardId = "large_row_board_$token"
  private val day = ScheduleAnalysis.startOfDay(System.currentTimeMillis())

  @After
  fun cleanUp() {
    val db = database.openHelper.writableDatabase
    // By statement, not through the DAO: reading these rows back is what is under test.
    db.execSQL("DELETE FROM plan_baselines WHERE boardId = ?", arrayOf(boardId))
    db.execSQL("DELETE FROM plan_mutations WHERE boardId = ?", arrayOf(boardId))
    db.execSQL("DELETE FROM plan_mutations WHERE id LIKE ?", arrayOf("%$token"))
    db.execSQL(
      "DELETE FROM plan_blocks WHERE planItemId IN (SELECT id FROM plan_items WHERE boardId = ?)",
      arrayOf(boardId),
    )
    db.execSQL("DELETE FROM plan_items WHERE boardId = ?", arrayOf(boardId))
    db.execSQL("DELETE FROM plan_columns WHERE boardId = ?", arrayOf(boardId))
    db.execSQL("DELETE FROM plan_boards WHERE id = ?", arrayOf(boardId))
  }

  @Test
  fun aBaselineOverTwoMegabytesIsListedReadRestoredAndDeleted() = runBlocking {
    // Three-byte characters, so slices cut inside them.
    seed(items = 600, notes = "\u65E5".repeat(1_500))
    val baseline = repository.captureBaseline(boardId, "Large $token")
    assertTrue(requireNotNull(dao.getBaselinePayloadBytes(baseline.id)) > 2_500_000L)

    val listed = repository.observeBaselines(boardId).first().single()
    assertEquals(baseline.id, listed.id)
    assertEquals(baseline.name, listed.name)
    assertEquals(baseline.capturedAt, listed.capturedAt)

    val (items, blocks) = requireNotNull(repository.readBaseline(baseline.id))
    assertEquals(
      dao.getAllItems(boardId).associate { it.id to it.notes },
      items.associate { it.id to it.notes },
    )
    assertEquals(600, blocks.size)

    val moved = dao.getBlocksForBoard(boardId).first()
    dao.updateBlock(moved.copy(startAt = moved.startAt + 3_600_000L, endAt = moved.endAt + 3_600_000L))
    repository.restoreBaselineWithUndo(baseline.id, boardId)
    assertEquals(
      moved.startAt,
      dao.getBlocksForBoard(boardId).single { it.id == moved.id }.startAt,
    )

    val duplicate = runCatching { repository.captureBaseline(boardId, "large $token") }
    assertEquals("A baseline with that name already exists", duplicate.exceptionOrNull()?.message)

    assertFalse(repository.deleteBaseline(baseline.id, "another board"))
    assertTrue(repository.deleteBaseline(baseline.id, boardId))
    assertFalse(repository.deleteBaseline(baseline.id, boardId))
    assertNull(repository.readBaseline(baseline.id))
  }

  @Test
  fun anUndoEntryOverTwoMegabytesIsListedAndUndone() = runBlocking {
    // Moving a project in the task editor journals every one of its tasks in full, notes included.
    seed(items = 400, notes = "n".repeat(4_000), underFirst = true)
    val columnId = "large_row_column_$token"
    dao.insertColumn(
      PlanColumn(
        id = columnId,
        boardId = boardId,
        name = "Doing",
        nameKey = "doing",
        rank = 1_000L,
        createdAt = 1,
        updatedAt = 1,
      )
    )
    val before = dao.getAllItems(boardId).associateBy(PlanItem::id)
    val project = requireNotNull(dao.getItem("large_${token}_0"))
    repository.saveItemWithUndo(
      PlanItemInput(
        id = project.id,
        boardId = boardId,
        columnId = columnId,
        title = project.title,
        notes = project.notes.orEmpty(),
      )
    )

    val history = repository.observeMutationHistory(boardId, 200).first()
    val move = history.first()
    assertTrue(requireNotNull(dao.getPlanMutationPayloadBytes(move.id)) > 2_500_000L)
    assertTrue(dao.getAllItems(boardId).all { it.columnId == columnId })

    assertEquals(PlanUndoStatus.UNDONE, repository.undoLatest(boardId).status)
    val restored = dao.getAllItems(boardId).associateBy(PlanItem::id)
    assertEquals(before.mapValues { it.value.columnId }, restored.mapValues { it.value.columnId })
    assertEquals(before.mapValues { it.value.notes }, restored.mapValues { it.value.notes })
  }

  @Test
  fun historyKeepsEachBoardsEntriesApartAndInOrder() = runBlocking {
    seed(items = 1, notes = "")
    // Two share a time, so the id decides; the last two belong to no board.
    insertEntry("a", boardId, createdAt = 100)
    insertEntry("c", boardId, createdAt = 200)
    insertEntry("b", boardId, createdAt = 200)
    insertEntry("x", null, createdAt = Long.MAX_VALUE - 1)
    insertEntry("y", null, createdAt = Long.MAX_VALUE)

    fun ids(entries: List<PlanMutation>) = entries.map { it.id.substringBefore('_') }
    assertEquals(
      listOf("c", "b", "a"),
      ids(repository.observeMutationHistory(boardId, 200).first()),
    )
    assertEquals(
      listOf("c", "b"),
      ids(repository.observeMutationHistory(boardId, 2).first()),
    )
    assertEquals(listOf("y", "x"), ids(repository.observeMutationHistory(null, 2).first()))
    assertEquals("c_$token", dao.getLatestUndoableMutationId(boardId, now = 1))
    assertEquals("y_$token", dao.getLatestUndoableMutationId(null, now = 1))
    dao.markPlanMutationUndone("c_$token", undoneAt = 1)
    assertEquals("b_$token", dao.getLatestUndoableMutationId(boardId, now = 1))
  }

  /** The journal is never trimmed, so reading its newest page must not depend on its length. */
  @Test
  fun historyIsReadThroughTheBoardIndex() {
    val plan =
      database.openHelper.readableDatabase
        .query(
          "EXPLAIN QUERY PLAN SELECT id FROM plan_mutations WHERE boardId IS ? " +
            "ORDER BY createdAt DESC, id DESC LIMIT 30",
          arrayOf(boardId),
        )
        .use { cursor ->
          buildString { while (cursor.moveToNext()) appendLine(cursor.getString(3)) }
        }
    assertTrue(plan, plan.contains("index_plan_mutations_boardId_createdAt"))
  }

  private suspend fun insertEntry(name: String, board: String?, createdAt: Long) =
    dao.insertPlanMutation(
      PlanMutation(
        id = "${name}_$token",
        boardId = board,
        mutationType = "item_edit",
        targetType = "item",
        targetIdsJson = "[\"$name\"]",
        summary = name,
        beforeJson = "{}",
        afterJson = "{}",
        status = "applied",
        origin = "user",
        schemaVersion = 1,
        createdAt = createdAt,
        updatedAt = createdAt,
        expiresAt = null,
      )
    )

  /** [underFirst] makes every task but the first a subtask of it. */
  private suspend fun seed(items: Int, notes: String, underFirst: Boolean = false) {
    repository.ensureCatalog()
    dao.insertBoard(
      PlanBoard(
        id = boardId,
        name = boardId,
        nameKey = boardId,
        rank = Long.MAX_VALUE - 1,
        createdAt = 1,
        updatedAt = 1,
      )
    )
    val rows =
      (0 until items).map { i ->
        PlanItem(
          id = "large_${token}_$i",
          boardId = boardId,
          parentId = if (underFirst && i > 0) "large_${token}_0" else null,
          title = "Task $i",
          notes = notes,
          rank = (i + 1) * 1_000L,
          createdAt = 1,
          updatedAt = 1,
        )
      }
    database.withTransaction {
      rows.forEach { item ->
        dao.insertItem(item)
        dao.insertBlock(
          PlanBlock(
            id = "block_${item.id}",
            planItemId = item.id,
            startAt = day,
            endAt = day + 1_800_000L,
            createdAt = 1,
            updatedAt = 1,
          )
        )
      }
    }
  }
}
