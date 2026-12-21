package app.miraclescroll.editor

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.core.graphics.withSave
import kotlin.math.ceil
import kotlin.math.floor

/** A source-space crop around the exact seam, independent of the overview zoom. */
internal class CropLoupe(private val view: View) {
  private val dpScale = view.resources.displayMetrics.density
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
  private val clip = Path()
  private val bounds = RectF()
  private val frame = RectF()
  private val visible = Rect()
  private var tiles: CropTileLayer? = null
  private var image: LongScreenshotCropView.Image? = null
  private var edgeColor = Color.WHITE
  private var factor = 1.0
  private var side = 0
  private var fraction = 0f
  private var transition: ValueAnimator? = null
  private var held = false
  private val show = Runnable { if (held) animate(1f) }

  fun hold() {
    if (held) return
    held = true
    side = 0
    view.postDelayed(show, 270L)
  }

  fun update(source: LongScreenshotCropView.Image, sourceX: Double, row: Int, zoom: Double,
             fingerX: Float, fingerY: Float, color: Int) {
    if (!held || view.width < 2 || view.height < 2) return
    image = source
    edgeColor = color
    val margin = minOf(10 * dpScale, view.width / 12f, view.height / 12f)
    val w = minOf(162 * dpScale, view.width - 2 * margin)
    val h = minOf(88 * dpScale, view.height * .38f)
    val x = fingerX.coerceIn(margin + w / 2, maxOf(margin + w / 2, view.width - margin - w / 2))
    val clearance = h + margin + 26 * dpScale
    if (side == 0) side = if (fingerY >= clearance) -1 else 1
    if (side < 0 && fingerY < clearance - 12 * dpScale && fingerY < view.height / 2) side = 1
    if (side > 0 && fingerY > view.height - clearance + 12 * dpScale && fingerY > view.height / 2) side = -1
    val y = (fingerY + side * (h / 2 + 26 * dpScale)).coerceIn(margin + h / 2, view.height - margin - h / 2)
    bounds.set(x - w / 2, y - h / 2, x + w / 2, y + h / 2)
    factor = maxOf(1.5, zoom * 2.0)
    val half = minOf(source.width / 2.0, w / (2 * factor))
    val anchor = sourceX.coerceIn(half, source.width - half)
    val left = x - anchor * factor
    val top = y - row * factor
    frame.set(left.toFloat(), top.toFloat(), (left + source.width * factor).toFloat(),
      (top + source.height * factor).toFloat())
    visible.set(floor((bounds.left - left) / factor).toInt().coerceAtLeast(0),
      floor(row - h / (2 * factor)).toInt().coerceAtLeast(0),
      ceil((bounds.right - left) / factor).toInt().coerceAtMost(source.width),
      ceil(row + h / (2 * factor)).toInt().coerceAtMost(source.height))
    if (fraction > 0f) detail()
    view.invalidate()
  }

  private fun detail() {
    val source = image ?: return
    if (source.previewSample <= 1) return
    if (tiles == null) tiles = CropTileLayer(source, view::postInvalidateOnAnimation) {}
    tiles?.update(visible, factor, null)
  }

  fun draw(canvas: Canvas) {
    val source = image ?: return
    if (fraction <= 0f) return
    val radius = 22 * dpScale
    val z = .82f + .18f * fraction
    canvas.withSave {
      translate(0f, -side * 18 * dpScale * (1 - fraction))
      scale(z, z, bounds.centerX(), bounds.centerY())
      saveLayerAlpha(null, (255 * fraction).toInt())
      paint.style = Paint.Style.FILL
      paint.color = 0xBB09101D.toInt()
      paint.setShadowLayer(7 * dpScale, 0f, 3 * dpScale, 0x65000000)
      drawRoundRect(bounds, radius, radius, paint)
      paint.clearShadowLayer()
      clip.rewind()
      clip.addRoundRect(bounds, radius, radius, Path.Direction.CW)
      withSave {
        clipPath(clip)
        paint.color = Color.WHITE
        drawBitmap(source.preview, null, frame, paint)
        tiles?.draw(this, frame.left.toDouble(), frame.top.toDouble(), factor)
        val y = bounds.centerY()
        paint.color = 0xC0000000.toInt()
        paint.strokeWidth = 3 * dpScale
        drawLine(bounds.left, y, bounds.right, y, paint)
        paint.color = edgeColor
        paint.strokeWidth = dpScale * 1.5f
        drawLine(bounds.left, y, bounds.right, y, paint)
      }
      paint.style = Paint.Style.STROKE
      paint.strokeWidth = dpScale * 2
      paint.color = 0xEEFFFFFF.toInt()
      drawRoundRect(bounds, radius, radius, paint)
    }
  }

  fun release() {
    if (!held) return
    held = false
    view.removeCallbacks(show)
    animate(0f)
  }

  private fun animate(to: Float) {
    transition?.cancel()
    if (to > 0f) detail()
    if (!ValueAnimator.areAnimatorsEnabled() || fraction == to) {
      fraction = to
      view.invalidate()
      return
    }
    transition = ValueAnimator.ofFloat(fraction, to).apply {
      duration = if (to > 0f) 180 else 130
      interpolator = DecelerateInterpolator()
      addUpdateListener { fraction = it.animatedValue as Float; view.invalidate() }
      start()
    }
  }

  fun close() {
    view.removeCallbacks(show)
    transition?.cancel()
    fraction = 0f
    held = false
    image = null
    tiles?.close()
    tiles = null
  }
}
