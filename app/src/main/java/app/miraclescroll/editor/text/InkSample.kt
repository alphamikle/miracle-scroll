package app.miraclescroll.editor.text

import android.graphics.Bitmap
import android.graphics.Rect
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive

internal fun Rect.inkRect() = InkRect(left, top, right, bottom)
private fun InkRect.androidRect() = Rect(left, top, right, bottom)

internal class InkSample private constructor(plan: InkSampling, val measurement: InkMeasurement) {
  val frame = plan.frame.androidRect()
  val legal = plan.legal.androidRect()
  val pixels = measurement.pixels
  val alpha = measurement.alpha
  val lines = measurement.lines.map { it.androidRect() }
  val color = measurement.color
  val contrast = measurement.contrast
  val width = measurement.width
  val height = measurement.height

  companion object {
    fun read(
      bitmap: Bitmap, area: Rect, region: TextRegion, context: CoroutineContext, clip: Rect = area
    ): InkSample? {
      if (bitmap.isRecycled || bitmap.config == Bitmap.Config.HARDWARE ||
        bitmap.width != area.width() || bitmap.height != area.height()) return null
      val plan = InkSampling.plan(area.inkRect(), clip.inkRect(), region.bounds.inkRect(),
        region.lines.map { it.inkRect() }, region.text, region.textSizePx, region.captured) ?: return null
      val frame = plan.frame
      val w = frame.width
      val h = frame.height
      val pixels = IntArray(w * h)
      bitmap.getPixels(pixels, 0, w, frame.left - area.left, frame.top - area.top, w, h)
      val measurement = plan.measureChecked(pixels, region.color) { context.ensureActive() } ?: return null
      return InkSample(plan, measurement)
    }
  }
}
