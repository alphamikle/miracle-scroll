package app.miraclescroll.editor

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import app.miraclescroll.R

/** Rebuild the touch rectangles with the painted badges after each viewport change. */
internal class CanvasBadges(private val view: View) {
  enum class Action { RESET_TOP, RESET_BOTTOM, DELETE }
  private val density = view.resources.displayMetrics.density
  private val hit = Action.entries.associateWith { RectF() }
  private val box = RectF()
  private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    textAlign = Paint.Align.CENTER
    textSize = 11.5f * density
    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
  }
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
  private val ink = 0xFF101C2F.toInt()
  private val reset = requireNotNull(view.context.getDrawable(R.drawable.bls_retry)).mutate()
  private val remove = requireNotNull(view.context.getDrawable(R.drawable.ic_close_24)).mutate()

  fun clear() = hit.values.forEach { it.setEmpty() }

  fun action(x: Float, y: Float): Action? = Action.entries.lastOrNull { hit.getValue(it).contains(x, y) }

  fun label(canvas: Canvas, x: Float, y: Float, value: Int, color: Int, snapped: Boolean) {
    val caption = "$value px"
    val indicator = if (snapped) 14 * density else 0f
    val half = (text.measureText(caption) + indicator) / 2 + 9 * density
    val cx = x.coerceIn(half, maxOf(half, view.width - half))
    val h = 10 * density
    box.set(cx - half, y - h, cx + half, y + h)
    paint.color = ink
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = 3 * density
    canvas.drawRoundRect(box, h, h, paint)
    paint.style = Paint.Style.FILL
    paint.color = color
    canvas.drawRoundRect(box, h, h, paint)
    text.color = ink
    if (snapped) {
      val center = box.left + 12 * density
      paint.color = ink
      paint.strokeWidth = 1.5f * density
      paint.strokeCap = Paint.Cap.ROUND
      canvas.drawLine(center - 4 * density, y, center + 4 * density, y, paint)
      for (sign in intArrayOf(-1, 1)) {
        val tip = y + sign * 2.5f * density
        val end = y + sign * 5 * density
        canvas.drawLine(center - 2.5f * density, end, center, tip, paint)
        canvas.drawLine(center, tip, center + 2.5f * density, end, paint)
      }
    }
    canvas.drawText(caption, cx + indicator / 2, y - (text.ascent() + text.descent()) / 2, text)
  }

  fun button(canvas: Canvas, key: Action, x: Float, y: Float, color: Int) {
    val edge = minOf(19 * density, view.height / 2f)
    val cy = y.coerceIn(edge, view.height - edge)
    val cx = x.coerceIn(edge, maxOf(edge, view.width - edge))
    val radius = 14 * density
    val target = 21 * density
    hit.getValue(key).set(cx - target, cy - target, cx + target, cy + target)
    paint.style = Paint.Style.FILL
    paint.color = ink
    canvas.drawCircle(cx, cy, radius + density, paint)
    paint.color = color
    canvas.drawCircle(cx, cy, radius, paint)
    val icon = if (key == Action.DELETE) remove else reset
    val size = 8.5f * density
    icon.setBounds((cx - size).toInt(), (cy - size).toInt(), (cx + size).toInt(), (cy + size).toInt())
    icon.setTint(ink)
    icon.draw(canvas)
  }
}
