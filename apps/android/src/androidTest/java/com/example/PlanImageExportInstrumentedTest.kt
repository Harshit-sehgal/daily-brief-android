package com.example

import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Color
import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.export.ImagePlanExporter
import com.example.export.PdfPlanLayout
import com.example.export.PdfRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The plan's picture is drawn in bands. These check that no one looking at it could tell. */
@RunWith(AndroidJUnit4::class)
class PlanImageExportInstrumentedTest {
  private fun export(count: Int): ByteArray =
    ImagePlanExporter.render(
      PdfPlanLayout.pages(
        "A plan",
        "2026-01-01",
        List(count) { PdfRow("Task HHHH", "45 min · 0% · 1 block") },
      )
    )

  @Test
  fun everyRowLooksTheSameWhereverTheBandsAreCut() {
    val png = export(100)
    val sheet = BitmapFactory.decodeByteArray(png, 0, png.size)
    assertEquals(1400, sheet.width)
    assertEquals(48 * 2 + 44 * 101 + 40, sheet.height)

    // Identical rows sit 44 px apart, so every one must match the first, cut or not.
    fun row(index: Int) =
      IntArray(1400 * 44).also { sheet.getPixels(it, 0, 1400, 0, 160 + 44 * index - 34, 1400, 44) }
    val first = row(0)
    assertTrue("the first row is blank", first.any { it != Color.WHITE })
    for (index in 1 until 100) assertTrue("row $index differs", first.contentEquals(row(index)))
  }

  /** Held as one bitmap this sheet is 1.2 GB, which ended the app rather than the export. */
  @Test
  fun aPlanOfFiveThousandTasksExportsToItsLastRow() {
    val png = export(5_000)
    val height = 48 * 2 + 44 * 5_001 + 40
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(png, 0, png.size, bounds)
    assertEquals(1400, bounds.outWidth)
    assertEquals(height, bounds.outHeight)

    val lastRow = 160 + 44 * 4_999
    @Suppress("DEPRECATION")
    val decoder = requireNotNull(BitmapRegionDecoder.newInstance(png, 0, png.size, false))
    val bitmap = decoder.decodeRegion(Rect(0, lastRow - 34, 1400, lastRow + 10), null)
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    assertTrue("the last row is blank", pixels.any { it != Color.WHITE })
  }
}
