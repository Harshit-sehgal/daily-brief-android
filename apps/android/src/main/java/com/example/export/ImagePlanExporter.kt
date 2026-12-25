package com.example.export

/**
 * Draws a [PdfPlanLayout] plan into one tall PNG sheet with the framework Canvas - same
 * dependency-free rule as the PDF export, and same content: the pure layout decides what is on
 * the sheet, this class only puts pixels down.
 *
 * A plan image is a single sheet, not a paginated document: heading, every row in order, and a
 * generated-at footer. Nothing here decides what a row is; that lives in the callers and in
 * [PdfPlanLayout].
 */
object ImagePlanExporter {

  private const val SHEET_WIDTH_PX = 1400
  private const val MARGIN_PX = 48f
  private const val ROW_HEIGHT_PX = 44f
  private const val FOOTER_PX = 40f

  /** Tall enough to draw several rows at once, small enough (under 3 MB) for any phone. */
  private const val BAND_HEIGHT_PX = 512

  /**
   * The sheet is drawn and written in bands: it is as tall as the plan, and held as one bitmap a
   * long plan ran the app out of memory. Every band draws at the sheet's own coordinates, so where
   * the cuts fall does not change a pixel.
   */
  fun render(pages: List<PdfPage>): ByteArray {
    val rows = pages.flatMap { it.rows }
    val heading = pages.firstOrNull()?.heading.orEmpty()
    val height = (MARGIN_PX * 2 + ROW_HEIGHT_PX * (rows.size + 1) + FOOTER_PX).toInt()

    val titlePaint =
      android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 44f
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        color = android.graphics.Color.rgb(28, 27, 31)
      }
    val textPaint =
      android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 28f
        color = android.graphics.Color.rgb(28, 27, 31)
      }
    val detailPaint =
      android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 24f
        color = android.graphics.Color.rgb(73, 69, 79)
      }
    val linePaint =
      android.graphics.Paint().apply {
        strokeWidth = 2f
        color = android.graphics.Color.rgb(200, 195, 205)
      }

    val headingY = MARGIN_PX + 44f
    val ruleY = headingY + 24f
    val firstRowY = ruleY + ROW_HEIGHT_PX
    val footerY = firstRowY + ROW_HEIGHT_PX * rows.size + FOOTER_PX - 8f

    fun drawBand(canvas: android.graphics.Canvas, top: Int, bottom: Int) {
      // Text hangs both above and below its baseline, never by more than the heading's 44 px size
      // with room to spare, so anything within two rows of the band may show in it.
      fun near(y: Float) = y > top - 2 * ROW_HEIGHT_PX && y < bottom + 2 * ROW_HEIGHT_PX
      if (near(headingY)) {
        canvas.drawText(
          truncate(heading, titlePaint, SHEET_WIDTH_PX - 2 * MARGIN_PX),
          MARGIN_PX,
          headingY,
          titlePaint,
        )
        canvas.drawLine(MARGIN_PX, ruleY, SHEET_WIDTH_PX - MARGIN_PX, ruleY, linePaint)
      }
      val first = ((top - firstRowY) / ROW_HEIGHT_PX).toInt() - 2
      val last = ((bottom - firstRowY) / ROW_HEIGHT_PX).toInt() + 2
      for (index in first.coerceAtLeast(0)..last.coerceAtMost(rows.lastIndex)) {
        val row = rows[index]
        val y = firstRowY + ROW_HEIGHT_PX * index
        canvas.drawText(
          truncate(row.title, textPaint, SHEET_WIDTH_PX - 2 * MARGIN_PX),
          MARGIN_PX,
          y,
          textPaint,
        )
        canvas.drawText(
          truncate(row.detail, detailPaint, SHEET_WIDTH_PX - 2 * MARGIN_PX),
          MARGIN_PX + 380f,
          y,
          detailPaint,
        )
      }
      if (heading.isNotBlank() && near(footerY)) {
        canvas.drawText(
          "Daily Brief plan export · ${pages.firstOrNull()?.generatedAt.orEmpty()}",
          MARGIN_PX,
          footerY,
          detailPaint,
        )
      }
    }

    val bandHeight = minOf(BAND_HEIGHT_PX, height)
    val bitmap =
      android.graphics.Bitmap.createBitmap(
        SHEET_WIDTH_PX,
        bandHeight,
        android.graphics.Bitmap.Config.ARGB_8888,
      )
    val pixels = IntArray(SHEET_WIDTH_PX * bandHeight)
    val output = java.io.ByteArrayOutputStream()
    PngStream(output, SHEET_WIDTH_PX, height).use { png ->
      var top = 0
      while (top < height) {
        val lines = minOf(bandHeight, height - top)
        // A canvas of its own for each band, so no offset carries over from the last.
        val canvas = android.graphics.Canvas(bitmap)
        canvas.drawColor(android.graphics.Color.WHITE)
        canvas.translate(0f, -top.toFloat())
        drawBand(canvas, top, top + lines)
        bitmap.getPixels(pixels, 0, SHEET_WIDTH_PX, 0, 0, SHEET_WIDTH_PX, lines)
        png.writeLines(pixels, lines)
        top += lines
      }
      png.finish()
    }
    bitmap.recycle()
    return output.toByteArray()
  }

  private fun truncate(text: String, paint: android.graphics.Paint, maxWidth: Float): String {
    if (paint.measureText(text) <= maxWidth) return text
    var end = text.length
    while (end > 1 && paint.measureText(text.substring(0, end)) > maxWidth) end--
    return text.substring(0, end).trimEnd() + "..."
  }
}
