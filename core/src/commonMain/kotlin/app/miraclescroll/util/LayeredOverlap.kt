package app.miraclescroll.util

import kotlin.math.abs
import kotlin.math.sqrt

/** Scrolling foreground on a smooth, screen-relative backdrop. All cuts use old-frame rows. */
object LayeredOverlap {
  private const val LANES = 4
  private const val SAMPLES = 24
  private const val COLUMNS = LANES * SAMPLES

  data class Join(val shift: Int, val start: Int, val end: Int)

  internal fun find(
    old: PixelBuffer, next: PixelBuffer, body: StitchBody, firstPending: Int, checkActive: () -> Unit
  ): Join? {
    val width = old.width
    if (width < COLUMNS * 2 || body.height < 256) return null
    // Avoid the faded header and the floating controls near the bottom.
    val top = body.top + body.height / 16
    val bottom = body.bottom - body.height / 8
    val height = bottom - top
    val a = edges(old, top, height, checkActive)
    val b = edges(next, top, height, checkActive)
    val offsets = (0 until LANES).mapNotNull { lane ->
      displacement(a, b, lane, height, checkActive)
    }
    val shift = offsets.groupingBy { it }.eachCount().maxByOrNull { it.value } ?: return null
    if (shift.key <= 0 || shift.value < 3 || offsets.any { abs(it - shift.key) > 1 }) return null
    val distance = shift.key
    val overlap = height - distance
    val margin = overlap / 6
    val from = maxOf(top + distance + margin, firstPending + 1)
    val limit = bottom - margin
    if (from >= limit) return null
    val gap = gap(old, next, from, limit, distance, checkActive) ?: return null
    if (!fixedBackdrop(old, next, gap)) return null

    // Two separate groups of features must move together on both sides of the seam.
    val split = (gap.start + gap.end) / 2 - distance - top
    for (lane in 0 until LANES) {
      if (correlation(a, b, lane, distance, 0, split, 1) < 0.63 ||
          correlation(a, b, lane, distance, split, overlap, 1) < 0.63) return null
    }
    return gap
  }

  // A repeated banner can also supply strong edges. In an exposed gap the two
  // backgrounds must differ after alignment, yet agree at screen coordinates.
  private fun fixedBackdrop(old: PixelBuffer, next: PixelBuffer, gap: Join): Boolean {
    val width = old.width
    val a = IntArray(width)
    val b = IntArray(width)
    val fixedA = IntArray(width)
    val fixedB = IntArray(width)
    val votes = IntArray(LANES)
    for (i in 1..3) {
      val y = gap.start + (gap.end - gap.start) * i / 4
      old.getPixels(a, 0, width, 0, y, width, 1)
      next.getPixels(b, 0, width, 0, y - gap.shift, width, 1)
      next.getPixels(fixedA, 0, width, 0, y, width, 1)
      old.getPixels(fixedB, 0, width, 0, y - gap.shift, width, 1)
      for (x in width / 32 until width - width / 32) {
        if (StitchRasterOverlap.colorsAgree(a[x], b[x], 12)) continue
        if (StitchRasterOverlap.colorsAgree(a[x], fixedA[x], 4) ||
            StitchRasterOverlap.colorsAgree(b[x], fixedB[x], 4)) {
          votes[x * LANES / width]++
        }
      }
    }
    return votes.count { it >= width / 16 } >= 3
  }

  // Signed local contrast removes the low-frequency backdrop without binarizing the icons.
  private fun edges(bitmap: PixelBuffer, top: Int, height: Int, checkActive: () -> Unit): IntArray {
    val width = bitmap.width
    val row = IntArray(width)
    val radius = maxOf(1, width / 480)
    val inset = width / 32
    val result = IntArray(height * COLUMNS)
    for (y in 0 until height) {
      if (y % 64 == 0) checkActive()
      bitmap.getPixels(row, 0, width, 0, top + y, width, 1)
      for (i in 0 until COLUMNS) {
        val x = inset + (2 * i + 1) * (width - 2 * inset) / (2 * COLUMNS)
        val delta = intensity(row[x + radius]) - intensity(row[x - radius])
        result[y * COLUMNS + i] = (delta / 3).coerceIn(-40, 40)
      }
    }
    return result
  }

