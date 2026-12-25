package com.example.data.repository

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LargeTextTest {
  /** What SQLite's substr() answers for a blob: null when the value is null or empty. */
  private fun source(text: String?): suspend (Int, Int) -> ByteArray? = { start, length ->
    val bytes = text?.toByteArray(Charsets.UTF_8)
    if (bytes == null || bytes.isEmpty()) null
    else {
      val from = (start - 1).coerceAtMost(bytes.size)
      bytes.copyOfRange(from, (from + length).coerceAtMost(bytes.size))
    }
  }

  private fun read(text: String?, partBytes: Int) = runBlocking {
    LargeText.read(partBytes, source(text))
  }

  @Test
  fun `a text survives being cut anywhere, including inside a character`() {
    val text = "Plan é 日本語 \uD83D\uDCC5 done\u0000after a null"
    for (partBytes in 1..64) assertEquals("parts of $partBytes", text, read(text, partBytes))
  }

  @Test
  fun `a text that ends exactly on a slice is read once and in full`() {
    assertEquals("abcdef", read("abcdef", 3))
    assertEquals("abcdef", read("abcdef", 6))
  }

  @Test
  fun `no value stays no value`() {
    assertNull(read(null, 8))
    assertNull(read("", 8))
  }
}
