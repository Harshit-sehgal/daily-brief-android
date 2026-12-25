package com.example.export

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PngStreamTest {
  private fun encode(width: Int, height: Int, linesAtATime: Int, pixels: IntArray): ByteArray {
    val out = ByteArrayOutputStream()
    PngStream(out, width, height).use { png ->
      var line = 0
      while (line < height) {
        val count = minOf(linesAtATime, height - line)
        png.writeLines(pixels.copyOfRange(line * width, (line + count) * width), count)
        line += count
      }
      png.finish()
    }
    return out.toByteArray()
  }

  @Test
  fun `another decoder reads back every pixel, however the lines were split`() {
    val width = 37
    val height = 101
    val random = Random(7)
    val pixels = IntArray(width * height) { random.nextInt() or (0xFF shl 24) }
    for (linesAtATime in listOf(1, 8, 100, 101)) {
      val image = ImageIO.read(ByteArrayInputStream(encode(width, height, linesAtATime, pixels)))
      assertEquals(width, image.width)
      assertEquals(height, image.height)
      assertEquals(pixels.toList(), image.getRGB(0, 0, width, height, null, 0, width).toList())
    }
  }

  @Test
  fun `an image with missing or extra lines is refused rather than written broken`() {
    PngStream(ByteArrayOutputStream(), 2, 2).use { png ->
      png.writeLines(IntArray(2), 1)
      assertThrows(IllegalStateException::class.java) { png.finish() }
      assertThrows(IllegalStateException::class.java) { png.writeLines(IntArray(4), 2) }
    }
  }
}
