package app.miraclescroll.editor

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import androidx.core.graphics.withSave

internal enum class EditorIcon { CROP, SELECT, SHAPES, DRAW, ANNOTATE, REDACT, UNDO, REDO, PAN, PICK }

internal class EditorToolIcon(private val icon: EditorIcon, color: Int, private val size: Int) : Drawable() {
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    this.color = color
    style = Paint.Style.STROKE
    strokeWidth = 1.7f
    strokeCap = Paint.Cap.ROUND
    strokeJoin = Paint.Join.ROUND
  }

  override fun draw(canvas: Canvas) = canvas.withSave {
    translate(bounds.left.toFloat(), bounds.top.toFloat())
    scale(bounds.width() / 24f, bounds.height() / 24f)
    fun line(vararg points: Float) {
      val path = Path()
      path.moveTo(points[0], points[1])
      for (i in 2 until points.size step 2) path.lineTo(points[i], points[i + 1])
      drawPath(path, paint)
    }
    when (icon) {
      EditorIcon.CROP -> {
        line(6f, 3f, 6f, 18f, 21f, 18f)
        line(3f, 6f, 18f, 6f, 18f, 21f)
      }
      EditorIcon.SELECT -> line(5f, 3f, 20f, 14f, 13f, 15f, 10f, 21f, 5f, 3f)
      EditorIcon.SHAPES -> {
        drawCircle(8f, 9f, 4f, paint)
        drawRoundRect(11f, 12f, 21f, 21f, 1.4f, 1.4f, paint)
      }
      EditorIcon.DRAW -> {
        line(4f, 20f, 5f, 14f, 16f, 3f, 21f, 8f, 10f, 19f, 4f, 20f)
        line(13f, 6f, 18f, 11f)
      }
      EditorIcon.ANNOTATE -> {
        drawRoundRect(3f, 4f, 21f, 17f, 3f, 3f, paint)
        line(7f, 17f, 7f, 21f, 13f, 17f)
        line(7f, 9f, 17f, 9f)
        line(7f, 12f, 14f, 12f)
      }
      EditorIcon.REDACT -> {
        drawRoundRect(3f, 5f, 21f, 19f, 3f, 3f, paint)
        line(6f, 12f, 10f, 8f)
        line(7f, 16f, 15f, 8f)
        line(12f, 16f, 18f, 10f)
      }
      EditorIcon.UNDO, EditorIcon.REDO -> {
        if (icon == EditorIcon.REDO) {
          translate(24f, 0f)
          scale(-1f, 1f)
        }
        line(9f, 5f, 4f, 10f, 9f, 15f)
        val curve = Path().apply {
          moveTo(4f, 10f)
          lineTo(14f, 10f)
          cubicTo(22f, 10f, 22f, 20f, 14f, 20f)
        }
        drawPath(curve, paint)
      }
      EditorIcon.PAN -> {
        line(12f, 3f, 12f, 21f)
        line(3f, 12f, 21f, 12f)
        line(9f, 6f, 12f, 3f, 15f, 6f)
        line(9f, 18f, 12f, 21f, 15f, 18f)
        line(6f, 9f, 3f, 12f, 6f, 15f)
        line(18f, 9f, 21f, 12f, 18f, 15f)
      }
      EditorIcon.PICK -> {
        drawArc(RectF(13f, 3f, 21f, 11f), 225f, 180f, false, paint)
        line(14f, 4f, 4f, 14f, 3f, 21f, 10f, 20f, 20f, 10f)
        line(11f, 7f, 17f, 13f)
      }
    }
  }

  override fun getIntrinsicWidth() = size
  override fun getIntrinsicHeight() = size
  override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
  override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
  @Deprecated("Drawables report translucent pixels")
  override fun getOpacity() = PixelFormat.TRANSLUCENT
}
