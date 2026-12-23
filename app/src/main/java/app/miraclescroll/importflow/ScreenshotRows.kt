package app.miraclescroll.importflow

import android.graphics.Bitmap

internal const val SCREENSHOT_BLOCK_PIXELS = 32768

/** One full-width pass for the order sketch or for verifying a band during rendering. */
internal class ScreenshotRows(val width: Int, val height: Int) {
  private val block = minOf(height, maxOf(1, SCREENSHOT_BLOCK_PIXELS / width), 32)
  private val pixels = IntArray(width * block)
  private val columns = IntArray(RECORDING_COLUMNS) { ((2 * it + 1L) * width / (2 * RECORDING_COLUMNS)).toInt() }

  /** Return true only for a distinct page safe to replay as opaque ARGB. */
  fun sketch(
    image: Bitmap, index: Int, sketches: MutableList<ScreenshotSketch>, canRetain: Boolean,
    check: () -> Unit, store: ((IntArray, Int) -> Unit)?
  ): Boolean {
    if (image.width != width || image.height != height) throw ImportFailure(index)
    val rows = LongArray(height)
    // At the budget boundary we can still discard a duplicate without
    // allocating another luma plane or building its motion features.
    val luma = if (canRetain) ByteArray(height * RECORDING_COLUMNS) else null
    val opaque = scan(image, check, rows, null, index, luma) { data, _, count ->
      if (canRetain) store?.invoke(data, count * width)
    }
    if (sketches.any { it.rows.contentEquals(rows) }) return false
    if (luma == null) throw ImportFailure()
    sketches += ScreenshotSketch(index, rows, RecordingSample(0, width, height, luma))
    return opaque
  }

  fun verify(
    image: Bitmap, expected: LongArray, index: Int, check: () -> Unit,
    draw: (IntArray, Int, Int) -> Unit
  ) {
    if (image.width != width || image.height != height) throw ImportFailure(index)
    scan(image, check, null, expected, index, null, draw)
  }

  private fun scan(
    image: Bitmap, check: () -> Unit, rows: LongArray?, expected: LongArray?, index: Int, luma: ByteArray?,
    consume: (IntArray, Int, Int) -> Unit
  ): Boolean {
    var channels = -1
    for (top in 0 until height step block) {
      check()
      val count = minOf(block, height - top)
      image.getPixels(pixels, 0, width, 0, top, width, count)
      for (k in 0 until count) {
        val y = top + k
        val start = k * width
        // Match StitchRows.read(..., bandCount = 1), including its outer fold.
        var hash = SEED
        for (i in start until start + width) {
          val pixel = pixels[i]
          hash = (hash xor pixel.toLong()) * FACTOR
          channels = channels and pixel
        }
        val whole = (SEED xor hash) * FACTOR
        if (expected != null && expected[y] != whole) throw ImportFailure(index)
        if (rows != null) rows[y] = whole
        if (luma != null) {
          for (col in columns.indices) {
            val pixel = pixels[start + columns[col]]
            luma[y * RECORDING_COLUMNS + col] = (((pixel shr 16 and 255) * 77 +
              (pixel shr 8 and 255) * 150 + (pixel and 255) * 29) shr 8).toByte()
          }
        }
      }
      if (expected != null || channels ushr 24 == 255) consume(pixels, top, count)
    }
    return channels ushr 24 == 255
  }

  private companion object {
    const val SEED = -3750763034362895579L
    const val FACTOR = 1099511628211L
  }
}
