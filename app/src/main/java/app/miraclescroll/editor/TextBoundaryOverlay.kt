package app.miraclescroll.editor

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import androidx.core.graphics.withSave
import kotlin.math.roundToInt

internal class TextBoundaryOverlay(private val density: Float, private val accent: Int) {
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
  private val frame = RectF()
  private class Drag(val start: TextBoundary, val grip: TextBoundary.Grip, val scale: Double, val x: Float, val y: Float)
  private var drag: Drag? = null
  var onAdjust: ((TextBoundary) -> Unit)? = null
  var boundary: TextBoundary? = null
    set(value) {
      if (value == null || value.initial !== field?.initial) drag = null
      field = value
    }

  private fun project(selection: TextBoundary, left: Double, top: Double, scale: Double) {
    val r = selection.box
    frame.set((left + r.left * scale).toFloat(), (top + r.top * scale).toFloat(),
      (left + r.right * scale).toFloat(), (top + r.bottom * scale).toFloat())
  }

  fun draw(canvas: Canvas, image: RectF, left: Double, top: Double, scale: Double) {
    val selection = boundary ?: return
    project(selection, left, top, scale)
    canvas.withSave {
      clipRect(image)
      clipOutRect(frame)
      drawColor(0x470B1020)
    }
    paint.style = Paint.Style.STROKE
    paint.color = Color.WHITE
    paint.strokeWidth = 3f * density
    canvas.drawRect(frame, paint)
    paint.color = accent
    paint.strokeWidth = 1.5f * density
    canvas.drawRect(frame, paint)
    paint.style = Paint.Style.FILL
    fun handle(x: Float, y: Float, radius: Float) {
      paint.color = Color.WHITE
      canvas.drawCircle(x, y, (radius + 1.5f) * density, paint)
      paint.color = accent
      canvas.drawCircle(x, y, radius * density, paint)
    }
    val radius = if (minOf(frame.width(), frame.height()) < 20 * density) 3f else 5f
    handle(frame.left, frame.top, radius)
    handle(frame.right, frame.top, radius)
    handle(frame.left, frame.bottom, radius)
    handle(frame.right, frame.bottom, radius)
    if (frame.width() > 56 * density) {
      handle(frame.centerX(), frame.top, 3f)
      handle(frame.centerX(), frame.bottom, 3f)
    }
    if (frame.height() > 56 * density) {
      handle(frame.left, frame.centerY(), 3f)
      handle(frame.right, frame.centerY(), 3f)
    }
  }

  fun down(event: MotionEvent, left: Double, top: Double, scale: Double) {
    drag = null
    val selection = boundary ?: return
    project(selection, left, top, scale)
    val reach = 20 * density
    fun axis(value: Float, start: Float, end: Float): Int? {
      if (value < start - reach || value > end + reach) return null
      val inside = minOf(10 * density, (end - start) * .23f)
      return when {
        value <= start + inside -> -1
        value >= end - inside -> 1
        else -> 0
      }
    }
    val horizontal = axis(event.x, frame.left, frame.right) ?: return
    val vertical = axis(event.y, frame.top, frame.bottom) ?: return
    drag = Drag(selection, TextBoundary.Grip(horizontal, vertical), scale, event.x, event.y)
  }

  fun move(event: MotionEvent): Boolean {
    val held = drag ?: return false
    val dx = ((event.x - held.x) / held.scale).roundToInt()
    val dy = ((event.y - held.y) / held.scale).roundToInt()
    val next = held.start.drag(held.grip, dx, dy, (3 * density / held.scale).roundToInt())
    if (next != boundary) onAdjust?.invoke(next)
    return true
  }

  fun release(cancelled: Boolean = false) {
    val held = drag ?: return
    drag = null
    if (cancelled && boundary != held.start) onAdjust?.invoke(held.start)
  }
}
