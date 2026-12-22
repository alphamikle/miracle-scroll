package app.miraclescroll.util

sealed interface StitchResult {
  /** Growth of the output height in pixels. The initial frame has no measured shift. */
  data class Accepted(val newRows: Int) : StitchResult
  data object EndReached : StitchResult
  data object Uncertain : StitchResult
  data object GeometryChanged : StitchResult
  data object MemoryLimit : StitchResult
}

/** Unbranded output coordinates. A join starts at [lastJoinY] and is sampled around the matched column [lastJoinX]. */
data class StitchPreviewInfo(
  val width: Int, val height: Int, val lastJoinY: Int?, val lastJoinX: Int? = null
) {
  /** Left edge of a native crop in unbranded output coordinates. */
  fun sampleLeft(sampleWidth: Int): Int {
    if (sampleWidth <= 0 || sampleWidth >= width) return 0
    val maxLeft = width - sampleWidth
    // Translate the canvas-centered crop to the anchor, preserving its rounding on even spans.
    val centerX = (width - 1) / 2
    val anchor = (lastJoinX ?: centerX).coerceIn(0, width - 1)
    return (maxLeft / 2 + (anchor - centerX)).coerceIn(0, maxLeft)
  }
}