  private fun intensity(pixel: Int) = (pixel and 255) + (pixel shr 8 and 255) + (pixel shr 16 and 255)

  private fun displacement(a: IntArray, b: IntArray, lane: Int, height: Int, checkActive: () -> Unit): Int? {
    val scores = DoubleArray(height * 3 / 4)
    val step = maxOf(1, height / 320)
    var best = 0
    for (shift in scores.indices) {
      if (shift % 64 == 0) checkActive()
      scores[shift] = correlation(a, b, lane, shift, 0, height - shift, step)
      if (scores[shift] > scores[best]) best = shift
    }
    if (scores[best] < 0.74 || scores.indices.any {
        abs(it - best) > 3 && scores[it] >= scores[best] - 0.08
      }) return null
    return best
  }

  private fun correlation(
    a: IntArray, b: IntArray, lane: Int, shift: Int, start: Int, end: Int, stride: Int
  ): Double {
    var aa = 0L
    var bb = 0L
    var ab = 0L
    for (y in start until end step stride) {
      val row = y * COLUMNS + lane * SAMPLES
      for (i in row until row + SAMPLES) {
        val v = a[i + shift * COLUMNS]
        val w = b[i]
        aa += v * v
        bb += w * w
        ab += v * w
      }
    }
    val minimum = (end - start) / stride * SAMPLES * 9L
    if (minOf(aa, bb) <= minimum) return 0.0
    return ab / sqrt(aa.toDouble() * bb)
  }

  private fun gap(
    old: PixelBuffer, next: PixelBuffer, from: Int, limit: Int, shift: Int, checkActive: () -> Unit
  ): Join? {
    val width = old.width
    val a = IntArray(width)
    val b = IntArray(width)
    val minLength = maxOf(8, width / 38)
    var start = from
    var best: Join? = null
    var bestLength = minLength - 1
    for (y in from until limit) {
      if (y % 32 == 0) checkActive()
      old.getPixels(a, 0, width, 0, y, width, 1)
      next.getPixels(b, 0, width, 0, y - shift, width, 1)
      if (!smooth(a) || !smooth(b)) {
        start = y + 1
        continue
      }
      val length = y + 1 - start
      if (length > bestLength) {
        best = Join(shift, start, y + 1)
        bestLength = length
      }
    }
    return best
  }

  /** Write each blended row back to the strip. The pixel array is reused between calls. */
  fun blend(
    strip: PixelBuffer, next: PixelBuffer, join: Join, checkActive: () -> Unit,
    writeRow: (y: Int, pixels: IntArray) -> Unit
  ) {
    val width = strip.width
    val a = IntArray(width)
    val b = IntArray(width)
    val length = join.end - join.start
    for (i in 0 until length) {
      if (i % 32 == 0) checkActive()
      val row = strip.height - length + i
      strip.getPixels(a, 0, width, 0, row, width, 1)
      next.getPixels(b, 0, width, 0, join.start - join.shift + i, width, 1)
      val t = i.toFloat() / (length - 1)
      val weight = t * t * (3 - 2 * t)
      for (x in a.indices) {
        a[x] = blendArgb(a[x], b[x], weight)
      }
      writeRow(row, a)
    }
  }

  private fun blendArgb(a: Int, b: Int, weight: Float): Int {
    val inverse = 1f - weight
    fun channel(shift: Int): Int {
      val first = (a ushr shift) and 255
      val second = (b ushr shift) and 255
      return (first * inverse + second * weight).toInt() shl shift
    }
    return channel(24) or channel(16) or channel(8) or channel(0)
  }

  private fun smooth(row: IntArray): Boolean {
    // Ignore narrow scrollbar gutters and isolated dithering noise.
    val inset = row.size / 32
    var edges = 0
    for (x in inset + 2 until row.size - inset) {
      if (abs(intensity(row[x]) - intensity(row[x - 2])) > 24 && ++edges > row.size / 480) return false
    }
    return true
  }
}
