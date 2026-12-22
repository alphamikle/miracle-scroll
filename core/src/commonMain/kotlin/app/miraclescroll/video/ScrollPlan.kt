package app.miraclescroll.video

import kotlin.math.max
import kotlin.math.roundToInt

data class FrameSize(val width: Int, val height: Int) {
  init { require(width > 0 && height > 0) }

  val ratio: String get() {
    var a = width
    var b = height
    while (b > 0) {
      val remainder = a % b
      a = b
      b = remainder
    }
    return "${width / a}:${height / a}"
  }

  fun portrait() = if (width <= height) this else FrameSize(height, width)

  fun atWidth(pixels: Int) = FrameSize(pixels, (height.toDouble() * pixels / width / 2).roundToInt().coerceAtLeast(1) * 2)
}

/** Motion is a function of the frame number, independent of rendering time. */
class ScrollPlan(val image: FrameSize, val frame: FrameSize, val secondsPerScreen: Int) {
  companion object { const val FPS = 30 }

  val scaledHeight = image.height.toDouble() * frame.width / image.width
  val distance = max(0.0, scaledHeight - frame.height)
  private val intervals = if (distance == 0.0) 3 * FPS - 1 else
    (distance / frame.height * secondsPerScreen * FPS).roundToInt().coerceIn(FPS, Int.MAX_VALUE - 1)
  val frameCount = intervals + 1
  val durationMs = frameCount.toLong() * 1000 / FPS
  /** Source coordinates for a width-fitted frame, before raster rounding. */
  private val sourceScale = image.width.toDouble() / frame.width
  val visibleSourceHeight = minOf(image.height.toDouble(), frame.height * sourceScale)
  fun sourceTop(index: Int) = offset(index) * sourceScale

  /** Origin in output pixels. Short stills are centered on the canvas. */
  fun imageTop(index: Int) = (frame.height - scaledHeight).coerceAtLeast(0.0) / 2 - offset(index)

  fun offset(index: Int) = distance * index / intervals
  fun timestampNs(index: Int) = index.toLong() * 1_000_000_000L / FPS
}
