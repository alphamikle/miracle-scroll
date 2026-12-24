package app.miraclescroll.editor

import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import androidx.core.graphics.withSave
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

internal fun EditorObject.regionPath() = Path().apply {
  addRect(0f, 0f, localWidth, localHeight, Path.Direction.CW)
  transform(matrix())
}

internal fun Canvas.drawEditorCover(item: EditorObject, color: Int = item.style.color) {
  // A binary edge and alpha 255 prevent original edge pixels from bleeding into the cover.
  drawPath(item.regionPath(), Paint(0).apply {
    this.color = color or (0xff shl 24)
    blendMode = BlendMode.SRC
  })
}

internal fun Canvas.drawEditorObjects(objects: List<EditorObject>, area: Rect) {
  for (item in objects) {
    if (item.tool.isRegion || !Rect.intersects(area, item.bounds())) continue
    withSave {
      concat(item.matrix())
      drawEditorObject(item)
    }
  }
}

private fun Canvas.drawEditorObject(item: EditorObject) {
  val style = item.style
  val stroke = editorPaint(style.color, style.opacity).apply {
    this.style = Paint.Style.STROKE
    strokeWidth = style.stroke
    strokeCap = if (item.tool == EditorTool.HIGHLIGHTER) Paint.Cap.SQUARE else Paint.Cap.ROUND
    strokeJoin = Paint.Join.ROUND
  }
  val width = item.localWidth
  val height = item.localHeight
  val box = RectF(0f, 0f, width, height)
  when (item.tool) {
    EditorTool.PENCIL, EditorTool.MARKER, EditorTool.HIGHLIGHTER -> {
      if (item.erasures.isEmpty()) {
        drawStroke(item.points, stroke)
      } else {
        val expansion = style.stroke * 2
        val layer = saveLayer(-expansion, -expansion, width + expansion, height + expansion, null)
        drawStroke(item.points, stroke)
        val erase = Paint(Paint.ANTI_ALIAS_FLAG).apply {
          this.style = Paint.Style.STROKE
          strokeCap = Paint.Cap.ROUND
          strokeJoin = Paint.Join.ROUND
          blendMode = BlendMode.DST_OUT
        }
        for (cut in item.erasures) {
          erase.strokeWidth = cut.width
          drawStroke(cut.points, erase)
        }
        restoreToCount(layer)
      }
    }
    EditorTool.LINE, EditorTool.ARROW, EditorTool.POINTER -> {
      val a = item.points.firstOrNull() ?: EditorPoint(0f, 0f)
      val b = item.points.lastOrNull() ?: EditorPoint(width, height)
      if (item.tool == EditorTool.LINE) {
        drawLine(a.x, a.y, b.x, b.y, stroke)
      } else {
        val angle = atan2(b.y - a.y, b.x - a.x)
        val size = minOf(maxOf(stroke.strokeWidth * 3.6f, 13f), a.distance(b) * .45f)
        val path = Path().apply {
          moveTo(a.x, a.y)
          lineTo(b.x, b.y)
          lineTo(b.x - cos(angle - .55f) * size, b.y - sin(angle - .55f) * size)
          moveTo(b.x, b.y)
          lineTo(b.x - cos(angle + .55f) * size, b.y - sin(angle + .55f) * size)
        }
        drawPath(path, stroke)
        if (item.tool == EditorTool.POINTER) {
          drawCircle(a.x, a.y, maxOf(4f, stroke.strokeWidth * 1.5f), editorPaint(style.color, style.opacity))
        }
      }
    }
    EditorTool.RECTANGLE, EditorTool.ROUNDED_RECTANGLE, EditorTool.CIRCLE, EditorTool.ELLIPSE, EditorTool.POLYGON -> {
      val path = Path()
      when (item.tool) {
        EditorTool.ROUNDED_RECTANGLE -> {
          val radius = minOf(width, height) * .19f
          path.addRoundRect(box, radius, radius, Path.Direction.CW)
        }
        EditorTool.CIRCLE, EditorTool.ELLIPSE -> path.addOval(box, Path.Direction.CW)
        EditorTool.POLYGON -> {
          val sides = style.sides.coerceIn(3, 12)
          for (i in 0 until sides) {
            val angle = (-PI / 2 + 2 * PI * i / sides).toFloat()
            val x = (1f + cos(angle)) * width / 2
            val y = (1f + sin(angle)) * height / 2
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
          }
          path.close()
        }
        else -> path.addRect(box, Path.Direction.CW)
      }
      style.fill?.let { drawPath(path, editorPaint(it, style.opacity)) }
      drawPath(path, stroke)
    }
    EditorTool.BADGE, EditorTool.CALLOUT, EditorTool.FRAME, EditorTool.TEXT -> drawAnnotation(item, box, stroke)
    else -> Unit
  }
}

