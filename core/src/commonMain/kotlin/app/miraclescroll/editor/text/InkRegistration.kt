package app.miraclescroll.editor.text

import kotlin.math.abs

data class InkOffset(val dx: Int, val dy: Int)

object InkRegistration {
  const val PADDING = 2

  /** Return the translation to apply to the layout. Render the original text
   * on transparent pixels with [PADDING] extra pixels on all four sides.
   */
  fun align(sample: InkMeasurement, rect: InkRect, raster: IntArray): InkOffset =
    alignChecked(sample, rect, raster) {}

  fun alignChecked(
    sample: InkMeasurement, rect: InkRect, raster: IntArray, checkActive: () -> Unit
  ): InkOffset {
    require(rect.intersection(InkRect(0, 0, sample.width, sample.height)) == rect)
    val radius = PADDING
    val width = rect.width + 2 * radius
    require(raster.size.toLong() == width.toLong() * (rect.height + 2 * radius))
    val side = 2 * radius + 1

    // With fixed source and raster energy, maximizing the dot product minimizes
    // squared coverage error. The guard band lets every offset use the same pixels.
    val scores = LongArray(side * side)
    for (row in 0 until rect.height) {
      if (row % 32 == 0) checkActive()
      val start = (rect.top + row) * sample.width + rect.left
      for (col in 0 until rect.width) {
        val alpha = sample.alpha[start + col]
        if (alpha == 0) continue
        for (v in 0 until side) {
          val offset = (row + v) * width + col
          for (u in 0 until side) scores[v * side + u] += alpha.toLong() * (raster[offset + u] ushr 24)
        }
      }
    }
    var best = scores.size / 2
    fun distance(i: Int) = abs(i % side - radius) + abs(i / side - radius)
    for (i in scores.indices) {
      if (scores[i] > scores[best] || scores[i] == scores[best] && distance(i) < distance(best)) best = i
    }
    return InkOffset(radius - best % side, radius - best / side)
  }
}
