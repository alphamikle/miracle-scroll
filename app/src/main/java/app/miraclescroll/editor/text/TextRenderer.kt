package app.miraclescroll.editor.text

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.text.StaticLayout
import android.text.TextPaint
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal object TextRenderer {
  suspend fun fit(
    bitmap: Bitmap, area: Rect, region: TextRegion, previous: List<TextPaint> = emptyList(),
    clip: Rect = area
  ): TextTemplate? {
    val context = currentCoroutineContext()
    context.ensureActive()
    val sample = InkSample.read(bitmap, area, region, context, clip) ?: return null
    val plan = fitLayout(sample, region, context, previous) ?: return null
    val patch = Rect(plan.rect).apply { offset(sample.frame.left, sample.frame.top) }
    val restore = InkRestore(sample, plan)
    val background = restore.restore(context)
    val template = TextTemplate(region, patch, background, plan.layout.paint, plan.layout.alignment,
      plan.x, plan.y, plan.layout.width, plan.maxLines, plan.spacing, 0f)
    val reconstructed = render(template, region.text)
    val fitted = try {
      compare(template, plan, restore, reconstructed)
    } finally {
      reconstructed.recycle()
    }
    context.ensureActive()
    return selectRasterizer(fitted, bitmap, area)
  }

  fun fits(template: TextTemplate, text: String): Boolean {
    if (text.isEmpty()) return true
    val limit = template.region.maxLength
    if (limit >= 0 && text.length > limit) return false
    if (template.maxLines < 1 || template.layoutWidth < 1) return false
    if (template.maxLines == 1 && ('\n' in text || '\r' in text)) return false
    val layout = layout(template, text)
    if (layout.lineCount > template.maxLines || layout.getLineEnd(layout.lineCount - 1) != text.length) {
      return false
    }
    val bounds = Rect()
    var checkEdges = false
    for (i in 0 until layout.lineCount) {
      // A single oversized glyph can occupy its own line even when it overflows.
      if (layout.getLineMax(i) > template.layoutWidth + .01f) return false
      val start = layout.getLineStart(i)
      val end = layout.getLineVisibleEnd(i)
      if (start == end) continue
      layout.paint.getTextBounds(text, start, end, bounds)
      val x = template.insetLeft + floor(layout.getLineLeft(i)).toInt()
      val baseline = template.insetTop + layout.getLineBaseline(i)
      if (x + bounds.left < 2 || x + bounds.right > template.bounds.width() - 2 ||
        baseline + bounds.top < 2 || baseline + bounds.bottom > template.bounds.height() - 2) {
        checkEdges = true
      }
    }
    return !checkEdges || !overflows(template, layout)
  }

  fun render(template: TextTemplate, text: String): Bitmap {
    renderedOnDevice(template, text)?.let { return it }
    val patch = template.background.copy(Bitmap.Config.ARGB_8888, true)
      ?: throw OutOfMemoryError("Could not allocate a text patch")
    if (text.isNotEmpty()) {
      val canvas = Canvas(patch)
      canvas.translate(template.insetLeft.toFloat(), template.insetTop.toFloat())
      layout(template, text).draw(canvas)
      if (text != template.region.text) (template.paint as? SampledPaint)?.preserve(patch)
    }
    return patch
  }

  private fun layout(template: TextTemplate, text: String) =
    patchLayout(text, TextPaint(template.paint), template.layoutWidth, template.alignment, template.lineSpacing)

  // Outline bounds are conservative and can include completely transparent rows.
  // Check actual ink in the guard band when a new glyph approaches a patch edge.
  private fun overflows(template: TextTemplate, layout: StaticLayout): Boolean {
    val pad = ceil(layout.paint.textSize / 2).toInt().coerceIn(4, 80)
    val width = template.bounds.width()
    val height = template.bounds.height()
    val probe = Bitmap.createBitmap(width + pad * 2, height + pad * 2, Bitmap.Config.ARGB_8888)
    return try {
      val canvas = Canvas(probe)
      canvas.translate((pad + template.insetLeft).toFloat(), (pad + template.insetTop).toFloat())
      layout.draw(canvas)
      val pixels = IntArray(maxOf(probe.width, probe.height) * pad)
      fun ink(x: Int, y: Int, w: Int, h: Int): Boolean {
        probe.getPixels(pixels, 0, w, x, y, w, h)
        for (i in 0 until w * h) if (pixels[i] ushr 24 > 0) return true
        return false
      }
      ink(0, 0, probe.width, pad) || ink(0, height + pad, probe.width, pad) ||
        ink(0, pad, pad, height) || ink(width + pad, pad, pad, height)
    } finally {
      probe.recycle()
    }
  }

  private fun compare(
    template: TextTemplate, plan: FontLayout, restore: InkRestore, patch: Bitmap
  ): TextTemplate {
    val w = patch.width
    val h = patch.height
    val predicted = IntArray(w * h)
    patch.getPixels(predicted, 0, w, 0, 0, w, h)
    val match = restore.background.compare(predicted, template.region.confidence,
      plan.layout.lineCount == plan.detectedLines)
    val paint = match.corrections?.let { SampledPaint(template.paint, it) } ?: template.paint
    return template.copy(paint = paint, fidelity = match.fidelity)
  }

  private class SampledPaint(paint: TextPaint, private val corrections: InkCorrections) : TextPaint(paint) {
    fun preserve(patch: Bitmap) {
      val w = patch.width
      val h = patch.height
      val pixels = IntArray(w * h)
      patch.getPixels(pixels, 0, w, 0, 0, w, h)
      corrections.preserve(pixels, textSize)
      patch.setPixels(pixels, 0, w, 0, 0, w, h)
    }
  }
}