private fun Canvas.drawStroke(points: List<EditorPoint>, paint: Paint) {
  val first = points.firstOrNull() ?: return
  if (points.size == 1 || points.all { it == first }) {
    withPaintFill(paint) { drawCircle(first.x, first.y, paint.strokeWidth / 2, paint) }
    return
  }
  val path = Path().apply {
    moveTo(first.x, first.y)
    for (i in 1 until points.lastIndex) {
      val current = points[i]
      val next = points[i + 1]
      quadTo(current.x, current.y, (current.x + next.x) / 2, (current.y + next.y) / 2)
    }
    lineTo(points.last().x, points.last().y)
  }
  drawPath(path, paint)
}

private inline fun withPaintFill(paint: Paint, draw: () -> Unit) {
  val original = paint.style
  paint.style = Paint.Style.FILL
  draw()
  paint.style = original
}

private fun Canvas.drawAnnotation(item: EditorObject, box: RectF, stroke: Paint) {
  val style = item.style
  val width = box.width()
  val height = box.height()
  val radius = minOf(style.fontSize / 3, height / 6)
  val padding = minOf(style.fontSize * .32f, width / 8f, height / 8f)
  val background = style.background?.let { editorPaint(it, style.opacity) }
  val label = when (item.tool) {
    EditorTool.BADGE -> {
      if (background != null) drawOval(box, background)
      box.inset(padding, padding)
      box
    }
    EditorTool.CALLOUT -> {
      val bodyHeight = height * .82f
      if (background != null) {
        val callout = Path().apply {
          fillType = Path.FillType.WINDING
          addRoundRect(0f, 0f, width, bodyHeight, radius, radius, Path.Direction.CCW)
          moveTo(width * .10f, bodyHeight - 1)
          lineTo(width * .25f, height)
          lineTo(width * .40f, bodyHeight - 1)
          close()
        }
        drawPath(callout, background)
      }
      RectF(padding, padding, width - padding, bodyHeight - padding)
    }
    EditorTool.FRAME -> {
      style.fill?.let { drawRect(box, editorPaint(it, style.opacity)) }
      drawRoundRect(box, radius, radius, stroke)
      val titleHeight = minOf(height, style.fontSize * 1.55f + padding)
      if (background != null) drawRect(0f, 0f, width, titleHeight, background)
      RectF(padding, 0f, width - padding, titleHeight)
    }
    else -> {
      if (background != null) drawRoundRect(box, radius, radius, background)
      box.inset(padding, padding)
      box
    }
  }
  val value = if (item.tool == EditorTool.BADGE) item.text.ifBlank { item.number.toString() } else item.text
  if (value.isEmpty()) return
  drawLabel(value, label, style, centerVertically = item.tool != EditorTool.TEXT)
}

private fun Canvas.drawLabel(value: String, box: RectF, style: EditorStyle, centerVertically: Boolean) {
  val type = (if (style.bold) Typeface.BOLD else 0) or (if (style.italic) Typeface.ITALIC else 0)
  val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
    color = editorColor(style.color, style.opacity)
    typeface = Typeface.create(style.font.family, type)
    textSize = style.fontSize
    isUnderlineText = style.underline
    isStrikeThruText = style.strike
  }
  fun layout(textPaint: TextPaint): StaticLayout =
    StaticLayout.Builder.obtain(value, 0, value.length, textPaint, box.width().toInt().coerceIn(1, 32768))
      .setAlignment(when (style.alignment) {
        EditorAlignment.LEFT -> Layout.Alignment.ALIGN_NORMAL
        EditorAlignment.CENTER -> Layout.Alignment.ALIGN_CENTER
        EditorAlignment.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
      })
      .setTextDirection(TextDirectionHeuristics.LTR)
      .setIncludePad(false)
      .setLineSpacing(0f, style.lineSpacing)
      .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
      .build()

  val textLayout = layout(paint)
  val dy = if (centerVertically) ((box.height() - textLayout.height) / 2).coerceAtLeast(0f) else 0f
  withSave {
    clipRect(box)
    translate(box.left, box.top + dy)
    style.shadow?.let { color ->
      val shadow = TextPaint(paint).apply { this.color = editorColor(color, style.opacity) }
      withSave {
        translate(maxOf(1f, style.fontSize / 18), maxOf(1f, style.fontSize / 14))
        layout(shadow).draw(this)
      }
    }
    style.outline?.let { color ->
      val outline = TextPaint(paint).apply {
        this.color = editorColor(color, style.opacity)
        this.style = Paint.Style.STROKE
        strokeWidth = maxOf(1f, textSize / 14f)
        strokeJoin = Paint.Join.ROUND
      }
      layout(outline).draw(this)
    }
    textLayout.draw(this)
  }
}

private fun editorPaint(color: Int, opacity: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
  this.color = editorColor(color, opacity)
}

private fun editorColor(color: Int, opacity: Float) =
  (color and 0x00ffffff) or ((Color.alpha(color) * opacity).roundToInt().coerceIn(0, 255) shl 24)
