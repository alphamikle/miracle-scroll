package app.miraclescroll.importflow

import kotlin.math.abs
import kotlin.math.sqrt

/** Match a short shared strip of foreground over a stationary backdrop.
 * The motion sampler normally demands several lines of text. A single row
 * can be distinctive too, if its internal detail agrees across the width. */
internal object ScreenshotOverlap {
  private const val stride = RECORDING_COLUMNS

  fun displacement(a: RecordingSample, b: RecordingSample, check: () -> Unit,
                   votes: IntArray = a.displacementVotes(b, a.height * 2 / 3)): Int? {
    val h = a.height
    if (h < 120) return null
    val limit = h * 2 / 3
    val peaks = ArrayList<Pair<Int, Double>>()
    for (candidate in 0 until 16) {
      check()
      var peak = 0
      for (k in votes.indices) if (votes[k] > votes[peak]) peak = k
      if (votes[peak] < 8) break
      val dy = peak - limit
      votes[peak] = 0
      if (abs(dy) < h / 16) continue
      val score = if (dy > 0) score(a, b, dy) else score(b, a, -dy)
      if (score > .55) peaks += dy to score
    }
    val best = peaks.maxByOrNull { it.second } ?: return null
    if (best.second < .77 || peaks.any { abs(it.first - best.first) > 2 && it.second >= best.second * .86 })
      return null
    return best.first
  }

  // Signed gradients separate the identity of each object from its silhouette.
  // Exclude toolbars, bottom controls and the narrow scrollbar gutters.
  private fun score(a: RecordingSample, b: RecordingSample, dy: Int): Double {
    val h = a.height
    val top = h * 4 / 25
    val bottom = h - h / 10 - dy - 2
    var dot = 0L
    var left = 0L
    var right = 0L
    var columns = 0L
    var rows = 0
    var hits = 0
    for (y in top until bottom) {
      var support = 0
      for (x in 2 until stride - 2) {
        val j = y * stride + x
        val i = j + dy * stride
        val u = (a.value(i + 2 * stride) - a.value(i)).coerceIn(-65, 65)
        val v = (b.value(j + 2 * stride) - b.value(j)).coerceIn(-65, 65)
        if (abs(u) < 15 && abs(v) < 15) continue
        left += u * u
        right += v * v
        dot += u * v
        if (u * v > 800 && abs(a.value(i) - b.value(i)) + abs(b.value(j) - a.value(j)) > 24) {
          columns = columns or (1L shl x)
          support++
        }
      }
      if (support >= 2) rows++
      hits += minOf(10, support)
    }
    if (rows < maxOf(10, h / 80) || hits < maxOf(55, h / 18) || columns.countOneBits() < 18 ||
        columns.countLeadingZeroBits() + columns.countTrailingZeroBits() > 32) return 0.0
    return dot / sqrt(left.toDouble() * right)
  }
}
