package app.miraclescroll.importflow

import kotlin.math.abs

/** A narrow moving scrollbar can establish order, never overlap. Require
 * agreement with several independently measured advances on the same page. */
class ScreenshotTrack(val right: Boolean, val thumbs: List<IntRange>) {
  companion object {
    internal fun find(samples: List<RecordingSample>, check: () -> Unit): ScreenshotTrack? {
      if (samples.size !in 5..128) return null
      val h = samples.first().height
      if (h < 10) return null
      val n = samples.size
      val values = IntArray(n)
      for (right in listOf(true, false)) {
        val x = if (right) RECORDING_COLUMNS - 1 else 0
        val starts = IntArray(n) { h / 9 }
        val runs = MutableList(n) { IntRange.EMPTY }
        var stable = 0
        val end = h - h / 10
        for (y in h / 9..end) {
          if (y % 64 == 0) check()
          val i = y * RECORDING_COLUMNS + x
          for (k in samples.indices) values[k] = samples[k].value(i)
          values.sort()
          val median = values[n / 2]
          val common = values.count { abs(it - median) <= 10 } * 2 > n
          if (common) stable++
          for (k in samples.indices) {
            if (common && y < end && abs(samples[k].value(i) - median) > 10) continue
            if (y - starts[k] > runs[k].last - runs[k].first + 1) runs[k] = starts[k] until y
            starts[k] = y + 1
          }
        }
        val length = runs.map { it.count() }.sorted()[n / 2]
        if (stable >= h * 2 / 3 && length in h / 50..h / 5 &&
          runs.all { abs(it.count() - length) < length / 6 } &&
          runs.distinctBy { it.first }.size == n) return ScreenshotTrack(right, runs)
      }
      return null
    }
  }

  internal fun calibrate(order: List<Int>, steps: MutableList<Int?>, height: Int): ScreenshotTrack? {
    val travel = order.zipWithNext { a, b -> thumbs[b].first - thumbs[a].first }
    if (travel.any { it <= 0 }) return null
    val ratios = steps.indices.mapNotNull { k -> steps[k]?.let { it.toDouble() / travel[k] } }
    if (ratios.size < 3) return null
    val scale = ratios.sorted()[ratios.size / 2]
    if (scale <= 1) return null
    val agreed = travel.indices.filter { k ->
      val step = steps[k] ?: return@filter false
      abs(scale * travel[k] - step) < maxOf(4 * scale, .05 * step)
    }
    if (agreed.size < 3 || agreed.size < travel.size - 1) return null
    for (k in travel.indices) {
      if (k in agreed) continue
      // The other advances established scale independently. A conflicting
      // measurement is unsafe even when the reason is not a missing page.
      if (travel[k] * scale < height) throw ImportFailure(k + 1)
      steps[k] = null
    }
    return ScreenshotTrack(right, order.map { thumbs[it] })
  }
}
