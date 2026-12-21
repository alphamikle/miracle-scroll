package app.miraclescroll.editor

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import app.miraclescroll.editor.LongScreenshotCropView.Edge
import kotlin.math.abs

private val slotColors = intArrayOf(
  0xFF55CDF0.toInt(), 0xFFFFC34D.toInt(), 0xFFEF83AC.toInt(), 0xFF71D9A1.toInt(), 0xFFB49CFF.toInt()
)

internal fun cutoutColor(id: Int): Int = slotColors[id]

/** The numbered grip moves the interval. The two smaller grips sit outside its exact boundaries. */
internal class CropCutoutOverlay(private val view: View, private val image: RectF) {
  enum class Part(val edge: Edge?) { TOP(Edge.TOP), BODY(null), BOTTOM(Edge.BOTTOM) }
  enum class Area { MARGIN, BAND, GRIP }
  data class Hit(val part: Part, val area: Area)

  private val density = view.resources.displayMetrics.density
  private val ink = 0xFF182338.toInt()
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
  private val reflection = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeCap = Paint.Cap.ROUND
    strokeWidth = dp(1f)
    color = 0xCCFFFFFF.toInt()
  }
  private val number = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    color = ink
    typeface = Typeface.DEFAULT_BOLD
    textAlign = Paint.Align.CENTER
    textSize = dp(11f)
  }
  private val labels = Array(CutoutGeometry.MAX_CUTOUTS) { (it + 1).toString() }
  private val baseline = -(number.ascent() + number.descent()) / 2f
  private val left get() = image.left.coerceIn(0f, view.width.toFloat())
  private val right get() = image.right.coerceIn(0f, view.width.toFloat())
  private val gripOffset = dp(14f)

  private fun dp(value: Float) = density * value

  fun markerX(id: Int): Float {
    // Keep the center of even a one-pixel overview available to drag the chip-selected band.
    val lanes = labels.size + 1
    val span = maxOf(right - left, dp(24f) * lanes).coerceAtMost(view.width.toFloat())
    val start = ((left + right - span) / 2f).coerceIn(0f, view.width - span)
    val lane = if (id < labels.size / 2) id else id + 1
    return start + span * (lane + 0.5f) / lanes
  }

  private fun middle(start: Float, end: Float) =
    (start.coerceAtLeast(0f) + end.coerceAtMost(view.height.toFloat())) / 2f

  fun fill(canvas: Canvas, id: Int, start: Float, end: Float, active: Boolean) {
    val y0 = maxOf(0f, start)
    val y1 = minOf(view.height.toFloat(), end)
    if (y0 >= y1) return
    paint.color = cutoutColor(id)
    paint.alpha = if (active) 88 else 54
    canvas.drawRect(left, y0, right, y1, paint)
  }

  fun handles(canvas: Canvas, id: Int, start: Float, end: Float, activeEdge: Edge?) {
    if (end < -2 * gripOffset || start > view.height + 2 * gripOffset) return
    val x = markerX(id)
    val accent = cutoutColor(id)
    if (activeEdge == Edge.TOP) {
      edge(canvas, x, end, false, accent, false)
      edge(canvas, x, start, true, accent, true)
    } else {
      edge(canvas, x, start, true, accent, false)
      edge(canvas, x, end, false, accent, activeEdge == Edge.BOTTOM)
    }
    if (end < 0 || start > view.height) return
    val y = middle(start, end)
    val radius = dp(if (activeEdge != null) 9f else 8f)
    if (x < left || x > right) line(canvas, x.coerceIn(left, right), y, x, y, accent, 1.5f)
    paint.color = ink
    canvas.drawCircle(x, y, radius + dp(if (activeEdge != null) 2f else 1f), paint)
    paint.color = accent
    canvas.drawCircle(x, y, radius, paint)
    if (activeEdge != null) {
      canvas.drawArc(x - radius, y - radius, x + radius, y + radius, 200f, 112f, false, reflection)
    }
    canvas.drawText(labels[id], x, y + baseline, number)
  }

  private fun edge(canvas: Canvas, x: Float, y: Float, top: Boolean, accent: Int, active: Boolean) {
    if (y < -2 * gripOffset || y > view.height + 2 * gripOffset) return
    val a = minOf(x, left)
    val b = maxOf(x, right)
    // A centered antialiased line needs two physical pixels to show its opaque slot color.
    val weight = maxOf(2f / density, if (active) 2.5f else 1.5f)
    line(canvas, a, y, b, y, ink, weight + if (active) 2f else 1.5f)
    line(canvas, a, y, b, y, accent, weight)
    val grip = if (top) y - gripOffset else y + gripOffset
    line(canvas, x, y, x, grip, ink, 3f)
    line(canvas, x, y, x, grip, accent, 1.5f)
    val half = dp(if (active) 6f else 4f)
    line(canvas, x - half, grip, x + half, grip, ink, if (active) 7f else 5f)
    line(canvas, x - half, grip, x + half, grip, accent, if (active) 4f else 3f)
  }

  private fun line(canvas: Canvas, x0: Float, y0: Float, x1: Float, y1: Float, color: Int, weight: Float) {
    paint.color = color
    paint.strokeWidth = dp(weight)
    canvas.drawLine(x0, y0, x1, y1, paint)
  }

  fun hit(id: Int, start: Float, end: Float, x: Float, y: Float, selected: Boolean): Hit? {
    val nearImage = x >= left - dp(12f) && x <= right + dp(12f)
    val dx = x - markerX(id)
    val dy = y - middle(start, end)
    val radius = dp(9f)
    // A visibly painted number or handle takes priority over a differently colored band below it.
    if (end >= 0 && start <= view.height && dx * dx + dy * dy <= radius * radius) {
      return Hit(Part.BODY, Area.GRIP)
    }
    if (abs(dx) <= dp(8f)) {
      if (abs(y - (start - gripOffset)) <= dp(7f)) return Hit(Part.TOP, Area.GRIP)
      if (abs(y - (end + gripOffset)) <= dp(7f)) return Hit(Part.BOTTOM, Area.GRIP)
    }
    // One native row in Whole mode can fall entirely between two screen pixels.
    // Give its selected body a touch target in the center lane without moving its drawn boundaries.
    if (selected && end >= 0f && start <= view.height && end - start < dp(8f) &&
      abs(x - (left + right) / 2f) <= dp(10f) && abs(dy) <= dp(4f)) {
      return Hit(Part.BODY, Area.BAND)
    }
    if (nearImage && y >= start && y <= end) {
      // The middle half remains a body target at every zoom, including a single source row.
      val inside = minOf(dp(20f), (end - start) / 4f)
      val part = when {
        y - start < inside -> Part.TOP
        end - y < inside -> Part.BOTTOM
        else -> Part.BODY
      }
      return Hit(part, Area.BAND)
    }
    if (!nearImage) return null
    return when {
      y < start && start - y <= dp(18f) -> Hit(Part.TOP, Area.MARGIN)
      y > end && y - end <= dp(18f) -> Hit(Part.BOTTOM, Area.MARGIN)
      else -> null
    }
  }
}
