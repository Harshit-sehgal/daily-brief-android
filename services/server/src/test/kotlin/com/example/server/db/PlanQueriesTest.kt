package com.example.server.db

import com.example.contract.TaskWire
import com.example.server.PlanStore
import com.example.server.db.Db.executeBatch
import java.lang.reflect.Proxy
import java.sql.Array as SqlArray
import java.sql.BatchUpdateException
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A plan request costs a fixed number of trips to the database, however many tasks it names.
 * The connection is a recording stand-in: the gate has no Postgres, and what is pinned here is
 * how often the server asks and what it makes of the answer.
 */
class PlanQueriesTest {
  @Test
  fun `a thousand tasks are checked with one query`() {
    val items = (1..1_000).map { item("t$it") }
    val db = RecordingDb(owned = items.map { it.boardId to it.id })

    assertNull(PlanStore.firstUnownedItem(db.connection, WORKSPACE, items))
    assertEquals(1, db.trips)
    assertTrue("the check must stay inside the workspace", WORKSPACE in db.bound)
  }

  @Test
  fun `the first bad task in request order is the one reported`() {
    // The database answers in whatever order it likes; the refusal follows the request.
    val db = RecordingDb(owned = listOf("p" to "d", "p" to "a"))
    val items = listOf(item("a"), item("c"), item("d"), item("b"))

    assertEquals("c", PlanStore.firstUnownedItem(db.connection, WORKSPACE, items)?.id)
  }

  @Test
  fun `a task named under another project is refused`() {
    val db = RecordingDb(owned = listOf("p" to "a", "q" to "b"))
    val items = listOf(item("a"), item("b"))

    assertEquals("b", PlanStore.firstUnownedItem(db.connection, WORKSPACE, items)?.id)
  }

  @Test
  fun `a repeated task is still owned`() {
    val db = RecordingDb(owned = listOf("p" to "a", "p" to "a"))

    assertNull(PlanStore.firstUnownedItem(db.connection, WORKSPACE, listOf(item("a"), item("a"))))
  }

  @Test
  fun `nothing to check asks nothing`() {
    val db = RecordingDb()

    assertNull(PlanStore.firstUnownedItem(db.connection, WORKSPACE, emptyList()))
    db.connection.executeBatch("INSERT", emptyList())
    assertEquals(0, db.trips)
  }

  @Test
  fun `many rows are written together`() {
    val db = RecordingDb()

    db.connection.executeBatch("INSERT INTO t VALUES (?, ?)", (1..500).map { listOf("id$it", null) })

    assertEquals(1, db.trips)
    assertEquals(500, db.batched)
  }

  @Test
  fun `a refused row reports the database's own error, not the statement`() {
    val refused = SQLException("violates foreign key constraint")
    val db = RecordingDb(refusal = BatchUpdateException("Batch entry 1 INSERT ...", null).apply { nextException = refused })

    val thrown = runCatching { db.connection.executeBatch("INSERT INTO t VALUES (?)", listOf(listOf("a"))) }

    assertSame(refused, thrown.exceptionOrNull())
  }

  private fun item(id: String, project: String = "p") = TaskWire(id = id, boardId = project, title = id, rank = 0)

  private class RecordingDb(
    private val owned: List<Pair<String, String>> = emptyList(),
    private val refusal: SQLException? = null,
  ) {
    var trips = 0
    var batched = 0
    val bound = mutableListOf<Any?>()

    val connection: Connection =
      fake { name, args ->
        when (name) {
          "prepareStatement" -> statement()
          "createArrayOf" -> fake<SqlArray> { _, _ -> null }.also { bound += args[1] }
          else -> null
        }
      }

    private fun statement(): PreparedStatement =
      fake { name, args ->
        when (name) {
          "getConnection" -> connection
          "setObject" -> null.also { bound += args[1] }
          "executeQuery" -> rows().also { trips++ }
          "executeUpdate" -> 1.also { trips++ }
          "addBatch" -> null.also { batched++ }
          "executeBatch" -> {
            refusal?.let { throw it }
            IntArray(batched) { 1 }.also { trips++ }
          }
          else -> null
        }
      }

    private fun rows(): ResultSet {
      var row = -1
      return fake { name, args ->
        when (name) {
          "next" -> ++row < owned.size
          "getString" -> if (args[0] == 1) owned[row].first else owned[row].second
          else -> null
        }
      }
    }
  }

  private companion object {
    const val WORKSPACE = "00000000-0000-0000-0000-000000000001"

    inline fun <reified T> fake(crossinline answer: (String, Array<out Any?>) -> Any?): T =
      Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
        answer(method.name, args ?: emptyArray())
      } as T
  }
}
