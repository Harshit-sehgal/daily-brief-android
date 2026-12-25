package com.example.data.repository

import java.io.ByteArrayOutputStream

/**
 * Reads a text column that may be larger than Android will return in one row.
 *
 * SQLite stores a row of any size, but Android copies query results through a two-megabyte window
 * and throws when one row does not fit. A baseline of a big plan, or an undo entry for a very large
 * command, can be past that, so it is fetched in slices and joined here.
 *
 * Slices are bytes, not characters. A cut can land inside a character, and decoding only the joined
 * whole is what makes that harmless.
 */
internal object LargeText {
  /** Rows up to here are read whole: half the window, so the other columns always fit too. */
  const val WHOLE_ROW_MAX_BYTES = 1_000_000L

  const val PART_BYTES = 512 * 1024

  /**
   * [part] returns up to `length` bytes from `start`, counted from one, or null for no value.
   *
   * SQLite also answers null for a slice of an empty value, so an empty text reads as null here.
   */
  suspend fun read(
    partBytes: Int = PART_BYTES,
    part: suspend (start: Int, length: Int) -> ByteArray?,
  ): String? {
    val joined = ByteArrayOutputStream()
    var start = 1
    while (true) {
      val bytes = part(start, partBytes)
      if (bytes == null && start == 1) return null
      if (bytes != null) joined.write(bytes, 0, bytes.size)
      if (bytes == null || bytes.size < partBytes) {
        return String(joined.toByteArray(), Charsets.UTF_8)
      }
      start += partBytes
    }
  }
}
