package app.miraclescroll.util

import android.graphics.Bitmap
import android.graphics.Rect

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

interface IImageStitcher {
  /**
   * Reads a borrowed frame and retains a private copy only as needed. An accepted frame
   * becomes the reference. [scrollBounds] is the detected scroll node, when available.
   * [windowBounds] is the target app window, including when no scroll node was found.
   * Both rectangles use frame pixel coordinates and limit matching and seam placement.
   */
  suspend fun addFrame(
    frame: Bitmap,
    expectedShift: Int,
    scrollBounds: Rect? = null,
    windowBounds: Rect? = null
  ): StitchResult

  /** Returns a new bitmap owned by the caller, or null if no image can be composed. */
  fun getFinalScreenshot(): Bitmap?

  /** Returns null before the first frame. The initial image has no join. */
  fun previewInfo(): StitchPreviewInfo?

  /** Returns a caller-owned, native-resolution crop centered on the last join, or null without a join. */
  fun createJoinPreview(maxWidth: Int, maxHeight: Int): Bitmap?

  /** The stitcher owns the overview until the next accepted frame, size or branding change, or reset. */
  fun createThumbnail(maxWidth: Int, maxHeight: Int, watermarked: Boolean = false): Bitmap?

  fun reset()
}
