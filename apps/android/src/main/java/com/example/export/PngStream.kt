package com.example.export

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * Writes a PNG a few lines at a time.
 *
 * The framework can only compress a bitmap that is already whole, and a plan's sheet is as tall as
 * the plan: at 246 kB a row, a thousand tasks need a quarter of a gigabyte before the first byte is
 * written. This takes opaque pixels as they are drawn, so the picture never has to exist at once.
 *
 * The format needed is the smallest PNG allows: 8-bit RGB, no interlacing, no line filters. A plan
 * is dark text on white, which compresses well without them.
 */
internal class PngStream(output: OutputStream, private val width: Int, private val height: Int) :
  Closeable {
  private val out = DataOutputStream(output)
  private val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
  private val line = ByteArray(1 + width * 3)
  private val chunk = ByteArray(32 * 1024)
  private var linesWritten = 0

  init {
    require(width > 0 && height > 0) { "An image needs a size" }
    out.write(SIGNATURE)
    val header = ByteArrayOutputStream()
    DataOutputStream(header).apply {
      writeInt(width)
      writeInt(height)
      // Bit depth 8, colour type 2 (RGB), then the only compression, filter and interlace defined.
      write(byteArrayOf(8, 2, 0, 0, 0))
    }
    writeChunk("IHDR", header.toByteArray(), header.size())
  }

  /** Appends [count] lines of `0xAARRGGBB` [pixels], [width] to a line. Alpha is ignored. */
  fun writeLines(pixels: IntArray, count: Int) {
    check(linesWritten + count <= height) { "More lines than the image has" }
    var next = 0
    repeat(count) {
      var at = 1
      repeat(width) {
        val pixel = pixels[next++]
        line[at++] = (pixel shr 16).toByte()
        line[at++] = (pixel shr 8).toByte()
        line[at++] = pixel.toByte()
      }
      deflater.setInput(line)
      // Drained before the next line reuses the buffer the deflater still points at.
      while (!deflater.needsInput()) writeCompressed()
    }
    linesWritten += count
  }

  fun finish() {
    check(linesWritten == height) { "The image is missing lines" }
    deflater.finish()
    while (!deflater.finished()) writeCompressed()
    writeChunk("IEND", ByteArray(0), 0)
    out.flush()
  }

  override fun close() = deflater.end()

  private fun writeCompressed() {
    val size = deflater.deflate(chunk)
    if (size > 0) writeChunk("IDAT", chunk, size)
  }

  private fun writeChunk(type: String, data: ByteArray, size: Int) {
    val name = type.toByteArray(Charsets.US_ASCII)
    val crc = CRC32()
    crc.update(name)
    crc.update(data, 0, size)
    out.writeInt(size)
    out.write(name)
    out.write(data, 0, size)
    out.writeInt(crc.value.toInt())
  }

  private companion object {
    val SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
  }
}
