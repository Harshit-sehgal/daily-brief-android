package com.example.ui.viewmodel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LatestWriteTest {

  @Test
  fun `a slow first write cannot land after a quick later one`() = runTest {
    var stored = ""
    val writes =
      LatestWrite<String>(backgroundScope) { value ->
        // The first write is the slow one, as when a sync holds the database.
        delay(if (value == "q") 500 else 1)
        stored = value
      }

    writes.save("q")
    runCurrent()
    writes.save("qu")
    advanceTimeBy(1_000)
    runCurrent()

    assertEquals("qu", stored)
  }

  @Test
  fun `values overtaken while a write runs are skipped and the last one is kept`() = runTest {
    val release = CompletableDeferred<Unit>()
    val written = mutableListOf<String>()
    val writes =
      LatestWrite<String>(backgroundScope) { value ->
        written += value
        if (value == "q") release.await()
      }

    writes.save("q")
    runCurrent()
    listOf("qu", "qua", "quar").forEach(writes::save)
    runCurrent()
    assertEquals(listOf("q"), written)
    release.complete(Unit)
    runCurrent()

    assertEquals(listOf("q", "quar"), written)
  }

  @Test
  fun `clearing the box is saved like any other value`() = runTest {
    val written = mutableListOf<String>()
    val writes = LatestWrite<String>(backgroundScope) { written += it }

    writes.save("q")
    runCurrent()
    writes.save("")
    runCurrent()

    assertEquals(listOf("q", ""), written)
  }
}
