package com.example.ui.viewmodel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TypedSettingTest {
  private val stored = MutableStateFlow("")
  private val writes = mutableListOf<String>()

  private fun TestScope.setting(echo: Boolean = true) =
    TypedSetting(backgroundScope, stored, saveDelayMs = 300) { text ->
      writes += text
      if (echo) stored.value = text
    }
      .also { runCurrent() }

  @Test
  fun `typed text counts before it is stored`() = runTest {
    val setting = setting()

    setting.type("r")
    setting.type("re")
    runCurrent()

    assertEquals("re", setting.value.value)
    assertEquals(emptyList<String>(), writes)
  }

  @Test
  fun `a burst of typing is stored once`() = runTest {
    val setting = setting()

    listOf("r", "re", "rev").forEach {
      setting.type(it)
      advanceTimeBy(100)
    }
    advanceTimeBy(1_000)

    assertEquals(listOf("rev"), writes)
    assertEquals("rev", stored.value)
  }

  @Test
  fun `an older stored value arriving late does not replace what was typed since`() = runTest {
    val setting = setting(echo = false)

    setting.type("re")
    advanceTimeBy(400)
    setting.type("review")
    stored.value = "re"
    runCurrent()

    assertEquals("review", setting.value.value)
  }

  @Test
  fun `once the store has caught up a change from elsewhere is shown`() = runTest {
    val setting = setting()

    setting.type("review")
    advanceTimeBy(400)
    stored.value = "from a saved view"
    runCurrent()

    assertEquals("from a saved view", setting.value.value)
  }

  @Test
  fun `catching up never shows the value from before`() = runTest {
    stored.value = "old"
    val setting = setting()
    val seen = mutableListOf<String>()
    backgroundScope.launch { setting.value.collect { seen += it } }
    runCurrent()

    setting.type("new")
    advanceTimeBy(1_000)

    assertEquals(listOf("old", "new"), seen)
  }

  @Test
  fun `flush stores at once and only once`() = runTest {
    val setting = setting()

    setting.type("review")
    setting.flush()
    assertEquals(listOf("review"), writes)
    advanceTimeBy(1_000)

    assertEquals(listOf("review"), writes)
  }

  @Test
  fun `flush with nothing typed stores nothing`() = runTest {
    setting().flush()

    assertEquals(emptyList<String>(), writes)
  }

  @Test
  fun `discarded text is never stored and the stored value shows again`() = runTest {
    stored.value = "saved"
    val setting = setting()

    setting.type("half typ")
    setting.discard()
    advanceTimeBy(1_000)

    assertEquals("saved", setting.value.value)
    assertEquals(emptyList<String>(), writes)
  }

  @Test
  fun `a letter typed during a write is stored after it`() = runTest {
    val slow = CompletableDeferred<Unit>()
    val setting =
      TypedSetting(backgroundScope, stored, saveDelayMs = 300) { text ->
        if (text == "a") slow.await()
        writes += text
      }
    runCurrent()

    setting.type("a")
    advanceTimeBy(400)
    setting.type("ab")
    slow.complete(Unit)
    advanceTimeBy(1_000)

    assertEquals("ab", writes.last())
    assertEquals("ab", setting.value.value)
  }
}
