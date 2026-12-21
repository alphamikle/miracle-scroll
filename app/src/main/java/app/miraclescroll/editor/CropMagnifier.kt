package app.miraclescroll.editor

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.DisplayMetrics
import androidx.core.graphics.withClip
import kotlin.math.ceil
import kotlin.math.floor

/**
 * UI-thread backdrop for one image. The owner retains it across boundary gestures, updates it
 * while edge feedback has side space, and draws it before the centered overview. Hide it when
 * feedback ends and close it on detach or image replacement.
 */
internal class CropMagnifier(
  private val image: LongScreenshotCropView.Image,
  private val invalidate: () -> Unit
) {
  private val details = if (image.previewSample > 1) CropTileLayer(image, invalidate) {} else null
  private val visible = Rect()
  private val previewRows = Rect()
  private val previewDestination = RectF()
  private val previewPaint = Paint()
  private val overlay = Paint(Paint.ANTI_ALIAS_FLAG)
  private var width = 0
  private var height = 0
  private var boundary = -1
  private var line = 0f
  private var scale = 1.0
  private var closed = false

  /** Source row r occupies `[r, r + 1)`. Both 0 and image.height are valid boundaries. */
  fun update(viewWidth: Int, viewHeight: Int, sourceRow: Int, lineY: Float) {
    if (closed) return
    if (viewWidth <= 0 || viewHeight <= 0 || !lineY.isFinite()) {
      hide()
      return
    }
    val row = sourceRow.coerceIn(0, image.height)
    if (width == viewWidth && height == viewHeight && boundary == row && line == lineY) return
    width = viewWidth
    height = viewHeight
    boundary = row
    line = lineY
    scale = width.toDouble() / image.width

    // y(r) = line + (r - boundary) * scale. Clip the read window, preserving the anchor at either end.
    val firstRow = floor(row - line.toDouble() / scale).toInt().coerceIn(0, image.height)
    val endRow = ceil(row + (height - line.toDouble()) / scale).toInt().coerceIn(0, image.height)
    visible.set(0, firstRow, image.width, endRow)

    // Use the actual sampled bitmap height, including any decoder rounding. One extra preview
    // texel on each side supplies the filter at the viewport edges.
    val previewRatio = image.preview.height.toDouble() / image.height
    val firstPreviewRow = (floor(firstRow * previewRatio).toInt() - 1).coerceAtLeast(0)
    val endPreviewRow = (ceil(endRow * previewRatio).toInt() + 1).coerceAtMost(image.preview.height)
    previewRows.set(0, firstPreviewRow, image.preview.width, endPreviewRow)
    previewDestination.set(0f, previewY(previewRows.top), width.toFloat(), previewY(previewRows.bottom))
    previewPaint.isFilterBitmap = image.previewSample > 1 || scale < 1.0
    details?.update(visible, scale, signatureRow = null)
    invalidate()
  }

  private fun previewY(previewRow: Int): Float {
    val sourceY = previewRow.toDouble() * image.height / image.preview.height
    return (line + (sourceY - boundary) * scale).toFloat()
  }

  fun draw(canvas: Canvas, accent: Int, removedAbove: Boolean) {
    if (boundary < 0) return
    val right = width.toFloat()
    canvas.withClip(0f, 0f, right, height.toFloat()) {
      drawBitmap(image.preview, previewRows, previewDestination, previewPaint)
      details?.draw(this, 0.0, line - boundary * scale, scale)

      overlay.color = Color.argb(128, 0, 0, 0)
      drawRect(previewDestination, overlay)
      overlay.color = Color.argb(80, 0, 0, 0)
      val start = if (removedAbove) previewDestination.top else line
      val end = if (removedAbove) line else previewDestination.bottom
      drawRect(0f, start, right, end, overlay)

      val dp = (density.toFloat() / DisplayMetrics.DENSITY_DEFAULT).coerceAtLeast(1f)
      val ink = accent or Color.BLACK
      // Black and white have equal contrast at a relative luminance of about 0.179.
      overlay.color = if (Color.luminance(ink) > 0.179f) Color.BLACK else Color.WHITE
      overlay.strokeWidth = 4f * dp
      drawLine(0f, line, right, line, overlay)
      overlay.color = ink
      overlay.strokeWidth = 2f * dp
      drawLine(0f, line, right, line, overlay)
    }
  }

  fun hide() {
    if (boundary < 0) return
    boundary = -1
    visible.setEmpty()
    details?.update(visible, scale, signatureRow = null)
    invalidate()
  }

  fun close() {
    if (closed) return
    closed = true
    hide()
    details?.close()
  }
}
